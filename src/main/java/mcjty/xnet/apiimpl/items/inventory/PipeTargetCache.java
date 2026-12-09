package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cache of the final destination behind one GT ItemNetHandler.
 *
 * The cache is keyed by the handler instance because ItemChannelSettings already keeps
 * that handler for a few seconds. It stores the resolved route, cover and cover
 * configuration once, plus the {@link InventoryHandler} registered for the destination;
 * the hot path then only validates the route filter and asks that handler.
 *
 * Only simple, safe cases are cached:
 *   - exactly one route;
 *   - the destination's InventoryHandler allows a pipe bypass (today: Storage Drawers);
 *   - no cover, or a CoverRoboticArm in KEEP_EXACT/TRANSFER_EXACT mode.
 * Anything else returns null and the caller falls back to GT.
 *
 * Negative results are cached per (handler, item) when the reason depends on the item, and
 * per handler only when the route itself cannot be bypassed (several routes, unsupported
 * cover, destination without a bypass-capable handler).
 *
 * No synchronization: XNet inserts run on the server thread. The value does not
 * reference the handler, so the WeakHashMap key can still be collected.
 */
final class PipeTargetCache {

    static final long TTL = 20; // ticks (TickClock)

    private static final Map<IItemHandler, Target> CACHE = new WeakHashMap<>();
    private static final Map<IItemHandler, Long> NO_TARGET = new WeakHashMap<>();
    private static final Map<IItemHandler, Map<DrawerSlotCache.ItemKey, Long>> NEGATIVE = new WeakHashMap<>();
    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong MISSES = new AtomicLong();
    private static final AtomicLong INVALID = new AtomicLong();
    private static final AtomicLong NEGATIVE_HITS = new AtomicLong();
    private static final AtomicLong NEGATIVE_ITEMS = new AtomicLong();

    /**
     * Returned by resolve() when the route exists but rejects this particular item (route
     * filter, destination full or locked for it). Only that item is negative-cached; the
     * handler stays usable for other items.
     */
    private static final Target ITEM_REJECTED = new Target(null, null, null, null, null, null,
            CoverMode.NONE, null, null, 0, 0);

    private PipeTargetCache() {
    }

    enum CoverMode {
        NONE, KEEP_EXACT, TRANSFER_EXACT
    }

    static final class Target {
        final Object route;
        final Object targetPipe;
        final EnumFacing targetFacing;
        final Object cover;
        /** The real inventory at the end of the route. */
        final IItemHandler destination;
        /** The handler registered for {@link #destination}. */
        final InventoryHandler inventory;
        final CoverMode coverMode;
        final Object filterContainer;
        final Object itemFilter;
        final int rate;
        final long expires;

        Target(Object route, Object targetPipe, EnumFacing targetFacing, Object cover,
               IItemHandler destination, InventoryHandler inventory, CoverMode coverMode,
               Object filterContainer, Object itemFilter, int rate, long expires) {
            this.route = route;
            this.targetPipe = targetPipe;
            this.targetFacing = targetFacing;
            this.cover = cover;
            this.destination = destination;
            this.inventory = inventory;
            this.coverMode = coverMode;
            this.filterContainer = filterContainer;
            this.itemFilter = itemFilter;
            this.rate = rate;
            this.expires = expires;
        }
    }

