package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * GregTech item pipes (ItemNetHandler). A pipe holds nothing: it is a route to another
 * inventory. When the route is simple (one destination, no cover or a robot arm in
 * KEEP_EXACT/TRANSFER_EXACT) and the destination's registered {@link InventoryHandler}
 * allows it, XNet inserts straight into the destination through that handler instead of
 * running GT's pipe simulation. Everything else goes through GT as before.
 *
 * The pipe knows nothing about drawers: it asks {@link InventoryHandlerRegistry} for the
 * destination's handler and uses its canAccept / countItem / freeSpaceFor / insert.
 *
 * Registered only when GregTech is loaded. No GT Mixin and no GT compile-time dependency.
 */
public final class GtItemPipeHandler implements InventoryHandler {

    public static final String ID = "gregtech_pipe";
    public static final GtItemPipeHandler INSTANCE = new GtItemPipeHandler();

    private static final Reflect.ClassMatcher GT_NET_HANDLER =
            new Reflect.ClassMatcher("gregtech.common.pipelike.itempipe.net.ItemNetHandler");
    private static final Reflect.ClassMatcher GT_ROBOT_ARM =
            new Reflect.ClassMatcher("gregtech.common.covers.CoverRoboticArm");

    private static final AtomicLong CALLS = new AtomicLong();
    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong NO_ROUTE = new AtomicLong();
    private static final AtomicLong ERRORS = new AtomicLong();
    private static final AtomicLong NOT_SIMPLE = new AtomicLong();
    private static final AtomicLong FULL_SKIPS = new AtomicLong();

    private GtItemPipeHandler() {
    }

    public static boolean isGtPipeHandler(IItemHandler handler) {
        return GT_NET_HANDLER.matches(handler);
    }

    @Nonnull
    @Override
    public String getId() {
        return ID;
    }

    @Override
    public int getPriority() {
        return 50;
    }

    @Override
    public boolean canHandle(@Nullable TileEntity te, @Nonnull IItemHandler handler) {
        return isGtPipeHandler(handler);
    }

    /** A pipe stores nothing. */
    @Nonnull
    @Override
    public List<ItemAmount> getContents(@Nonnull IItemHandler handler) {
        return Collections.emptyList();
    }

    @Override
    public boolean canAccept(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        PipeTargetCache.Target target = PipeTargetCache.get(handler, stack);
        if (target == null) {
            return true; // unknown route: let GT decide
        }
        return target.inventory.canAccept(target.destination, stack);
    }

    @Override
    public long freeSpaceFor(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        PipeTargetCache.Target target = PipeTargetCache.get(handler, stack);
        return target == null ? -1 : target.inventory.freeSpaceFor(target.destination, stack);
    }

    @Nonnull
    @Override
    public ItemStack insert(@Nonnull IItemHandler handler, @Nonnull ItemStack stack, boolean simulate) {
        ItemStack fast = fastInsert(handler, stack, simulate);
        return fast != null ? fast : ItemHandlerHelper.insertItem(handler, stack, simulate);
    }

    /**
     * @return the remaining stack when the fast path was safe, or null when the caller must
     * fall back to GT's ItemNetHandler.
     */
    @Nullable
    private static ItemStack fastInsert(IItemHandler handler, ItemStack stack, boolean simulate) {
        if (stack.isEmpty()) {
            return null;
        }
        CALLS.incrementAndGet();
        try {
            PipeTargetCache.Target target = PipeTargetCache.get(handler, stack);
            if (target == null) {
                NO_ROUTE.incrementAndGet();
                return null;
            }
            InventoryHandler inventory = target.inventory;
            IItemHandler destination = target.destination;

            if (target.coverMode == PipeTargetCache.CoverMode.NONE) {
                HITS.incrementAndGet();
                ItemStack remaining = inventory.insert(destination, stack, simulate);
                // The destination rejected the whole stack: remember (handler, item) so the
                // simulation is not repeated every tick. Only for simulation; a real
                // insert never negative-caches.
                if (simulate && remaining.getCount() == stack.getCount()) {
                    PipeTargetCache.markNegative(handler, stack);
                }
                return remaining;
            }

            if (target.coverMode == PipeTargetCache.CoverMode.TRANSFER_EXACT) {
                int limit = target.rate;
                if (limit <= 0) {
                    NOT_SIMPLE.incrementAndGet();
                    return null;
                }
                if (target.itemFilter != null) {
                    Object matched = Reflect.invoke(target.itemFilter, "matchItemStack", stack);
                    if (matched == null) {
                        PipeTargetCache.markNegative(handler, stack);
                        NOT_SIMPLE.incrementAndGet();
                        return null;
                    }
                    Object max = Reflect.invoke(target.itemFilter, "getMaxStackSize");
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
                return inventory.insert(destination, toInsert, simulate);
            }

            if (target.coverMode == PipeTargetCache.CoverMode.KEEP_EXACT) {
                Object matched = Reflect.invoke(target.itemFilter, "matchItemStack", stack);
                if (matched == null) {
                    PipeTargetCache.markNegative(handler, stack);
                    NOT_SIMPLE.incrementAndGet();
                    return null;
                }
                Object limitObj = Reflect.invoke(target.filterContainer, "getSlotTransferLimit", matched);
                int keep = limitObj instanceof Integer ? (Integer) limitObj : -1;
                if (keep < 0) {
                    PipeTargetCache.markNegative(handler, stack);
                    NOT_SIMPLE.incrementAndGet();
                    return null;
                }

                long current = inventory.countItem(destination, stack);
                if (current <= 0) {
                    // Nothing of this item in the destination yet. GT is allowed to place
                    // it (for drawers: allocate a new drawer); do not guess here.
                    NOT_SIMPLE.incrementAndGet();
                    return null;
                }
                // Effective ceiling = the smaller of the robot arm's KEEP_EXACT value and what
                // the destination can really hold (current + free space), when it is known.
                long effective = keep;
                long free = inventory.freeSpaceFor(destination, stack);
                if (free >= 0) {
                    effective = Math.min(effective, current + free);
                }
                if (current >= effective) {
                    FULL_SKIPS.incrementAndGet();
                    return stack;
                }
                long needed = effective - current;
                if (target.rate > 0) {
                    needed = Math.min(needed, target.rate);
                }
                ItemStack toInsert = stack;
                if (toInsert.getCount() > needed) {
                    toInsert = toInsert.copy();
                    toInsert.setCount((int) needed);
                }
                HITS.incrementAndGet();
                return inventory.insert(destination, toInsert, simulate);
            }

            NOT_SIMPLE.incrementAndGet();
            return null;
        } catch (Throwable t) {
            ERRORS.incrementAndGet();
            return null;
        }
    }

    static boolean isRobotArm(Object cover) {
        return GT_ROBOT_ARM.matches(cover);
    }

    static Object getCover(Object pipe, EnumFacing facing) throws Exception {
        Object coverable = Reflect.invoke(pipe, "getCoverableImplementation");
        if (coverable == null) {
            return null;
        }
        return Reflect.invoke(coverable, "getCoverAtSide", facing);
    }

    @Override
    public void clearCache() {
        PipeTargetCache.clearCache();
    }

    @Nonnull
    @Override
    public String stats() {
        return "calls=" + CALLS.get() + " hits=" + HITS.get() + " noRoute=" + NO_ROUTE.get()
                + " errors=" + ERRORS.get() + " notSimple=" + NOT_SIMPLE.get()
                + " fullSkips=" + FULL_SKIPS.get() + " " + PipeTargetCache.stats();
    }
}
