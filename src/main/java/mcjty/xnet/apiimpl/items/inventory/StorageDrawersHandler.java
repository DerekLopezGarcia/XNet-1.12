package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Storage Drawers' DrawerItemHandler (drawers and drawer controllers).
 *
 * Slot 0 is a virtual slot that scans every drawer; slots 1..N access one drawer directly.
 * This handler uses {@link DrawerSlotCache} to go straight to the real slot holding the item
 * and only falls back to slot 0 when no drawer holds it yet (new item allocation).
 *
 * Registered only when Storage Drawers is loaded. Everything goes through reflection
 * (cached once per class/method), so there is no compile-time dependency.
 */
public final class StorageDrawersHandler extends GenericItemHandler {

    public static final String ID = "storagedrawers";
    public static final StorageDrawersHandler INSTANCE = new StorageDrawersHandler();

    /** Diagnostics: inserts that had no cached slot and went (or would go) through slot 0. */
    public static final AtomicLong EMPTY_DRAWER_FALLTHROUGH = new AtomicLong();

    private StorageDrawersHandler() {
    }

    @Nonnull
    @Override
    public String getId() {
        return ID;
    }

    @Override
    public int getPriority() {
        return 100;
    }

    @Override
    public boolean canHandle(@Nullable TileEntity te, @Nonnull IItemHandler handler) {
        return DrawerSlotCache.isDrawerHandler(handler);
    }

    /** Real drawer slots only: slot 0 is virtual and would count everything twice. */
    @Nonnull
    @Override
    public List<ItemAmount> getContents(@Nonnull IItemHandler handler) {
        return collect(handler, 1);
    }

    @Override
    public long countItem(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        return count(handler, 1, stack);
    }

    @Override
    public boolean canAccept(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        if (stack.isEmpty()) {
            return true;
        }
        DrawerSlotCache.SlotInfo info = DrawerSlotCache.resolve(handler, stack);
        if (info == null) {
            // No usable slot holds this item. Same checks insert() makes before falling
            // through to slot 0: locked to another item, or no real slot that could take it.
            // Only real drawer slots 1..N-1 are checked; upgrades are not handler slots.
            if (DrawerSlotCache.isLockedToDifferentItem(handler, stack)) {
                return false;
            }
            return DrawerSlotCache.hasFreeRealSlot(handler, stack);
        }
        if (info.lockedEmpty) {
            return false;
        }
        if (info.lockedItem != null && !info.lockedItem.isEmpty()
                && !ItemHandlerHelper.canItemStacksStack(info.lockedItem, stack)) {
            return false;
        }
        return info.count < info.capacity;
    }

    @Override
    public long freeSpaceFor(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        return DrawerSlotCache.freeSpaceFor(handler, stack);
    }

    @Nonnull
    @Override
    public ItemStack insert(@Nonnull IItemHandler handler, @Nonnull ItemStack stack, boolean simulate) {
        if (stack.isEmpty()) {
            return ItemHandlerHelper.insertItem(handler, stack, simulate);
        }

        DrawerSlotCache.SlotInfo info = DrawerSlotCache.resolve(handler, stack);
        if (info == null) {
            EMPTY_DRAWER_FALLTHROUGH.incrementAndGet();
            // Before falling through to the expensive virtual slot 0, check if the
            // drawer group is locked to a different item. If so, Storage Drawers'
            // slot 0 will also reject, so skip the scan entirely.
            if (DrawerSlotCache.isLockedToDifferentItem(handler, stack)) {
                return stack;
            }
            // Also skip if all real slots are occupied (no empty slots).
            int slots = handler.getSlots();
            boolean allFull = true;
            for (int s = 1; s < slots; s++) {
                if (handler.getStackInSlot(s).isEmpty()) {
                    allFull = false;
                    break;
                }
            }
            if (allFull && slots > 1) {
                return stack;
            }
        }
        if (info != null && info.slot > 0 && info.slot < handler.getSlots()) {
            ItemStack remaining = handler.insertItem(info.slot, stack, simulate);
            if (!simulate) {
                DrawerSlotCache.invalidateNegative(handler);
                info.count = info.count + (stack.getCount() - remaining.getCount());
                info.expires = System.nanoTime() + DrawerSlotCache.CACHE_TTL_NS;
            }
            if (remaining.getCount() < stack.getCount()) {
                return remaining;
            }
        }

        // No existing drawer accepted the item: let Storage Drawers allocate a
        // drawer via its virtual slot 0. This keeps the original semantics.
        return ItemHandlerHelper.insertItem(handler, stack, simulate);
    }

    @Override
    public boolean allowsPipeBypass() {
        return true;
    }

    @Override
    public void clearCache() {
        DrawerSlotCache.clearCache();
    }

    @Nonnull
    @Override
    public String stats() {
        return DrawerSlotCache.stats() + " emptyFallthrough=" + EMPTY_DRAWER_FALLTHROUGH.get();
    }
}