    static Target get(IItemHandler handler, ItemStack stack) {
        if (handler == null || stack.isEmpty()) {
            return null;
        }
        long now = TickClock.now();

        // Item-specific negative cache: the handler has a target, but this
        // item is rejected by the cover/filter, so it will always fall back to GT.
        if (isNegative(handler, stack, now)) {
            NEGATIVE_HITS.incrementAndGet();
            return null;
        }

        // Handler-level negative cache: this handler never resolves to a target.
        Long noTarget = NO_TARGET.get(handler);
        if (noTarget != null) {
            if (TickClock.isLive(now, noTarget, TTL)) {
                NEGATIVE_HITS.incrementAndGet();
                return null;
            }
            NO_TARGET.remove(handler);
        }

        Target cached = CACHE.get(handler);
        if (cached != null) {
            if (TickClock.isLive(now, cached.expires, TTL) && validate(cached, stack)) {
                HITS.incrementAndGet();
                return cached;
            }
            CACHE.remove(handler);
            INVALID.incrementAndGet();
        }

        MISSES.incrementAndGet();
        Target resolved = resolve(handler, stack, now + TTL);
        if (resolved == ITEM_REJECTED) {
            markNegative(handler, stack);
            return null;
        }
        if (resolved != null) {
            if (CACHE.size() > 512) {
                CACHE.clear();
            }
            CACHE.put(handler, resolved);
        } else {
            if (NO_TARGET.size() > 512) {
                NO_TARGET.clear();
            }
            NO_TARGET.put(handler, now + TTL);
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
        if (TickClock.isLive(now, expires, TTL)) {
            return true;
        }
        items.remove(key);
        if (items.isEmpty()) {
            NEGATIVE.remove(handler);
        }
        return false;
    }

    /** Mark (handler, item) as "a target exists but will not take this item right now". */
    static void markNegative(IItemHandler handler, ItemStack stack) {
        if (handler == null || stack.isEmpty()) {
            return;
        }
        long now = TickClock.now();
        Map<DrawerSlotCache.ItemKey, Long> items = NEGATIVE.get(handler);
        if (items == null) {
            items = new HashMap<>();
            NEGATIVE.put(handler, items);
        }
        if (items.size() > 256) {
            items.clear();
        }
        items.put(new DrawerSlotCache.ItemKey(stack), now + TTL);
        NEGATIVE_ITEMS.incrementAndGet();
    }

    private static boolean validate(Target target, ItemStack stack) {
        try {
            if (target.destination == null) {
                return false;
            }
            if (!(target.targetPipe instanceof TileEntity)) {
                return false;
            }
            TileEntity te = (TileEntity) target.targetPipe;
            if (te.isInvalid() || te.getWorld() == null) {
                return false;
            }
            // The destination can fill up or be locked after it was cached. Re-check on every use.
            if (!target.inventory.canAccept(target.destination, stack)) {
                return false;
            }
            // The route can have filters; the cached target is only valid for a
            // stack that the route still accepts.
            Object matches = Reflect.invoke(target.route, "matchesFilters", stack);
            return matches instanceof Boolean && (Boolean) matches;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Target resolve(IItemHandler handler, ItemStack stack, long expires) {
        try {
            Object net = Reflect.invoke(handler, "getNet");
            EnumFacing facing = (EnumFacing) Reflect.invoke(handler, "getFacing");
            Object pipe = Reflect.field(handler, "pipe");
            if (net == null || facing == null || pipe == null) {
                return null;
            }
            BlockPos pipePos = (BlockPos) Reflect.invoke(pipe, "getPipePos");
            World world = ((TileEntity) pipe).getWorld();
            if (world == null) {
                return null;
            }

            @SuppressWarnings("unchecked")
            List<Object> routes = (List<Object>) Reflect.invoke(net, "getNetData", pipePos, facing);
            if (routes == null || routes.size() != 1) {
                return null;
            }
            Object route = routes.get(0);
            Object matches = Reflect.invoke(route, "matchesFilters", stack);
            if (!(matches instanceof Boolean) || !((Boolean) matches)) {
                return ITEM_REJECTED;
            }

            Object targetPipe = Reflect.invoke(route, "getTargetPipe");
            EnumFacing targetFacing = (EnumFacing) Reflect.invoke(route, "getTargetFacing");
            if (targetPipe == null || targetFacing == null) {
                return null;
            }
            TileEntity destTe = (TileEntity) Reflect.invoke(targetPipe, "getNeighbor", targetFacing);
            if (destTe == null) {
                return null;
            }
            IItemHandler destination = destTe.getCapability(
                    CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, targetFacing.getOpposite());
            if (destination == null) {
                return null;
            }
            // Reuse the handler registered for the destination instead of knowing about drawers here.
            InventoryHandler inventory = InventoryHandlerRegistry.get(destTe, destination);
            if (!inventory.allowsPipeBypass()) {
                return null;
            }
            // The destination cannot take this stack (full, locked to another item...): no shortcut.
            if (!inventory.canAccept(destination, stack)) {
                return ITEM_REJECTED;
            }

            Object cover = GtItemPipeHandler.getCover(targetPipe, targetFacing);
            if (cover == null) {
                return new Target(route, targetPipe, targetFacing, null, destination, inventory,
                        CoverMode.NONE, null, null, 0, expires);
            }

            if (!GtItemPipeHandler.isRobotArm(cover)) {
                // Shutters/filters/other covers: do not bypass them.
                return null;
            }
            Object modeObj = Reflect.invoke(cover, "getTransferMode");
            String mode = modeObj == null ? "" : modeObj.toString();
            Object container = Reflect.invoke(cover, "getItemFilterContainer");
            Object wrapper = container == null ? null : Reflect.invoke(container, "getFilterWrapper");
            Object filter = wrapper == null ? null : Reflect.invoke(wrapper, "getItemFilter");
            Object rateObj = Reflect.invoke(cover, "getTransferRate");
            int rate = rateObj instanceof Integer ? (Integer) rateObj : 0;

            if ("KEEP_EXACT".equals(mode)) {
                if (filter == null || filter.getClass().getName().contains("SmartItemFilter")) {
                    return null;
                }
                return new Target(route, targetPipe, targetFacing, cover, destination, inventory,
                        CoverMode.KEEP_EXACT, container, filter, rate, expires);
            }
            if ("TRANSFER_EXACT".equals(mode)) {
                return new Target(route, targetPipe, targetFacing, cover, destination, inventory,
                        CoverMode.TRANSFER_EXACT, container, filter, rate, expires);
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static void clearCache() {
        CACHE.clear();
        NO_TARGET.clear();
        NEGATIVE.clear();
    }

    static String stats() {
        return "targetHits=" + HITS.get() + " targetMiss=" + MISSES.get() + " targetInvalid=" + INVALID.get()
                + " negativeHits=" + NEGATIVE_HITS.get() + " negativeItems=" + NEGATIVE_ITEMS.get();
    }
}
