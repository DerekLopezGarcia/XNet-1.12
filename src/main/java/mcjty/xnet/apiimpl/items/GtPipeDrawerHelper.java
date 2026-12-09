package mcjty.xnet.apiimpl.items;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * XNet-side support for GT item pipes that end in a Storage Drawers inventory.
 *
 * The target resolution and cover configuration are cached by DrawerTargetCache;
 * this class only applies the safe subset of the cached target. Unsupported
 * covers, multiple routes, route filters that do not match, or any reflection
 * mismatch return null, and XNet falls back to GT's normal insert path.
 *
 * No GT Mixin and no GT compile-time dependency.
 */
public final class GtPipeDrawerHelper {

    private static final String GT_NET_HANDLER = "gregtech.common.pipelike.itempipe.net.ItemNetHandler";
    private static final String GT_ROBOT_ARM = "gregtech.common.covers.CoverRoboticArm";
    private static final Map<String, Method> METHODS = new ConcurrentHashMap<>();
    private static final Map<String, Field> FIELDS = new ConcurrentHashMap<>();
    private static final AtomicLong CALLS = new AtomicLong();
    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong NO_ROUTE = new AtomicLong();
    private static final AtomicLong NO_DRAWER = new AtomicLong();
    private static final AtomicLong NOT_SIMPLE = new AtomicLong();
    private static final AtomicLong FULL_SKIPS = new AtomicLong();
    private static final AtomicLong LOCK_SKIPS = new AtomicLong();

    private GtPipeDrawerHelper() {
    }

    public static boolean isGtPipeHandler(IItemHandler handler) {
        Class<?> clazz = handler.getClass();
        while (clazz != null) {
            if (GT_NET_HANDLER.equals(clazz.getName())) {
                return true;
            }
            clazz = clazz.getSuperclass();
        }
        return false;
    }

    /**
     * @return the remaining stack when the drawer fast path was safe, or null
     * when the caller must fall back to GT's ItemNetHandler.
     */
    public static ItemStack insertItem(IItemHandler handler, ItemStack stack, boolean simulate) {
        if (handler == null || stack.isEmpty()) {
            return null;
        }
        CALLS.incrementAndGet();
        try {
            DrawerTargetCache.Target target = DrawerTargetCache.get(handler, stack);
            if (target == null) {
                NO_ROUTE.incrementAndGet();
                return null;
            }

            if (target.coverMode == DrawerTargetCache.CoverMode.NONE) {
                HITS.incrementAndGet();
                ItemStack remaining = DrawerInsertHelper.insertItem(target.drawer, stack, simulate);
                // The drawer rejected the whole stack: remember (handler, item) so the
                // simulation is not repeated every tick. Only for simulation; a real
                // insert never negative-caches.
                if (simulate && remaining != null && remaining.getCount() == stack.getCount()) {
                    DrawerTargetCache.markNegative(handler, stack);
                }
                return remaining;
            }

            if (target.coverMode == DrawerTargetCache.CoverMode.TRANSFER_EXACT) {
                int limit = target.rate;
                if (limit <= 0) {
                    NOT_SIMPLE.incrementAndGet();
                    return null;
                }
                if (target.itemFilter != null) {
                    Object matched = invoke(target.itemFilter, "matchItemStack", stack);
                    if (matched == null) {
                        DrawerTargetCache.markNegative(handler, stack);
                        NOT_SIMPLE.incrementAndGet();
                        return null;
                    }
                    Object max = invoke(target.itemFilter, "getMaxStackSize");
                    if (max instanceof Integer && (Integer) max > 0) {
                        limit = Math.min(limit, (Integer) max);
                    }
                }
                ItemStack toInsert = stack;
                if (toInsert.getCount() > limit) {
                    toInsert = toInsert.copy();
                    toInsert.setCount(limit);
                }
                HITS.incrementAndGet();
                return DrawerInsertHelper.insertItem(target.drawer, toInsert, simulate);
            }

            if (target.coverMode == DrawerTargetCache.CoverMode.KEEP_EXACT) {
                Object matched = invoke(target.itemFilter, "matchItemStack", stack);
                if (matched == null) {
                    DrawerTargetCache.markNegative(handler, stack);
                    NOT_SIMPLE.incrementAndGet();
                    return null;
                }
                Object limitObj = invoke(target.filterContainer, "getSlotTransferLimit", matched);
                int keep = limitObj instanceof Integer ? (Integer) limitObj : -1;
                if (keep < 0) {
                    DrawerTargetCache.markNegative(handler, stack);
                    NOT_SIMPLE.incrementAndGet();
                    return null;
                }

                DrawerSlotCache.SlotInfo info = DrawerSlotCache.resolve(target.drawer, stack);
                if (info == null) {
                    // No existing drawer holds the item. GT is allowed to allocate
                    // a new drawer; do not guess with slot 0 here.
                    NOT_SIMPLE.incrementAndGet();
                    return null;
                }
                if (info.lockedEmpty) {
                    LOCK_SKIPS.incrementAndGet();
                    return stack;
                }
                if (info.lockedItem != null && !info.lockedItem.isEmpty()
                        && !ItemHandlerHelper.canItemStacksStack(info.lockedItem, stack)) {
                    LOCK_SKIPS.incrementAndGet();
                    return stack;
                }
                int current = info.count;
                // Effective ceiling = the smaller of the robot arm's KEEP_EXACT value and the
                // drawer's real capacity for this item (info.capacity, Phase 1).
                int capacity = info.capacity;
                int effective = Math.min(keep, capacity);
                if (current >= effective) {
                    info.fullUntil = System.nanoTime() + DrawerSlotCache.FULL_TTL_NS;
                    DrawerSlotCache.markNegativeForStack(handler, stack);
                    FULL_SKIPS.incrementAndGet();
                    return stack;
                }
                int needed = effective - current;
                if (target.rate > 0) {
                    needed = Math.min(needed, target.rate);
                }
                ItemStack toInsert = stack;
                if (toInsert.getCount() > needed) {
                    toInsert = toInsert.copy();
                    toInsert.setCount(needed);
                }
                HITS.incrementAndGet();
                ItemStack remaining = DrawerInsertHelper.insertSlot(target.drawer, info.slot, toInsert, simulate);
                if (!simulate) {
                    info.count = current + (toInsert.getCount() - remaining.getCount());
                    info.expires = System.nanoTime() + DrawerSlotCache.CACHE_TTL_NS;
                }
                return remaining;
            }

            NOT_SIMPLE.incrementAndGet();
            return null;
        } catch (Throwable t) {
            NO_DRAWER.incrementAndGet();
            return null;
        }
    }

