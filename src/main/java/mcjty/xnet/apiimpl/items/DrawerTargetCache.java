package mcjty.xnet.apiimpl.items;

import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.items.IItemHandler;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cache of the final drawer target behind one XNet/GT ItemNetHandler.
 *
 * The cache is keyed by the handler instance because ItemChannelSettings already
 * keeps that handler for a few seconds. It stores the resolved route, cover and
 * cover configuration once; the hot path then only validates the route filter and
 * reads the current drawer slot/count.
 *
 * Only simple, safe cases are cached:
 *   - exactly one route;
 *   - target handler is a Storage Drawers DrawerItemHandler;
 *   - no cover, or a CoverRoboticArm in KEEP_EXACT/TRANSFER_EXACT mode.
 * Anything else returns null and the caller falls back to GT.
 *
 * No synchronization: XNet inserts run on the server thread. The value does not
 * reference the handler, so the WeakHashMap key can still be collected.
 */
public final class DrawerTargetCache {

    public static final long TTL_NANOS = 1_000_000_000L; // 20 ticks

    private static final Map<IItemHandler, Target> CACHE = new WeakHashMap<>();
    private static final Map<IItemHandler, Long> NO_TARGET = new WeakHashMap<>();
    private static final Map<IItemHandler, Map<DrawerSlotCache.ItemKey, Long>> NEGATIVE = new WeakHashMap<>();
    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong MISSES = new AtomicLong();
    private static final AtomicLong INVALID = new AtomicLong();
    private static final AtomicLong NEGATIVE_HITS = new AtomicLong();
    private static final AtomicLong NEGATIVE_ITEMS = new AtomicLong();

    private DrawerTargetCache() {
    }

    public enum CoverMode {
        NONE, KEEP_EXACT, TRANSFER_EXACT, UNSUPPORTED
    }

    public static final class Target {
        public final Object route;
        public final Object targetPipe;
        public final EnumFacing targetFacing;
        public final Object cover;
        public final IItemHandler drawer;
        public final CoverMode coverMode;
        public final Object filterContainer;
        public final Object itemFilter;
        public final int rate;
        public final long expires;

        Target(Object route, Object targetPipe, EnumFacing targetFacing, Object cover,
               IItemHandler drawer, CoverMode coverMode, Object filterContainer, Object itemFilter,
               int rate, long expires) {
            this.route = route;
            this.targetPipe = targetPipe;
            this.targetFacing = targetFacing;
            this.cover = cover;
            this.drawer = drawer;
            this.coverMode = coverMode;
            this.filterContainer = filterContainer;
            this.itemFilter = itemFilter;
            this.rate = rate;
            this.expires = expires;
        }
    }

    public static Target get(IItemHandler handler, ItemStack stack) {
        if (handler == null || stack.isEmpty()) {
            return null;
        }
        long now = System.nanoTime();

        // Item-specific negative cache: the handler has a drawer target, but this
        // item is rejected by the cover/filter, so it will always fall back to GT.
        if (isNegative(handler, stack, now)) {
            NEGATIVE_HITS.incrementAndGet();
            return null;
        }

        // Handler-level negative cache: this handler never resolves to a drawer.
        Long noTarget = NO_TARGET.get(handler);
        if (noTarget != null) {
            if (noTarget > now) {
                NEGATIVE_HITS.incrementAndGet();
                return null;
            }
            NO_TARGET.remove(handler);
        }

        Target cached = CACHE.get(handler);
        if (cached != null) {
            if (cached.expires > now && validate(cached, stack)) {
                HITS.incrementAndGet();
                return cached;
            }
            CACHE.remove(handler);
            INVALID.incrementAndGet();
        }

        MISSES.incrementAndGet();
        Target resolved = resolve(handler, stack, now + TTL_NANOS);
        if (resolved != null) {
            if (CACHE.size() > 512) {
                CACHE.clear();
            }
            CACHE.put(handler, resolved);
        } else {
            if (NO_TARGET.size() > 512) {
                NO_TARGET.clear();
            }
            NO_TARGET.put(handler, now + TTL_NANOS);
        }
        return resolved;
    }

    private static boolean isNegative(IItemHandler handler, ItemStack stack, long now) {
        Map<DrawerSlotCache.ItemKey, Long> items = NEGATIVE.get(handler);
        if (items == null || items.isEmpty()) {
            return false;
        }
        DrawerSlotCache.ItemKey key = new DrawerSlotCache.ItemKey(stack);
        Long expires = items.get(key);
        if (expires == null) {
            return false;
        }
        if (expires > now) {
            return true;
        }
        items.remove(key);
        if (items.isEmpty()) {
            NEGATIVE.remove(handler);
        }
        return false;
    }

