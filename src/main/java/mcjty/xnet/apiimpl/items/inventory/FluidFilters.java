package mcjty.xnet.apiimpl.items.inventory;

import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.FluidTank;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraft.nbt.NBTTagCompound;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Fluid counterpart of the item type filter and room pre-check, for XNet fluid consumers.
 *
 * Two questions, both conservative (false only when the fill certainly moves nothing):
 * - {@link #mayAcceptType}: can this fluid ever go in while what the destination accepts is
 *   unchanged (cover filters, tanks holding other fluids)?
 * - {@link #canAccept}: is there room for it right now (amount based)?
 *
 * Destinations understood:
 * - GT cover wrappers on a machine side: fluid filter (CoverFluidFilter$FluidHandlerFiltered)
 *   and pump/regulator manual I/O (CoverPump$CoverableFluidHandlerWrapper);
 * - GT FluidHandlerProxy (fills go to its input side), GT FluidTankList and Forge FluidTank
 *   whose fill logic is not overridden: a tank takes a fluid only if it is empty or holds the
 *   same fluid (and below capacity, for the room check);
 * - SuSy tankless fluid pipes: see {@link TanklessRouteTable}.
 * Anything else may accept.
 *
 * Filters rarely change, so their answers are memoised per destination and fluid, keyed by a
 * hash of the covers' saved state that is re-read at most once per {@link #STATE_TTL} ticks;
 * tank contents are checked per call (a few tanks). Server thread only.
 */
public final class FluidFilters {

    /** -Dxnet.fluidFilter=false turns the fluid type filter and room check off. */
    public static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("xnet.fluidFilter"));
    /** Ticks between re-reads of a direct destination's cover state. */
    static final long STATE_TTL = 20;
    private static final int MAX_FLUIDS = 1024;
    private static final int MAX_HANDLERS = 4096;

    public static final AtomicLong TYPE_REJECTS = new AtomicLong();
    public static final AtomicLong ROOM_REJECTS = new AtomicLong();
    static final AtomicLong MEMO_HITS = new AtomicLong();
    static final AtomicLong MEMO_MISSES = new AtomicLong();
    static final AtomicLong MEMO_RESETS = new AtomicLong();
    static final AtomicLong ERRORS = new AtomicLong();

    private static final Reflect.ClassMatcher GT_FLUID_FILTERED =
            new Reflect.ClassMatcher("gregtech.common.covers.CoverFluidFilter$FluidHandlerFiltered");
    private static final Reflect.ClassMatcher GT_PUMP_WRAPPER =
            new Reflect.ClassMatcher("gregtech.common.covers.CoverPump$CoverableFluidHandlerWrapper");
    private static final String GT_HATCH_TANK =
            "gregtech.common.metatileentities.multi.multiblockpart.MetaTileEntityFluidHatch$HatchFluidTank";
    private static final String GT_FLUID_PROXY = "gregtech.api.capability.impl.FluidHandlerProxy";
    private static final String GT_TANK_LIST = "gregtech.api.capability.impl.FluidTankList";
    static final String SUSY_PIPE_HANDLER = "supersymmetry.common.pipelike.tanklessfluid.net.FluidNetHandler";

    private FluidFilters() {
    }

    // ------------------------------------------------------------------ entry points

    /** False only if this destination can never take {@code fluid} while its filters and tank types are unchanged. */
    public static boolean mayAcceptType(@Nullable IFluidHandler handler, @Nullable FluidStack fluid) {
        if (!ENABLED || handler == null || fluid == null || fluid.getFluid() == null) {
            return true;
        }
        try {
            boolean ok;
            if (isTanklessPipe(handler)) {
                ok = TanklessRouteTable.mayAcceptType(handler, fluid);
            } else {
                ok = directStaticPass(handler, fluid) && typeMayAccept(handler, fluid, 0);
            }
            if (!ok) {
                TYPE_REJECTS.incrementAndGet();
            }
            return ok;
        } catch (Throwable t) {
            ERRORS.incrementAndGet();
            return true;
        }
    }

    /** False only if no tank behind this destination has room for {@code fluid} right now. */
    public static boolean canAccept(@Nullable IFluidHandler handler, @Nullable FluidStack fluid) {
        if (!ENABLED || handler == null || fluid == null || fluid.getFluid() == null) {
            return true;
        }
        try {
            boolean ok = isTanklessPipe(handler)
                    ? TanklessRouteTable.canAccept(handler, fluid)
                    : hasRoom(handler, fluid, 0);
            if (!ok) {
                ROOM_REJECTS.incrementAndGet();
            }
            return ok;
        } catch (Throwable t) {
            ERRORS.incrementAndGet();
            return true;
        }
    }

    /** Outcome of {@link #precheck}. */
    public static final int PASS = 0, TYPE_REJECT = 1, ROOM_REJECT = 2;

    /**
     * One call for the XNet fluid channel before a simulated fill: TYPE_REJECT when the
     * destination's filters (or its tanks' fluids) refuse this fluid, ROOM_REJECT when it could
     * take it but every tank is full, PASS otherwise (including anything not understood).
     */
    public static int precheck(@Nullable IFluidHandler handler, @Nullable FluidStack fluid) {
        if (!ENABLED || handler == null || fluid == null || fluid.getFluid() == null) {
            return PASS;
        }
        try {
            int r;
            if (isTanklessPipe(handler)) {
                r = !TanklessRouteTable.mayAcceptType(handler, fluid) ? TYPE_REJECT
                        : !TanklessRouteTable.canAccept(handler, fluid) ? ROOM_REJECT : PASS;
            } else if (!directStaticPass(handler, fluid)) {
                r = TYPE_REJECT;
            } else {
                IFluidHandler inner = peel(handler);
                if (inner != handler && isTanklessPipe(inner)) {
                    // A GT cover (e.g. a fluid filter) on the face of a SuSy tankless pipe: the cover
                    // passed, so ask the pipe's routes.
                    r = !TanklessRouteTable.mayAcceptType(inner, fluid) ? TYPE_REJECT
                            : !TanklessRouteTable.canAccept(inner, fluid) ? ROOM_REJECT : PASS;
                } else {
                    r = hasRoom(handler, fluid, 0) ? PASS : ROOM_REJECT;
                }
            }
            if (r == TYPE_REJECT) {
                TYPE_REJECTS.incrementAndGet();
            } else if (r == ROOM_REJECT) {
                ROOM_REJECTS.incrementAndGet();
            }
            return r;
        } catch (Throwable t) {
            ERRORS.incrementAndGet();
            return PASS;
        }
    }

    /** A SuSy tankless pipe face, possibly behind GT cover wrappers (stats id "fluid_pipe"). */
    public static boolean isTanklessDestination(@Nonnull IFluidHandler handler) {
        return isTanklessPipe(handler) || isTanklessPipe(peel(handler));
    }

    public static boolean isTanklessPipe(@Nonnull IFluidHandler handler) {
        return SUSY_PIPE_HANDLER.equals(handler.getClass().getName());
    }

    // ------------------------------------------------------------------ cover wrappers (static)

    /** The GT cover behind a cover wrapper on a machine side, or null. */
    @Nullable
    private static Object wrapperCover(@Nonnull IFluidHandler handler) {
        if (!GT_FLUID_FILTERED.matches(handler) && !GT_PUMP_WRAPPER.matches(handler)) {
            return null;
        }
        try {
            return Reflect.field(handler, "this$0");
        } catch (Throwable t) {
            return null;
        }
    }

    @Nonnull
    private static IFluidHandler delegate(@Nonnull IFluidHandler handler) {
        try {
            Object d = Reflect.field(handler, "delegate");
            return d instanceof IFluidHandler ? (IFluidHandler) d : handler;
        } catch (Throwable t) {
            return handler;
        }
    }

    /** The handler behind GT's cover wrappers (at most 2). */
    @Nonnull
    static IFluidHandler peel(@Nonnull IFluidHandler handler) {
        IFluidHandler h = handler;
        for (int i = 0; i < 2 && (GT_FLUID_FILTERED.matches(h) || GT_PUMP_WRAPPER.matches(h)); i++) {
            IFluidHandler d = delegate(h);
            if (d == h) {
                break;
            }
            h = d;
        }
        return h;
    }

    /**
     * What GT's cover wrappers on this side let in, from the covers' settings only:
     * a fluid filter refuses everything in FILTER_DRAIN mode and whatever its filter does not
     * match; a pump/regulator refuses everything when EXPORT with manual I/O disabled and,
     * with manual I/O "filtered", what its filter does not match. True when unreadable.
     */
    static boolean wrapperRulesPass(@Nonnull IFluidHandler handler, @Nonnull FluidStack fluid) {
        IFluidHandler h = handler;
        for (int i = 0; i < 2; i++) {
            if (GT_FLUID_FILTERED.matches(h)) {
                Object cover = wrapperCover(h);
                if (cover != null) {
                    try {
                        if ("FILTER_DRAIN".equals(String.valueOf(Reflect.invoke(cover, "getFilterMode")))) {
                            return false;
                        }
                        Object match = Reflect.invoke(cover, "testFluidStack", fluid);
                        if (match instanceof Boolean && !(Boolean) match) {
                            return false;
                        }
                    } catch (Throwable ignored) {
                        return true;
                    }
                }
            } else if (GT_PUMP_WRAPPER.matches(h)) {
                Object cover = wrapperCover(h);
                if (cover != null) {
                    try {
                        String manual = String.valueOf(Reflect.invoke(cover, "getManualImportExportMode"));
                        if ("DISABLED".equals(manual)
                                && "EXPORT".equals(String.valueOf(Reflect.invoke(cover, "getPumpMode")))) {
                            return false;
                        }
                        if ("FILTERED".equals(manual)) {
                            Object match = Reflect.invoke(cover, "checkInputFluid", fluid);
                            if (match instanceof Boolean && !(Boolean) match) {
                                return false;
                            }
                        }
                    } catch (Throwable ignored) {
                        return true;
                    }
                }
            } else {
                break;
            }
            h = delegate(h);
        }
        return true;
    }

    /** Hash of the saved state of the covers wrapping this side; 0 without covers, UNKNOWN if unreadable. */
    static long wrapperState(@Nonnull IFluidHandler handler) {
        long sig = 0;
        IFluidHandler h = handler;
        for (int i = 0; i < 2 && (GT_FLUID_FILTERED.matches(h) || GT_PUMP_WRAPPER.matches(h)); i++) {
            sig = Fingerprints.combine(sig, GtRouteTable.coverState(wrapperCover(h)));
            if (sig == Fingerprints.UNKNOWN) {
                return sig;
            }
            h = delegate(h);
        }
        return sig;
    }

    // ------------------------------------------------------------------ memo for direct destinations

    private static final Map<IFluidHandler, DirectMemo> DIRECT = new WeakHashMap<>();

    private static final class DirectMemo {
        long state = Fingerprints.UNKNOWN;
        long checked = Long.MIN_VALUE;
        final Map<FluidKey, Boolean> answers = new HashMap<>();
    }

    /** {@link #wrapperRulesPass}, memoised per handler and fluid while the covers' state hash is unchanged. */
    private static boolean directStaticPass(@Nonnull IFluidHandler handler, @Nonnull FluidStack fluid) {
        if (!GT_FLUID_FILTERED.matches(handler) && !GT_PUMP_WRAPPER.matches(handler)) {
            return true;
        }
        DirectMemo m = DIRECT.get(handler);
        if (m == null) {
            if (DIRECT.size() >= MAX_HANDLERS) {
                DIRECT.clear();
            }
            m = new DirectMemo();
            DIRECT.put(handler, m);
        }
        long now = TickClock.now();
        if (m.checked == Long.MIN_VALUE || now < m.checked || now - m.checked >= STATE_TTL) {
            m.checked = now;
            long state = wrapperState(handler);
            if (state == Fingerprints.UNKNOWN || state != m.state) {
                if (!m.answers.isEmpty()) {
                    MEMO_RESETS.incrementAndGet();
                }
                m.answers.clear();
                m.state = state;
            }
        }
        if (m.state == Fingerprints.UNKNOWN) {
            return wrapperRulesPass(handler, fluid);
        }
        Boolean a = m.answers.get(FluidKey.PROBE.set(fluid));
        if (a != null) {
            MEMO_HITS.incrementAndGet();
            return a;
        }
        MEMO_MISSES.incrementAndGet();
        boolean ok = wrapperRulesPass(handler, fluid);
        if (m.answers.size() >= MAX_FLUIDS) {
            m.answers.clear();
        }
        m.answers.put(FluidKey.PROBE.frozen(), ok);
        return ok;
    }

    // ------------------------------------------------------------------ tanks (dynamic)

    /** Forge FluidTank whose fill path is Forge's own (subclasses may only narrow via canFill*). */
    private static final ClassValue<Boolean> PLAIN_TANK = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (!FluidTank.class.isAssignableFrom(type)) {
                return Boolean.FALSE;
            }
            return declaredByFluidTank(type, "fill", FluidStack.class, boolean.class)
                    && (declaredByFluidTank(type, "fillInternal", FluidStack.class, boolean.class)
                        // GT fluid hatch tank: fillInternal only adds the output hatch lock on top of
                        // Forge's; the lock itself is canFillFluidType, which the checks honour.
                        || GT_HATCH_TANK.equals(type.getName()))
                    && declaredByFluidTank(type, "getFluid")
                    && declaredByFluidTank(type, "getCapacity");
        }
    };

    private static boolean declaredByFluidTank(Class<?> type, String name, Class<?>... params) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                c.getDeclaredMethod(name, params);
                return c == FluidTank.class;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
    }

    /** The plain tanks behind a known handler, or null when it is not one we understand. */
    @Nullable
    private static FluidTank[] tanks(@Nonnull Object handler, int depth) {
        if (depth > 3) {
            return null;
        }
        if (PLAIN_TANK.get(handler.getClass())) {
            return new FluidTank[]{(FluidTank) handler};
        }
        String name = handler.getClass().getName();
        try {
            if (GT_FLUID_PROXY.equals(name)) {
                Object input = Reflect.field(handler, "input");
                return input == null ? null : tanks(input, depth + 1);
            }
            if (GT_TANK_LIST.equals(name)) {
                // FluidTankList's entries are a final array: resolve them once per list.
                FluidTank[] known = LIST_TANKS.get(handler);
                lastDistinct = Boolean.TRUE.equals(LIST_DISTINCT.get(handler));
                if (known != null) {
                    return known == UNREADABLE ? null : known;
                }
                if (LIST_TANKS.size() >= MAX_HANDLERS * 4) {
                    LIST_TANKS.clear();
                }
                FluidTank[] resolved = listTanks(handler);
                boolean distinct = false;
                try {
                    distinct = Boolean.FALSE.equals(Reflect.invoke(handler, "allowSameFluidFill"));
                } catch (Throwable ignored) {
                }
                LIST_DISTINCT.put(handler, distinct);
                lastDistinct = distinct;
                LIST_TANKS.put(handler, resolved == null ? UNREADABLE : resolved);
                return resolved;
            }
        } catch (Throwable t) {
            return null;
        }
        return null;
    }

    /** Marker for a tank list we cannot read (an empty list is a real answer: it takes nothing). */
    private static final FluidTank[] UNREADABLE = new FluidTank[0];
    private static final Map<Object, FluidTank[]> LIST_TANKS = new WeakHashMap<>();
    private static final Map<Object, Boolean> LIST_DISTINCT = new WeakHashMap<>();
    /**
     * Set by {@link #tanks}: the tanks come from a GT FluidTankList built with
     * allowSameFluidFill=false. GT then fills a fluid that some tank already holds only into the
     * tanks holding it, never into an empty one (FluidTankList.fill). Server thread only.
     */
    private static boolean lastDistinct;

    @Nullable
    private static FluidTank[] listTanks(@Nonnull Object handler) {
        try {
            {
                Object list = Reflect.invoke(handler, "getFluidTanks");
                if (!(list instanceof Collection)) {
                    return null;
                }
                Collection<?> entries = (Collection<?>) list;
                FluidTank[] out = new FluidTank[entries.size()];
                int i = 0;
                for (Object entry : entries) {
                    Object tank = Reflect.invoke(entry, "getDelegate");
                    if (tank == null || !PLAIN_TANK.get(tank.getClass())) {
                        return null;
                    }
                    out[i++] = (FluidTank) tank;
                }
                return out;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /** True when the precheck can read this destination's tanks. */
    static boolean understood(@Nonnull IFluidHandler handler) {
        return tanks(peel(handler), 1) != null;
    }

    /** Type level: some tank is empty or already holds this fluid. True when not understood. */
    static boolean typeMayAccept(@Nonnull IFluidHandler handler, @Nonnull FluidStack fluid, int depth) {
        return check(handler, fluid, depth, false);
    }

    private static boolean check(@Nonnull IFluidHandler handler, @Nonnull FluidStack fluid, int depth, boolean room) {
        lastDistinct = false;
        FluidTank[] tanks = tanks(peel(handler), depth);
        boolean distinct = lastDistinct;
        if (tanks == null) {
            return true;
        }
        // No tanks at all (e.g. the input side of a GT output hatch): fills always return 0.
        boolean holdsIt = false;
        for (FluidTank t : tanks) {
            FluidStack in = t.getFluid();
            if (in != null && in.isFluidEqual(fluid)) {
                if (!room || in.amount < t.getCapacity()) {
                    return true;
                }
                holdsIt = true;
            }
        }
        if (distinct && holdsIt) {
            return false; // GT will not open an empty tank for a fluid it already holds
        }
        for (FluidTank t : tanks) {
            if (t.getFluid() == null && fillableType(t, fluid)) {
                return true;
            }
        }
        return false;
    }

    /** Room: some tank is empty, or holds this fluid below capacity. True when not understood. */
    static boolean hasRoom(@Nonnull IFluidHandler handler, @Nonnull FluidStack fluid, int depth) {
        return check(handler, fluid, depth, true);
    }

    /**
     * Forge's FluidTank.fill refuses a fluid when canFillFluidType is false; GT's machine input
     * tanks (FilteredFluidHandler) answer it from the recipe map, so an empty input tank of a
     * machine with no recipe for this fluid takes nothing. True when the check throws.
     */
    private static boolean fillableType(@Nonnull FluidTank tank, @Nonnull FluidStack fluid) {
        try {
            return tank.getCapacity() > 0 && tank.canFillFluidType(fluid);
        } catch (Throwable t) {
            return true;
        }
    }

    /** Changes when {@link #typeMayAccept} can answer differently (which fluid each tank holds). */
    static long contentSignature(@Nonnull IFluidHandler handler) {
        FluidTank[] tanks = tanks(peel(handler), 0);
        if (tanks == null) {
            return 0; // not understood: always "may accept", nothing to track
        }
        long sig = tanks.length;
        for (FluidTank t : tanks) {
            FluidStack in = t.getFluid();
            sig = sig * 31 + (in == null || in.getFluid() == null ? 0 : System.identityHashCode(in.getFluid()));
            sig = sig * 31 + (in == null || in.tag == null ? 0 : in.tag.hashCode());
        }
        return sig == Fingerprints.UNKNOWN ? sig + 1 : sig;
    }

    static void clearCache() {
        DIRECT.clear();
        LIST_TANKS.clear();
        LIST_DISTINCT.clear();
        TanklessRouteTable.clearCache();
    }

    public static String stats() {
        return "fluids: on=" + ENABLED + " typeRejects=" + TYPE_REJECTS.get() + " roomRejects=" + ROOM_REJECTS.get()
                + " coverMemo[hits=" + MEMO_HITS.get() + " misses=" + MEMO_MISSES.get() + " resets=" + MEMO_RESETS.get()
                + "] " + TanklessRouteTable.stats() + " errors=" + ERRORS.get();
    }

    // ------------------------------------------------------------------ key

    /** Fluid + NBT, as FluidStack.isFluidEqual compares them. */
    static final class FluidKey {
        static final FluidKey PROBE = new FluidKey();

        private Fluid fluid;
        private NBTTagCompound tag;
        private int hash;

        FluidKey set(FluidStack stack) {
            this.fluid = stack.getFluid();
            this.tag = stack.tag;
            this.hash = 31 * System.identityHashCode(fluid) + (tag == null ? 0 : tag.hashCode());
            return this;
        }

        FluidKey frozen() {
            FluidKey k = new FluidKey();
            k.fluid = fluid;
            k.tag = tag == null ? null : tag.copy();
            k.hash = hash;
            return k;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof FluidKey)) {
                return false;
            }
            FluidKey k = (FluidKey) o;
            return hash == k.hash && fluid == k.fluid && (tag == null ? k.tag == null : tag.equals(k.tag));
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