    static boolean isRobotArm(Object cover) {
        return isClass(cover.getClass(), GT_ROBOT_ARM);
    }

    static IItemHandler getTargetHandler(Object targetPipe, EnumFacing facing) throws Exception {
        TileEntity te = (TileEntity) invoke(targetPipe, "getNeighbor", facing);
        if (te == null) {
            return null;
        }
        return te.getCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, facing.getOpposite());
    }

    static Object getCover(Object pipe, EnumFacing facing) throws Exception {
        Object coverable = invoke(pipe, "getCoverableImplementation");
        if (coverable == null) {
            return null;
        }
        return invoke(coverable, "getCoverAtSide", facing);
    }

    private static boolean isClass(Class<?> clazz, String name) {
        while (clazz != null) {
            if (name.equals(clazz.getName())) {
                return true;
            }
            clazz = clazz.getSuperclass();
        }
        return false;
    }

    static Object invoke(Object target, String name, Object... args) throws Exception {
        String key = target.getClass().getName() + '#' + name + '/' + args.length;
        Method method = METHODS.get(key);
        if (method == null) {
            for (Class<?> clazz = target.getClass(); clazz != null && method == null; clazz = clazz.getSuperclass()) {
                for (Method candidate : clazz.getMethods()) {
                    if (!candidate.getName().equals(name) || candidate.getParameterCount() != args.length) {
                        continue;
                    }
                    method = candidate;
                    break;
                }
            }
            if (method == null) {
                throw new NoSuchMethodException(name + " on " + target.getClass().getName());
            }
            method.setAccessible(true);
            METHODS.put(key, method);
        }
        return method.invoke(target, args);
    }

    static Object field(Object target, String name) throws Exception {
        String key = target.getClass().getName() + '#' + name;
        Field cached = FIELDS.get(key);
        if (cached == null) {
            for (Class<?> clazz = target.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
                try {
                    cached = clazz.getDeclaredField(name);
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (cached == null) {
                throw new NoSuchFieldException(name + " on " + target.getClass().getName());
            }
            cached.setAccessible(true);
            FIELDS.put(key, cached);
        }
        return cached.get(target);
    }

    public static String stats() {
        return "calls=" + CALLS.get() + " hits=" + HITS.get() + " noRoute=" + NO_ROUTE.get()
                + " noDrawer=" + NO_DRAWER.get() + " notSimple=" + NOT_SIMPLE.get()
                + " fullSkips=" + FULL_SKIPS.get() + " lockSkips=" + LOCK_SKIPS.get()
                + " " + DrawerSlotCache.stats() + " " + DrawerTargetCache.stats();
    }
}