    /** Mark (handler, item) as "drawer target exists but will never accept this item". */
    public static void markNegative(IItemHandler handler, ItemStack stack) {
        if (handler == null || stack.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        Map<DrawerSlotCache.ItemKey, Long> items = NEGATIVE.get(handler);
        if (items == null) {
            items = new java.util.HashMap<>();
            NEGATIVE.put(handler, items);
        }
        if (items.size() > 256) {
            items.clear();
        }
        items.put(new DrawerSlotCache.ItemKey(stack), now + TTL_NANOS);
        NEGATIVE_ITEMS.incrementAndGet();
    }

    private static boolean validate(Target target, ItemStack stack) {
        try {
            if (target.drawer == null || !DrawerInsertHelper.isDrawerHandler(target.drawer)) {
                return false;
            }
            if (!(target.targetPipe instanceof net.minecraft.tileentity.TileEntity)) {
                return false;
            }
            net.minecraft.tileentity.TileEntity te = (net.minecraft.tileentity.TileEntity) target.targetPipe;
            if (te.isInvalid() || te.getWorld() == null) {
                return false;
            }
            // The drawer behind the target can fill up after it was cached. Re-check on every use.
            if (!DrawerSlotCache.hasFreeRealSlot(target.drawer, stack)) {
                return false;
            }
            // The drawer may have been locked to a different item after caching.
            if (DrawerSlotCache.isLockedToDifferentItem(target.drawer, stack)) {
                return false;
            }
            // The route can have filters; the cached target is only valid for a
            // stack that the route still accepts.
            Object matches = GtPipeDrawerHelper.invoke(target.route, "matchesFilters", stack);
            return matches instanceof Boolean && (Boolean) matches;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Target resolve(IItemHandler handler, ItemStack stack, long expires) {
        try {
            Object net = GtPipeDrawerHelper.invoke(handler, "getNet");
            EnumFacing facing = (EnumFacing) GtPipeDrawerHelper.invoke(handler, "getFacing");
            Object pipe = GtPipeDrawerHelper.field(handler, "pipe");
            if (net == null || facing == null || pipe == null) {
                return null;
            }
            BlockPos pipePos = (BlockPos) GtPipeDrawerHelper.invoke(pipe, "getPipePos");
            World world = ((net.minecraft.tileentity.TileEntity) pipe).getWorld();
            if (world == null) {
                return null;
            }

            @SuppressWarnings("unchecked")
            List<Object> routes = (List<Object>) GtPipeDrawerHelper.invoke(net, "getNetData", pipePos, facing);
            if (routes == null || routes.size() != 1) {
                return null;
            }
            Object route = routes.get(0);
            Object matches = GtPipeDrawerHelper.invoke(route, "matchesFilters", stack);
            if (!(matches instanceof Boolean) || !((Boolean) matches)) {
                return null;
            }

            Object targetPipe = GtPipeDrawerHelper.invoke(route, "getTargetPipe");
            EnumFacing targetFacing = (EnumFacing) GtPipeDrawerHelper.invoke(route, "getTargetFacing");
            if (targetPipe == null || targetFacing == null) {
                return null;
            }
            IItemHandler drawer = GtPipeDrawerHelper.getTargetHandler(targetPipe, targetFacing);
            if (drawer == null || !DrawerInsertHelper.isDrawerHandler(drawer)) {
                return null;
            }
            // Same rule as the direct cache: LOCK_POPULATED drawers with no registered item
            // accept nothing, so this target is never a candidate.
            if (DrawerSlotCache.allSlotsLockedWithoutItem(drawer)) {
                return null;
            }
            // Item-type filter: a drawer locked to another item never accepts this stack.
            if (DrawerSlotCache.isLockedToDifferentItem(drawer, stack)) {
                return null;
            }
            // No free drawer slot for this stack (all full or locked to other items): skip.
            if (!DrawerSlotCache.hasFreeRealSlot(drawer, stack)) {
                return null;
            }

            Object cover = GtPipeDrawerHelper.getCover(targetPipe, targetFacing);
            if (cover == null) {
                return new Target(route, targetPipe, targetFacing, null, drawer,
                        CoverMode.NONE, null, null, 0, expires);
            }

            if (!GtPipeDrawerHelper.isRobotArm(cover)) {
                // Shutters/filters/other covers: do not bypass them.
                return null;
            }
            Object modeObj = GtPipeDrawerHelper.invoke(cover, "getTransferMode");
            String mode = modeObj == null ? "" : modeObj.toString();
            Object container = GtPipeDrawerHelper.invoke(cover, "getItemFilterContainer");
            Object wrapper = container == null ? null : GtPipeDrawerHelper.invoke(container, "getFilterWrapper");
            Object filter = wrapper == null ? null : GtPipeDrawerHelper.invoke(wrapper, "getItemFilter");
            Object rateObj = GtPipeDrawerHelper.invoke(cover, "getTransferRate");
            int rate = rateObj instanceof Integer ? (Integer) rateObj : 0;

            if ("KEEP_EXACT".equals(mode)) {
                if (filter == null || filter.getClass().getName().contains("SmartItemFilter")) {
                    return null;
                }
                return new Target(route, targetPipe, targetFacing, cover, drawer,
                        CoverMode.KEEP_EXACT, container, filter, rate, expires);
            }
            if ("TRANSFER_EXACT".equals(mode)) {
                return new Target(route, targetPipe, targetFacing, cover, drawer,
                        CoverMode.TRANSFER_EXACT, container, filter, rate, expires);
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void clearCache() {
        CACHE.clear();
        NO_TARGET.clear();
        NEGATIVE.clear();
    }

    public static String stats() {
        return "targetHits=" + HITS.get() + " targetMiss=" + MISSES.get() + " targetInvalid=" + INVALID.get()
                + " negativeHits=" + NEGATIVE_HITS.get() + " negativeItems=" + NEGATIVE_ITEMS.get();
    }
}
