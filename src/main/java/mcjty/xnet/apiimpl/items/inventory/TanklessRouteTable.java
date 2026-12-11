package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.FluidTank;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandler;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Routes of a SuSy tankless fluid pipe face (supersymmetry...tanklessfluid.net.FluidNetHandler)
 * used as an XNet fluid destination, read from the pipe net's own route list (getNetData), the
 * same list FluidNetHandler.fillFirst walks. Only used to answer "can this fluid go anywhere"
 * cheaply; the fill itself is always SuSy's code.
 *
 * Per route, FluidNetHandler refuses a fluid when: the route's filters (covers on intermediate
 * pipes) or the pipe material reject it; the cover on the target pipe face blocks it (its fluid
 * handler wrapper over a test tank drains nothing); a fluid regulator (target pipe face in
 * EXPORT, or the destination face in IMPORT) does not match it; or the destination's own cover
 * wrapper (fluid filter, pump manual I/O) refuses it. Those are the static half, memoised per
 * fluid while {@link #staticSignature} (route list, destinations, every cover's saved state,
 * hashed once per table build) is unchanged, for at most {@link #MAX_AGE} ticks. The dynamic
 * half, which fluids the destinations' tanks hold, is memoised per fluid with a per-tick
 * signature of those tanks. Server thread only.
 */
final class TanklessRouteTable {

    static final long TTL = 20;
    static final long MAX_AGE = Long.getLong("xnet.fluidFilterMaxAge", 100L);
    private static final int MAX_FLUIDS = 1024;

    private static final Map<IFluidHandler, TanklessRouteTable> TABLES = new WeakHashMap<>();
    private static final Map<IFluidHandler, Memo> MEMOS = new WeakHashMap<>();

    static final AtomicLong BUILDS = new AtomicLong();
    static final AtomicLong HITS = new AtomicLong();
    static final AtomicLong MISSES = new AtomicLong();
    static final AtomicLong RESETS = new AtomicLong();
    static final AtomicLong DYNAMIC = new AtomicLong();
    static final AtomicLong UNTRACKED = new AtomicLong();

    private static final Reflect.ClassMatcher REGULATOR = new Reflect.ClassMatcher("gregtech.common.covers.CoverFluidRegulator");

    private final Object net;
    private final List<?> routeList;
    private final long expires;
    private final Route[] routes;
    final long staticSignature;
    private long validatedTick = Long.MIN_VALUE;
    private final FluidTank testTank = new FluidTank(Integer.MAX_VALUE);

    private static final class Route {
        final Object path;
        @Nullable final IFluidHandler dest;
        @Nullable final TileEntity destTe;
        @Nullable final Object pipeCover;
        @Nullable final Object tileCover;
        @Nullable final Object regulator;
        final Object properties;

        Route(Object path, IFluidHandler dest, TileEntity destTe, Object pipeCover, Object tileCover,
              Object regulator, Object properties) {
            this.path = path;
            this.dest = dest;
            this.destTe = destTe;
            this.pipeCover = pipeCover;
            this.tileCover = tileCover;
            this.regulator = regulator;
            this.properties = properties;
        }
    }

    private TanklessRouteTable(Object net, List<?> routeList, long expires, Route[] routes) {
        this.net = net;
        this.routeList = routeList;
        this.expires = expires;
        this.routes = routes;
        long sig = System.identityHashCode(routeList);
        for (Route r : routes) {
            sig = Fingerprints.combine(sig, System.identityHashCode(r.dest));
            if (r.pipeCover != null) {
                sig = Fingerprints.combine(sig, GtRouteTable.coverState(r.pipeCover));
            }
            if (r.tileCover != null) {
                sig = Fingerprints.combine(sig, GtRouteTable.coverState(r.tileCover));
            }
            if (sig == Fingerprints.UNKNOWN) {
                break;
            }
        }
        this.staticSignature = sig;
    }

    // ------------------------------------------------------------------ lookup

    @Nullable
    static TanklessRouteTable get(IFluidHandler handler) {
        long now = TickClock.now();
        TanklessRouteTable cached = TABLES.get(handler);
        if (cached != null && cached.validatedTick == now) {
            return cached;
        }
        try {
            Object net = Reflect.invoke(handler, "getNet");
            Object pipe = Reflect.field(handler, "pipe");
            EnumFacing facing = (EnumFacing) Reflect.invoke(handler, "getFacing");
            if (net == null || !(pipe instanceof TileEntity) || facing == null || ((TileEntity) pipe).isInvalid()) {
                TABLES.remove(handler);
                return null;
            }
            if (cached != null && cached.net == net && TickClock.isLive(now, cached.expires, TTL)
                    && cached.destinationsValid()) {
                cached.validatedTick = now;
                return cached;
            }
            Object pos = Reflect.invoke(pipe, "getPipePos");
            List<?> routeList = (List<?>) Reflect.invoke(net, "getNetData", pos, facing);
            if (routeList == null) {
                TABLES.remove(handler);
                return null;
            }
            TanklessRouteTable table = build(handler, net, routeList, now + TTL);
            table.validatedTick = now;
            if (TABLES.size() > 4096) {
                TABLES.clear();
            }
            TABLES.put(handler, table);
            return table;
        } catch (Throwable t) {
            FluidFilters.ERRORS.incrementAndGet();
            TABLES.remove(handler);
            return null;
        }
    }

    private boolean destinationsValid() {
        for (Route r : routes) {
            if (r.destTe != null && r.destTe.isInvalid()) {
                return false;
            }
        }
        return true;
    }

    private static TanklessRouteTable build(IFluidHandler handler, Object net, List<?> routeList, long expires)
            throws Exception {
        BUILDS.incrementAndGet();
        Route[] routes = new Route[routeList.size()];
        for (int i = 0; i < routes.length; i++) {
            Object path = routeList.get(i);
            Object targetPipe = Reflect.invoke(path, "getTargetPipe");
            EnumFacing facing = (EnumFacing) Reflect.invoke(path, "getTargetFacing");
            Object coverable = Reflect.invoke(targetPipe, "getCoverableImplementation");
            Object pipeCover = coverable == null ? null : Reflect.invoke(coverable, "getCoverAtSide", facing);
            Object tileCover = Reflect.invoke(handler, "getCoverOnNeighbour", targetPipe, facing);
            Object regulator = null;
            if (REGULATOR.matches(pipeCover)
                    && "EXPORT".equals(String.valueOf(Reflect.invoke(pipeCover, "getPumpMode")))) {
                regulator = pipeCover;
            } else if (REGULATOR.matches(tileCover)
                    && "IMPORT".equals(String.valueOf(Reflect.invoke(tileCover, "getPumpMode")))) {
                regulator = tileCover;
            }
            Object dest = Reflect.invoke(path, "getHandler");
            TileEntity destTe = targetPipe instanceof TileEntity
                    ? ((TileEntity) targetPipe).getWorld() == null ? null
                    : ((TileEntity) targetPipe).getWorld().getTileEntity(((TileEntity) targetPipe).getPos().offset(facing))
                    : null;
            routes[i] = new Route(path, dest instanceof IFluidHandler ? (IFluidHandler) dest : null, destTe,
                    pipeCover, tileCover, regulator, Reflect.invoke(path, "getProperties"));
        }
        return new TanklessRouteTable(net, routeList, expires, routes);
    }

    static void clearCache() {
        TABLES.clear();
        MEMOS.clear();
    }

    // ------------------------------------------------------------------ static half

    /** The route lets this fluid through to its destination's handler (settings only, no amounts). */
    private boolean routePasses(Route r, FluidStack fluid) throws Exception {
        if (r.dest == null) {
            return false; // SuSy fills nothing into a missing handler
        }
        Object m = Reflect.invoke(r.path, "matchesFilters", fluid);
        if (!(m instanceof Boolean) || !(Boolean) m) {
            return false;
        }
        Object t = Reflect.invoke(r.properties, "test", fluid);
        if (!(t instanceof Boolean) || !(Boolean) t) {
            return false;
        }
        if (r.pipeCover != null) {
            testTank.setFluid(fluid.copy());
            try {
                Object cap = Reflect.invoke(r.pipeCover, "getCapability",
                        CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY, testTank);
                if (cap == null) {
                    return false;
                }
                if (cap != testTank) {
                    FluidStack drained = ((IFluidHandler) cap).drain(fluid.amount, false);
                    if (drained == null || drained.amount <= 0) {
                        return false;
                    }
                }
            } finally {
                testTank.setFluid(null);
            }
        }
        if (r.regulator != null) {
            Object container = Reflect.invoke(r.regulator, "getFluidFilterContainer");
            Object ok = container == null ? Boolean.TRUE : Reflect.invoke(container, "testFluidStack", fluid);
            if (ok instanceof Boolean && !(Boolean) ok) {
                return false;
            }
        }
        return FluidFilters.wrapperRulesPass(r.dest, fluid);
    }

    private int[] staticRoutes(FluidStack fluid) throws Exception {
        int[] out = new int[routes.length];
        int n = 0;
        for (int i = 0; i < routes.length; i++) {
            if (routePasses(routes[i], fluid)) {
                out[n++] = i;
            }
        }
        return n == out.length ? out : java.util.Arrays.copyOf(out, n);
    }

    // ------------------------------------------------------------------ dynamic half

    private boolean contentsMayAccept(int[] idx, FluidStack fluid) {
        for (int i : idx) {
            if (i >= routes.length) {
                return true;
            }
            IFluidHandler dest = routes[i].dest;
            if (dest == null) {
                continue;
            }
            if (FluidFilters.isTanklessPipe(dest) || FluidFilters.typeMayAccept(dest, fluid, 1)) {
                return true;
            }
        }
        return false;
    }

    private boolean roomFor(int[] idx, FluidStack fluid) {
        for (int i : idx) {
            if (i >= routes.length) {
                return true;
            }
            IFluidHandler dest = routes[i].dest;
            if (dest == null) {
                continue;
            }
            if (FluidFilters.isTanklessPipe(dest) || FluidFilters.hasRoom(dest, fluid, 1)) {
                return true;
            }
        }
        return false;
    }

    private long contentSignature() {
        long sig = staticSignature;
        for (Route r : routes) {
            if (r.dest != null) {
                sig = Fingerprints.combine(sig, FluidFilters.contentSignature(r.dest));
            }
        }
        return sig;
    }

    // ------------------------------------------------------------------ memo per pipe face

    private static final class Memo {
        long signature = Fingerprints.UNKNOWN;
        long born;
        long contentTick = Long.MIN_VALUE;
        long content = Fingerprints.UNKNOWN;
        final Map<FluidFilters.FluidKey, Entry> byFluid = new HashMap<>();
    }

    private static final class Entry {
        final int[] routes;
        long content = Fingerprints.UNKNOWN;
        boolean answer;

        Entry(int[] routes) {
            this.routes = routes;
        }
    }

    @Nullable
    private static Entry entry(IFluidHandler handler, TanklessRouteTable table, FluidStack fluid, Memo[] memoOut)
            throws Exception {
        long sig = table.staticSignature;
        if (sig == Fingerprints.UNKNOWN) {
            UNTRACKED.incrementAndGet();
            return null;
        }
        Memo m = MEMOS.get(handler);
        if (m == null) {
            if (MEMOS.size() > 4096) {
                MEMOS.clear();
            }
            m = new Memo();
            MEMOS.put(handler, m);
        }
        long now = TickClock.now();
        if (sig != m.signature || now < m.born || now - m.born >= MAX_AGE) {
            if (!m.byFluid.isEmpty()) {
                RESETS.incrementAndGet();
            }
            m.byFluid.clear();
            m.signature = sig;
            m.born = now;
        }
        memoOut[0] = m;
        Entry e = m.byFluid.get(FluidFilters.FluidKey.PROBE.set(fluid));
        if (e == null) {
            MISSES.incrementAndGet();
            e = new Entry(table.staticRoutes(fluid));
            if (m.byFluid.size() >= MAX_FLUIDS) {
                m.byFluid.clear();
            }
            m.byFluid.put(FluidFilters.FluidKey.PROBE.set(fluid).frozen(), e);
        } else {
            HITS.incrementAndGet();
        }
        return e;
    }

    private final Memo[] memoScratch = new Memo[1];

    static boolean mayAcceptType(@Nonnull IFluidHandler handler, @Nonnull FluidStack fluid) throws Exception {
        TanklessRouteTable table = get(handler);
        if (table == null) {
            return true;
        }
        Memo[] out = table.memoScratch;
        Entry e = entry(handler, table, fluid, out);
        if (e == null) {
            return true;
        }
        if (e.routes.length == 0) {
            return false;
        }
        Memo m = out[0];
        long now = TickClock.now();
        if (m.contentTick != now) {
            m.contentTick = now;
            m.content = table.contentSignature();
        }
        if (m.content != Fingerprints.UNKNOWN && m.content == e.content) {
            return e.answer;
        }
        DYNAMIC.incrementAndGet();
        e.answer = table.contentsMayAccept(e.routes, fluid);
        e.content = m.content;
        return e.answer;
    }

    static boolean canAccept(@Nonnull IFluidHandler handler, @Nonnull FluidStack fluid) throws Exception {
        TanklessRouteTable table = get(handler);
        if (table == null) {
            return true;
        }
        Entry e = entry(handler, table, fluid, table.memoScratch);
        if (e == null) {
            return true;
        }
        return e.routes.length > 0 && table.roomFor(e.routes, fluid);
    }

    /** Where this pipe face's routes end, grouped; "?" marks destinations the precheck cannot read. */
    static String describe(IFluidHandler handler) {
        try {
            TanklessRouteTable table = get(handler);
            if (table == null) {
                return "(no route table)";
            }
            Map<String, int[]> groups = new java.util.LinkedHashMap<>();
            Map<String, String> firstPos = new HashMap<>();
            for (Route r : table.routes) {
                String block;
                if (r.destTe != null) {
                    String id = String.valueOf(r.destTe.getWorld().getBlockState(r.destTe.getPos()).getBlock().getRegistryName());
                    try {
                        Object mte = Reflect.invoke(r.destTe, "getMetaTileEntity");
                        if (mte != null) {
                            id = String.valueOf(Reflect.invoke(mte, "getMetaFullName"));
                        }
                    } catch (Throwable ignored) {
                    }
                    block = id;
                } else {
                    block = "no-tile";
                }
                String cls = r.dest == null ? "null" : r.dest.getClass().getSimpleName();
                boolean known = r.dest != null && (FluidFilters.isTanklessPipe(r.dest) || FluidFilters.understood(r.dest));
                String key = block + " [" + cls + (known ? "" : " ?") + "]";
                groups.computeIfAbsent(key, k -> new int[1])[0]++;
                if (r.destTe != null) {
                    firstPos.putIfAbsent(key, r.destTe.getPos().getX() + "," + r.destTe.getPos().getY() + "," + r.destTe.getPos().getZ());
                }
            }
            StringBuilder sb = new StringBuilder().append(table.routes.length).append(" routes:");
            int n = 0;
            for (Map.Entry<String, int[]> e : groups.entrySet()) {
                if (n++ >= 12) {
                    sb.append(" ... ").append(groups.size() - 12).append(" more");
                    break;
                }
                sb.append(' ').append(e.getKey()).append(" x").append(e.getValue()[0]);
                String p = firstPos.get(e.getKey());
                if (p != null) {
                    sb.append(" @").append(p);
                }
                sb.append(';');
            }
            return sb.toString();
        } catch (Throwable t) {
            return "(error " + t + ")";
        }
    }

    static String stats() {
        return "tankless[tables=" + TABLES.size() + " builds=" + BUILDS.get() + " hits=" + HITS.get()
                + " misses=" + MISSES.get() + " resets=" + RESETS.get() + " dynamic=" + DYNAMIC.get()
                + " untracked=" + UNTRACKED.get() + "]";
    }
}
