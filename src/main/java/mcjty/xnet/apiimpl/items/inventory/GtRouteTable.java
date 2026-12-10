package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemStackHandler;

import javax.annotation.Nullable;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * XNet-side copy of GregTech's ItemNetHandler.insertItem() for the common case, with the
 * per-route lookups cached.
 *
 * GT (2.8.10) does this on EVERY insert/simulate into a pipe: for every route of the net,
 * look up the cover on the target pipe, look up the cover holder capability of the
 * destination tile (getCoverOnNeighbour), resolve the destination IItemHandler capability
 * (getTargetCapability) and only then insert. In the spark profile of 2026-12-09 those
 * lookups were about half of XNet's cost.
 *
 * This class resolves them once per {@link #TTL} ticks per pipe handler and then runs the
 * same algorithm as ItemNetHandler.insertFirst()/insert(ItemRoutePath):
 *   - routes in GT's order (net.getNetData, sorted by priority); the cached table is
 *     dropped as soon as GT returns a different route list;
 *   - pipe throughput: the same per-second budget ((int)(rate*64+0.5)) against the same
 *     counter (TileEntityItemPipe.getTransferredItems/addTransferredItems);
 *   - route filters (ItemRoutePath.matchesFilters), checked live;
 *   - cover on the target pipe: the same getCapability(testHandler)/extractItem test,
 *     evaluated live, so shutters, filters and conveyors behave as in GT;
 *   - robot arms (EXPORT on the pipe, IMPORT on the destination): delegated to GT's own
 *     ItemNetHandler.insertOverRobotArm (with ignoreLimit=true, throughput counted here);
 *   - plain destinations: GTTransferUtils.insertItem for generic inventories (exactly what
 *     GT calls), or the registered InventoryHandler (Storage Drawers: direct slot instead of
 *     the virtual slot 0 full scan), after its cheap canAccept() pre-check.
 *
 * Anything else is left to GT untouched: a blocked face, any cover on the source side
 * (conveyors with round robin, filters), a null facing, or any reflection error.
 *
 * What can differ from GT, by design:
 *   - cover presence and destination handlers are cached for up to 1 s, so a cover or
 *     inventory added/removed in that second is seen up to 1 s late (the cover's own state,
 *     e.g. a shutter toggle or a filter change, is read live);
 *   - in a simulated TRANSFER_EXACT, GT counts the amount twice against the throughput
 *     budget (its internal test insert); here it is counted once. Real inserts are equal.
 */
final class GtRouteTable {

    static final long TTL = 20; // ticks

    private static final Map<IItemHandler, GtRouteTable> TABLES = new WeakHashMap<>();

    private static final Reflect.ClassMatcher ROBOT_ARM = new Reflect.ClassMatcher("gregtech.common.covers.CoverRoboticArm");
    /** Item filter cover (plain or ore dictionary filter): CoverItemFilter and subclasses. */
    private static final Reflect.ClassMatcher ITEM_FILTER_COVER = new Reflect.ClassMatcher("gregtech.common.covers.CoverItemFilter");
    private static final String GT_TRANSFER_UTILS = "gregtech.api.util.GTTransferUtils";
    private static final String GT_TILE_CAPABILITIES = "gregtech.api.capability.GregtechTileCapabilities";

    private static Method gtInsertItem;
    private static Capability<?> coverHolderCapability;
    private static boolean gtLookupsFailed = false;

    private final Object net;
    private final TileEntity pipe;
    private final EnumFacing facing;
    private final List<?> routeList;
    private final long expires;
    private final boolean simpleSource;
    private final RouteEntry[] routes;
    private final ItemStackHandler testHandler = new ItemStackHandler(1);
    /**
     * Hash of everything the static part of the type filter depends on: the route list
     * identity, each destination block and the saved state of every cover on a target pipe
     * face or a destination face. Computed once when the table is built (at most every TTL
     * ticks), so callers compare one number instead of walking the routes. UNKNOWN when a
     * cover's state could not be read.
     */
    final long staticSignature;
    /** Tick in which get() last validated this table (net, pipe, destinations). */
    private long validatedTick = Long.MIN_VALUE;

    private static final class RouteEntry {
        final Object route;
        final int maxPerSecond;
        @Nullable final Object pipeCover;
        @Nullable final Object tileCover;
        @Nullable final TileEntity destTe;
        @Nullable final IItemHandler dest;
        @Nullable final InventoryHandler inventory;
        /**
         * For a filter/shutter cover on the target pipe: a hash of its class and saved state
         * (filter items, mode, ignore meta/NBT, shutter open/closed), read when the table is
         * built (at most every {@link #TTL} ticks), so a change shows up within a second.
         * {@link Fingerprints#UNKNOWN} when there is no such cover or it could not be read.
         */
        final long gateState;
        /**
         * For an item filter cover on the destination block (e.g. an ore dictionary filter on a
         * machine's input bus): hash of its saved state (mode, blacklist, filter contents or
         * expression), read at table build. UNKNOWN when there is none or it could not be read.
         */
        final long tileFilterState;
        /**
         * Saved state of any cover on the target pipe (conveyor, robot arm, filter, shutter):
         * the live test in mayAcceptType depends only on it. UNKNOWN without a cover.
         */
        final long pipeCoverState;
        /** Saved state of any cover on the destination block face; UNKNOWN without a cover. */
        final long tileCoverState;

        RouteEntry(Object route, int maxPerSecond, Object pipeCover, Object tileCover,
                   TileEntity destTe, IItemHandler dest, InventoryHandler inventory) {
            this.gateState = gateState(pipeCover);
            this.tileFilterState = ITEM_FILTER_COVER.matches(tileCover) ? gateState(tileCover) : Fingerprints.UNKNOWN;
            this.pipeCoverState = coverState(pipeCover);
            this.tileCoverState = coverState(tileCover);
            this.route = route;
            this.maxPerSecond = maxPerSecond;
            this.pipeCover = pipeCover;
            this.tileCover = tileCover;
            this.destTe = destTe;
            this.dest = dest;
            this.inventory = inventory;
        }
    }

    private GtRouteTable(Object net, TileEntity pipe, EnumFacing facing, List<?> routeList, long expires,
                         boolean simpleSource, RouteEntry[] routes) {
        this.net = net;
        this.pipe = pipe;
        this.facing = facing;
        this.routeList = routeList;
        this.expires = expires;
        this.simpleSource = simpleSource;
        this.routes = routes;
        this.staticSignature = computeStaticSignature(routeList, routes);
    }

    private static long computeStaticSignature(@Nullable List<?> routeList, RouteEntry[] routes) {
        if (routeList == null) {
            return Fingerprints.UNKNOWN;
        }
        long sig = System.identityHashCode(routeList);
        for (RouteEntry e : routes) {
            sig = Fingerprints.combine(sig, System.identityHashCode(e.destTe));
            sig = Fingerprints.combine(sig, System.identityHashCode(e.dest));
            if (e.pipeCover != null) {
                sig = Fingerprints.combine(sig, e.pipeCoverState);
            }
            if (e.tileCover != null) {
                sig = Fingerprints.combine(sig, e.tileCoverState);
            }
            if (sig == Fingerprints.UNKNOWN) {
                return sig;
            }
        }
        return sig;
    }

    /** Set by insert(): a route was skipped because the pipe's per-second limit was reached. */
    static boolean lastThroughputLimited;

    /** Route list identity + every destination's content fingerprint (see Fingerprints). */
    /** Why a pipe's fingerprint came out (un)known; counted once per pipe per tick (memoised). */
    enum FpReason { KNOWN, KNOWN_GATED, SOURCE_COVER, NO_ROUTES, PIPE_COVER, TILE_COVER, NESTED_PIPE, DEST_DRAWER, DEST_UNKNOWN }

    static final java.util.concurrent.atomic.AtomicLong[] FP_REASONS = new java.util.concurrent.atomic.AtomicLong[FpReason.values().length];

    static {
        for (int i = 0; i < FP_REASONS.length; i++) {
            FP_REASONS[i] = new java.util.concurrent.atomic.AtomicLong();
        }
    }

    static String fpReasonStats() {
        StringBuilder sb = new StringBuilder("fp[");
        for (FpReason r : FpReason.values()) {
            if (r.ordinal() > 0) {
                sb.append(' ');
            }
            sb.append(r.name().toLowerCase()).append('=').append(FP_REASONS[r.ordinal()].get());
        }
        return sb.append(']').toString();
    }

    /** Pipe covers whose own state decides what passes: item filters and shutters. */
    private static final ClassValue<Boolean> PIPE_GATE = new ClassValue<Boolean>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                String n = c.getSimpleName();
                if (n.contains("Filter") || n.contains("Shutter")) {
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        }
    };
    private static final class GateMatcher {
        boolean matches(Object o) {
            return o != null && PIPE_GATE.get(o.getClass());
        }
    }
    private static final GateMatcher PIPE_GATE_COVER = new GateMatcher();

    /** Hash of a gating pipe cover's saved state, or UNKNOWN when absent or unreadable. */
    static long gateState(@Nullable Object cover) {
        if (cover == null || !PIPE_GATE_COVER.matches(cover)) {
            return Fingerprints.UNKNOWN;
        }
        return coverState(cover);
    }

    /** Hash of any cover's class and saved state, or UNKNOWN when absent or unreadable. */
    static long coverState(@Nullable Object cover) {
        if (cover == null) {
            return Fingerprints.UNKNOWN;
        }
        try {
            net.minecraft.nbt.NBTTagCompound tag = new net.minecraft.nbt.NBTTagCompound();
            Reflect.invoke(cover, "writeToNBT", tag);
            long h = Fingerprints.combine(cover.getClass().getName().hashCode(), tag.hashCode());
            return h == Fingerprints.UNKNOWN ? h + 1 : h;
        } catch (Throwable t) {
            return Fingerprints.UNKNOWN;
        }
    }

    private static long unknown(FpReason r) {
        FP_REASONS[r.ordinal()].incrementAndGet();
        return Fingerprints.UNKNOWN;
    }

    long fingerprint() {
        if (!simpleSource) {
            return unknown(FpReason.SOURCE_COVER);
        }
        if (routeList == null) {
            return unknown(FpReason.NO_ROUTES);
        }
        long fp = System.identityHashCode(routeList);
        boolean gated = false;
        for (RouteEntry e : routes) {
            if (e.dest == null) {
                continue;
            }
            // Covers: a robot arm (keep exact, supply) or a conveyor decides from the
            // destination's contents, which the fingerprint already hashes; their own settings
            // are configuration, bounded by the negative cache's maximum age. Filter and shutter
            // covers on the pipe gate items on their own state, so those stay excluded.
            if (e.pipeCover != null && PIPE_GATE_COVER.matches(e.pipeCover)) {
                // Filter/shutter: fine as long as its saved state could be read; it then
                // becomes part of the fingerprint. pipe_cover now counts unreadable ones.
                if (e.gateState == Fingerprints.UNKNOWN) {
                    return unknown(FpReason.PIPE_COVER);
                }
                gated = true;
                fp = Fingerprints.combine(fp, e.gateState);
            }
            InventoryHandler inv = e.inventory == null ? GenericItemHandler.INSTANCE : e.inventory;
            if (inv instanceof GtItemPipeHandler) {
                return unknown(FpReason.NESTED_PIPE);
            }
            fp = Fingerprints.combine(fp, Fingerprints.of(inv, e.dest));
            if (fp == Fingerprints.UNKNOWN) {
                return unknown(inv instanceof StorageDrawersHandler ? FpReason.DEST_DRAWER : FpReason.DEST_UNKNOWN);
            }
        }
        FP_REASONS[(gated ? FpReason.KNOWN_GATED : FpReason.KNOWN).ordinal()].incrementAndGet();
        return fp;
    }

    /** Is this pipe handled here (true) or must the whole call go to GT (false)? */
    boolean isFastPathUsable() {
        return simpleSource;
    }

    // ------------------------------------------------------------------ lookup

    /** The table for this GT pipe handler, or null when it cannot be built (use GT). */
    @Nullable
    static GtRouteTable get(IItemHandler handler) {
        try {
            long now = TickClock.now();
            GtRouteTable cached = TABLES.get(handler);
            // Already validated this tick: every pre-check, type check and insert of the same
            // tick shares it (they are many: one per item and consumer).
            if (cached != null && cached.validatedTick == now) {
                return cached;
            }
            Object net = Reflect.invoke(handler, "getNet");
            // Hot path: a live table for the same net. Route list changes inside the TTL are
            // accepted as stale for at most TTL ticks, like cover and destination presence.
            if (cached != null && cached.net == net && TickClock.isLive(now, cached.expires, TTL)
                    && !cached.pipe.isInvalid() && cached.destinationsValid()) {
                cached.validatedTick = now;
                return cached;
            }
            Object pipeObj = Reflect.field(handler, "pipe");
            EnumFacing facing = (EnumFacing) Reflect.invoke(handler, "getFacing");
            if (net == null || !(pipeObj instanceof TileEntity) || facing == null) {
                return null;
            }
            TileEntity pipe = (TileEntity) pipeObj;
            if (pipe.isInvalid() || pipe.getWorld() == null) {
                TABLES.remove(handler);
                return null;
            }
            Object pipePos = Reflect.invoke(pipe, "getPipePos");
            List<?> routeList = (List<?>) Reflect.invoke(net, "getNetData", pipePos, facing);
            GtRouteTable table = cached;
            if (table != null && table.net == net && table.pipe == pipe && table.routeList == routeList
                    && TickClock.isLive(now, table.expires, TTL) && table.destinationsValid()) {
                table.validatedTick = now;
                return table;
            }
            table = build(net, pipe, facing, routeList, now + TTL);
            if (table != null) {
                table.validatedTick = now;
            }
            if (TABLES.size() > 4096) {
                TABLES.clear();
            }
            if (table == null) {
                TABLES.remove(handler);
            } else {
                TABLES.put(handler, table);
            }
            return table;
        } catch (Throwable t) {
            TABLES.remove(handler);
            return null;
        }
    }

    private boolean destinationsValid() {
        for (RouteEntry e : routes) {
            if (e.destTe != null && e.destTe.isInvalid()) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    private static GtRouteTable build(Object net, TileEntity pipe, EnumFacing facing, List<?> routeList, long expires)
            throws Exception {
        if (!gtLookups()) {
            return null;
        }
        // Source side, as in ItemNetHandler.insertItem: any cover on the pipe face or on the
        // block it faces (conveyor round robin, import filter) -> leave inserts to GT. The
        // routes are still resolved: a source cover can only narrow what gets through, so the
        // type filter (mayAcceptType) stays a safe superset.
        Object sourcePipeCover = coverOnPipe(pipe, facing);
        Object sourceTileCover = coverOnNeighbour(pipe, facing);
        boolean simpleSource = sourcePipeCover == null && sourceTileCover == null;
        if (routeList == null) {
            return new GtRouteTable(net, pipe, facing, null, expires, false, new RouteEntry[0]);
        }
        RouteEntry[] entries = new RouteEntry[routeList.size()];
        for (int i = 0; i < entries.length; i++) {
            Object route = routeList.get(i);
            Object props = Reflect.invoke(route, "getProperties");
            float rate = ((Number) Reflect.invoke(props, "getTransferRate")).floatValue();
            int maxPerSecond = (int) ((rate * 64) + 0.5);
            Object targetPipe = Reflect.invoke(route, "getTargetPipe");
            EnumFacing targetFacing = (EnumFacing) Reflect.invoke(route, "getTargetFacing");
            Object pipeCover = coverOnPipe(targetPipe, targetFacing);
            Object tileCover = coverOnNeighbour(targetPipe, targetFacing);
            TileEntity destTe = (TileEntity) Reflect.invoke(targetPipe, "getNeighbor", targetFacing);
            IItemHandler dest = (IItemHandler) Reflect.invoke(route, "getHandler");
            InventoryHandler inventory = dest == null ? null : InventoryHandlerRegistry.get(destTe, dest);
            entries[i] = new RouteEntry(route, maxPerSecond, pipeCover, tileCover, destTe, dest, inventory);
        }
        return new GtRouteTable(net, pipe, facing, routeList, expires, simpleSource, entries);
    }

    private static synchronized boolean gtLookups() {
        if (gtInsertItem != null && coverHolderCapability != null) {
            return true;
        }
        if (gtLookupsFailed) {
            return false;
        }
        try {
            gtInsertItem = Class.forName(GT_TRANSFER_UTILS)
                    .getMethod("insertItem", IItemHandler.class, ItemStack.class, boolean.class);
            coverHolderCapability = (Capability<?>) Class.forName(GT_TILE_CAPABILITIES)
                    .getField("CAPABILITY_COVER_HOLDER").get(null);
            return gtInsertItem != null && coverHolderCapability != null;
        } catch (Throwable t) {
            gtLookupsFailed = true;
            return false;
        }
    }

    @Nullable
    private static Object coverOnPipe(Object pipe, EnumFacing side) throws Exception {
        Object coverable = Reflect.invoke(pipe, "getCoverableImplementation");
        return coverable == null ? null : Reflect.invoke(coverable, "getCoverAtSide", side);
    }

    /** Same as ItemNetHandler.getCoverOnNeighbour. */
    @Nullable
    private static Object coverOnNeighbour(Object pipe, EnumFacing side) throws Exception {
        TileEntity tile = (TileEntity) Reflect.invoke(pipe, "getNeighbor", side);
        if (tile == null) {
            return null;
        }
        Object holder = tile.getCapability(coverHolderCapability, side.getOpposite());
        return holder == null ? null : Reflect.invoke(holder, "getCoverAtSide", side.getOpposite());
    }

    // ------------------------------------------------------------------ queries

    /**
     * Conservative pre-check: false only if no route can take any of the stack. A route is
     * out when GT's route filters, a filter/shutter (or conveyor/arm manual I/O) cover on the
     * target pipe or an item filter cover on the destination block refuse the item, or when
     * the destination reports it has no room (see {@link InventoryHandler#canAccept}; covers
     * only narrow what GT inserts, so the destination's room is an upper bound for any
     * cover). Throughput is not considered.
     */
    boolean mayAccept(ItemStack stack) throws Exception {
        for (RouteEntry e : routes) {
            if (e.dest == null) {
                continue;
            }
            if (!matches(e, stack) || !coversPass(e, stack) || keepExactSatisfied(e, stack)) {
                continue;
            }
            if (e.inventory == null || e.inventory.canAccept(e.dest, stack)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ type filter

    /**
     * Changes whenever {@link #mayAcceptType} can answer differently for some item: the route
     * list, each destination block, the covers on the target pipes (a filter or shutter by its
     * saved state, any other cover by its class), the destination block's cover and each
     * destination's {@link InventoryHandler#typeSignature}. Amounts are not part of it, so a
     * drawer that only fills or drains leaves it unchanged. UNKNOWN when it cannot be tracked.
     *
     * Not covered: route filters on intermediate pipes (GT evaluates them live and keeps no
     * state we can hash cheaply); the caller bounds those with a maximum age.
     */
    long typeSignature() {
        long sig = staticSignature;
        if (sig == Fingerprints.UNKNOWN) {
            return sig;
        }
        for (RouteEntry e : routes) {
            if (e.dest == null) {
                continue;
            }
            InventoryHandler inv = e.inventory == null ? GenericItemHandler.INSTANCE : e.inventory;
            if (inv instanceof GtItemPipeHandler) {
                continue; // nested pipe: always "may accept", nothing to track
            }
            long part = inv == GenericItemHandler.INSTANCE
                    ? GenericItemHandler.contentSignature(e.dest) : inv.typeSignature(e.dest);
            sig = Fingerprints.combine(sig, part);
            if (sig == Fingerprints.UNKNOWN) {
                return sig;
            }
        }
        return sig;
    }

    /**
     * Static half of {@link #mayAcceptType}: the routes whose filters and covers let this item
     * through (GT route filters, target pipe cover, destination filter cover, a conveyor or
     * robot arm's manual I/O rules on the destination). Depends only on what
     * {@link #staticSignature} hashes, plus GT's live intermediate route filters, which the
     * caller bounds with a maximum age. Indices into this table's routes.
     */
    int[] staticRoutes(ItemStack stack) throws Exception {
        int[] out = new int[routes.length];
        int n = 0;
        for (int i = 0; i < routes.length; i++) {
            RouteEntry e = routes[i];
            if (e.dest == null || !matches(e, stack) || !coversPass(e, stack)) {
                continue;
            }
            InventoryHandler inv = e.inventory == null ? GenericItemHandler.INSTANCE : e.inventory;
            if (inv == GenericItemHandler.INSTANCE && !GenericItemHandler.coverRulesPass(e.dest, stack)) {
                continue;
            }
            out[n++] = i;
        }
        return n == out.length ? out : java.util.Arrays.copyOf(out, n);
    }

    /**
     * Dynamic half of {@link #mayAcceptType} over the routes from {@link #staticRoutes}: can
     * the destination's current contents take this item type (no empty slot and none of this
     * item, a drawer locked to another item, an output bus)? Cheap: no filter is evaluated.
     */
    boolean mayAcceptContents(int[] staticRoutes, ItemStack stack) {
        for (int i : staticRoutes) {
            if (i >= routes.length) {
                return true; // defensive: table changed under the same signature
            }
            RouteEntry e = routes[i];
            InventoryHandler inv = e.inventory == null ? GenericItemHandler.INSTANCE : e.inventory;
            if (inv instanceof GtItemPipeHandler) {
                return true;
            }
            boolean ok = inv == GenericItemHandler.INSTANCE
                    ? GenericItemHandler.contentsMayAccept(e.dest, stack) : inv.mayAcceptType(e.dest, stack);
            if (ok) {
                return true;
            }
        }
        return false;
    }

    /**
     * Type-level answer for the whole pipe: false only if no route could ever deliver this
     * item, whatever the amounts: every route is filtered out (route filters, filter or
     * shutter cover on the target pipe) or ends in an inventory whose
     * {@link InventoryHandler#mayAcceptType} is false. Routes with any other cover (conveyor,
     * robot arm, a cover on the destination block) and nested pipes count as "may accept".
     * Throughput, blocked faces and source covers are ignored: they only narrow what passes.
     */
    boolean mayAcceptType(ItemStack stack) throws Exception {
        return mayAcceptContents(staticRoutes(stack), stack);
    }

    /** The covers on this route (target pipe face, destination block) let the item through. */
    private boolean coversPass(RouteEntry e, ItemStack stack) throws Exception {
        if (e.pipeCover != null) {
            // Same test as insert() and GT: the cover's handler wrapper decides from the
            // cover's own state (filter/shutter; conveyor or robot arm only through their
            // manual I/O mode). A robot arm's keep/transfer-exact only limits amounts and
            // still inserts into the destination, so the destination check below applies.
            testHandler.setStackInSlot(0, stack.copy());
            try {
                Object cap = Reflect.invoke(e.pipeCover, "getCapability",
                        CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, testHandler);
                boolean blocked = cap == null || (cap != testHandler
                        && ((IItemHandler) cap).extractItem(0, stack.getCount(), true).isEmpty());
                if (blocked) {
                    return false;
                }
            } finally {
                testHandler.setStackInSlot(0, ItemStack.EMPTY);
            }
        }
        // Other covers on the destination block (conveyor, robot arm in IMPORT mode) wrap
        // the handler GT inserts into: the destination check below reads them.
        if (e.tileCover != null && ITEM_FILTER_COVER.matches(e.tileCover)) {
            // GT inserts through the handler this cover wraps (ItemHandlerFiltered): it
            // refuses everything in FILTER_EXTRACT mode, and otherwise whatever the filter
            // (item list or ore dictionary expression, black/whitelist) does not match.
            // Read directly instead of through getCapability, which would replace the
            // cover's cached wrapper.
            if ("FILTER_EXTRACT".equals(String.valueOf(Reflect.invoke(e.tileCover, "getFilterMode")))) {
                return false;
            }
            Object match = Reflect.invoke(e.tileCover, "testItemStack", stack);
            if (!(match instanceof Boolean) || !(Boolean) match) {
                return false;
            }
        }
        return true;
    }

    private static Method gtCountStack;
    private static boolean gtCountStackFailed;

    /** ItemNetHandler.countStack(IItemHandler, ItemStack, CoverRoboticArm, boolean), or null. */
    @Nullable
    private static synchronized Method countStackMethod() {
        if (gtCountStack == null && !gtCountStackFailed) {
            try {
                for (Method m : Class.forName("gregtech.common.pipelike.itempipe.net.ItemNetHandler").getMethods()) {
                    if (m.getName().equals("countStack") && m.getParameterCount() == 4
                            && java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                        gtCountStack = m;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
            gtCountStackFailed = gtCountStack == null;
        }
        return gtCountStack;
    }

    /**
     * True when a robot arm in KEEP_EXACT mode on this route would insert nothing because the
     * destination already holds its amount: the same computation as
     * ItemNetHandler.insertOverRobotArm (rate from the arm's filter slot or its global stack
     * size, minus countStack). Amount based, so only used by the room pre-check, never by the
     * type filter. False when unsure.
     */
    private static boolean keepExactSatisfied(RouteEntry e, ItemStack stack) {
        try {
            Object arm = robotArm(e);
            if (arm == null || !"KEEP_EXACT".equals(String.valueOf(Reflect.invoke(arm, "getTransferMode")))) {
                return false;
            }
            Method count = countStackMethod();
            if (count == null) {
                return false;
            }
            Object filters = Reflect.invoke(arm, "getItemFilterContainer");
            Object index = Reflect.invoke(filters, "matchItemStack", stack);
            boolean specific = index instanceof Integer;
            int rate = ((Number) (specific
                    ? Reflect.invoke(filters, "getSlotTransferLimit", index)
                    : Reflect.invoke(filters, "getTransferStackSize"))).intValue();
            int held = ((Number) count.invoke(null, e.dest, stack, arm, specific)).intValue();
            return rate - held <= 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean matches(RouteEntry e, ItemStack stack) throws Exception {
        Object r = Reflect.invoke(e.route, "matchesFilters", stack);
        return r instanceof Boolean && (Boolean) r;
    }

    // ------------------------------------------------------------------ insert

    /** Remaining stack after an insert into this pipe; same contract as IItemHandler.insertItem. */
    ItemStack insert(IItemHandler gtHandler, ItemStack stack, boolean simulate) throws InsertFailure {
        ItemStack current = stack;
        lastThroughputLimited = false;
        try {
            if ((Boolean) Reflect.invoke(pipe, "isFaceBlocked", facing)) {
                return stack;
            }
            int transferred = ((Number) Reflect.invoke(pipe, "getTransferredItems")).intValue();
            for (RouteEntry e : routes) {
                int allowed = Math.max(0, Math.min(e.maxPerSecond - transferred, current.getCount()));
                if (allowed == 0) {
                    lastThroughputLimited = true;
                    continue;
                }
                if (!matches(e, current)) {
                    continue;
                }
                if (e.pipeCover != null) {
                    testHandler.setStackInSlot(0, current.copy());
                    Object cap = Reflect.invoke(e.pipeCover, "getCapability",
                            CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, testHandler);
                    boolean blocked = cap == null || (cap != testHandler
                            && (allowed = ((IItemHandler) cap).extractItem(0, allowed, true).getCount()) <= 0);
                    testHandler.setStackInSlot(0, ItemStack.EMPTY);
                    if (blocked) {
                        continue;
                    }
                }
                if (e.dest == null) {
                    continue; // GT inserts into a null handler: nothing happens
                }
                Object arm = robotArm(e);
                ItemStack remaining;
                if (arm != null) {
                    remaining = (ItemStack) Reflect.invoke(gtHandler, "insertOverRobotArm",
                            e.dest, arm, current, simulate, allowed, true);
                } else {
                    remaining = insertPlain(e, current, simulate, allowed);
                }
                int inserted = current.getCount() - remaining.getCount();
                if (inserted > 0) {
                    transferred += inserted;
                    if (!simulate) {
                        Reflect.invoke(pipe, "addTransferredItems", inserted);
                    }
                }
                current = remaining;
                if (current.isEmpty()) {
                    return ItemStack.EMPTY;
                }
            }
            return current;
        } catch (Throwable t) {
            throw new InsertFailure(current, t);
        }
    }

    /** Robot arm that GT would use for this route (pipe EXPORT, else tile IMPORT), or null. */
    @Nullable
    private static Object robotArm(RouteEntry e) throws Exception {
        if (e.pipeCover != null && ROBOT_ARM.matches(e.pipeCover)
                && "EXPORT".equals(String.valueOf(Reflect.invoke(e.pipeCover, "getConveyorMode")))) {
            return e.pipeCover;
        }
        if (e.tileCover != null && ROBOT_ARM.matches(e.tileCover)
                && "IMPORT".equals(String.valueOf(Reflect.invoke(e.tileCover, "getConveyorMode")))) {
            return e.tileCover;
        }
        return null;
    }

    /** ItemNetHandler.insert(IItemHandler, stack, simulate, allowed, ignoreLimit). */
    private static ItemStack insertPlain(RouteEntry e, ItemStack stack, boolean simulate, int allowed) throws Exception {
        if (stack.getCount() == allowed) {
            return insertDest(e, stack, simulate);
        }
        ItemStack toInsert = stack.copy();
        toInsert.setCount(Math.min(allowed, stack.getCount()));
        int r = insertDest(e, toInsert, simulate).getCount();
        ItemStack remainder = stack.copy();
        remainder.setCount(r + (stack.getCount() - toInsert.getCount()));
        return remainder;
    }

    private static ItemStack insertDest(RouteEntry e, ItemStack stack, boolean simulate) throws Exception {
        InventoryHandler inventory = e.inventory;
        if (inventory == null || inventory instanceof GtItemPipeHandler) {
            return (ItemStack) gtInsertItem.invoke(null, e.dest, stack, simulate);
        }
        if (!inventory.canAccept(e.dest, stack)) {
            return stack;
        }
        if (inventory == GenericItemHandler.INSTANCE) {
            return (ItemStack) gtInsertItem.invoke(null, e.dest, stack, simulate);
        }
        return inventory.insert(e.dest, stack, simulate);
    }

    static void clearCache() {
        TABLES.clear();
    }

    /** Thrown when the fast path failed half way; carries what is left to insert. */
    static final class InsertFailure extends Exception {
        final ItemStack remaining;

        InsertFailure(ItemStack remaining, Throwable cause) {
            super(cause);
            this.remaining = remaining;
        }
    }
}
