package mcjty.xnet.apiimpl.items;

import net.minecraft.item.ItemStack;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

/**
 * Returns true when a drawer destination is known to be unable to accept the
 * stack (full or locked to another item). This is used only to feed the same
 * negative cache that already skips GT simulations; the actual insert always
 * goes through GT's normal ItemNetHandler path.
 */
public final class DrawerAcceptance {

    private DrawerAcceptance() {
    }

    public static boolean shouldSkip(IItemHandler handler, ItemStack stack) {
        if (handler == null || stack.isEmpty()) {
            return false;
        }
        IItemHandler drawer = null;
        if (DrawerSlotCache.isDrawerHandler(handler)) {
            drawer = handler;
        } else if (GtPipeDrawerHelper.isGtPipeHandler(handler)) {
            DrawerTargetCache.Target target = DrawerTargetCache.get(handler, stack);
            if (target != null) {
                drawer = target.drawer;
            }
        }
        if (drawer == null) {
            return false;
        }
        DrawerSlotCache.SlotInfo info = DrawerSlotCache.resolve(drawer, stack);
        if (info == null) {
            // No usable slot was found for this stack. If every real drawer slot is already
            // committed to another item type (or full for its own), the drawer cannot take
            // this stack, so skip. Only real drawer slots 1..N-1 are checked; upgrades are
            // not part of the handler slots.
            return !DrawerSlotCache.hasFreeRealSlot(drawer, stack);
        }
        if (info.lockedEmpty) {
            return true;
        }
        if (info.lockedItem != null && !info.lockedItem.isEmpty()
                && !ItemHandlerHelper.canItemStacksStack(info.lockedItem, stack)) {
            return true;
        }
        return info.count >= info.capacity;
    }
}
