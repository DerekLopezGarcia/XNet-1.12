package mcjty.xnet.apiimpl.items;

import net.minecraft.item.ItemStack;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

/**
 * Storage Drawers' DrawerItemHandler exposes slot 0 as a virtual slot that
 * scans every drawer; slots 1..N access a drawer directly. This helper uses the
 * shared DrawerSlotCache for existing item slots and only falls back to slot 0
 * when no existing drawer was found (new item allocation).
 */
public final class DrawerInsertHelper {

    private static final String DRAWER_HANDLER_CLASS = "com.jaquadro.minecraft.storagedrawers.capabilities.DrawerItemHandler";

    private DrawerInsertHelper() {
    }

    public static ItemStack insertItem(IItemHandler handler, ItemStack stack, boolean simulate) {
        if (handler == null || stack.isEmpty() || !isDrawerHandler(handler)) {
            return ItemHandlerHelper.insertItem(handler, stack, simulate);
        }

        DrawerSlotCache.SlotInfo info = DrawerSlotCache.resolve(handler, stack);
        if (info == null) {
            // Before falling through to the expensive virtual slot 0, check if the
            // drawer group is locked to a different item. If so, Storage Drawers'
            // slot 0 will also reject, so skip the scan entirely.
            // This treats the locked item as a filter.
            if (DrawerSlotCache.isLockedToDifferentItem(handler, stack)) {
                ItemChannelSettings.EMPTY_DRAWER_FALLTHROUGH.incrementAndGet();
                return stack;
            }

            // Also skip if all real slots are full (no empty slots).
            boolean allFull = true;
            int slots = handler.getSlots();
            for (int s = 1; s < slots; s++) {
                if (handler.getStackInSlot(s).isEmpty()) {
                    allFull = false;
                    break;
                }
            }
            if (allFull && slots > 1) {
                ItemChannelSettings.EMPTY_DRAWER_FALLTHROUGH.incrementAndGet();
                return stack;
            }
            ItemChannelSettings.EMPTY_DRAWER_FALLTHROUGH.incrementAndGet();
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

    public static void clearCache() {
        DrawerSlotCache.clearCache();
    }

    public static int findSlot(IItemHandler handler, ItemStack stack) {
        if (handler == null || stack.isEmpty() || !isDrawerHandler(handler)) {
            return -1;
        }
        int slots = handler.getSlots();
        for (int slot = 1; slot < slots; slot++) {
            ItemStack inSlot = handler.getStackInSlot(slot);
            if (!inSlot.isEmpty() && ItemHandlerHelper.canItemStacksStack(inSlot, stack)) {
                return slot;
            }
        }
        return -1;
    }

    public static ItemStack insertSlot(IItemHandler handler, int slot, ItemStack stack, boolean simulate) {
        return handler.insertItem(slot, stack, simulate);
    }

    public static boolean isDrawerHandler(IItemHandler handler) {
        Class<?> clazz = handler.getClass();
        while (clazz != null) {
            if (DRAWER_HANDLER_CLASS.equals(clazz.getName())) {
                return true;
            }
            clazz = clazz.getSuperclass();
        }
        return false;
    }
}

