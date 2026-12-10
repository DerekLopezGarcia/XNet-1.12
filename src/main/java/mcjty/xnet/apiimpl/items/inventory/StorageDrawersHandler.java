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
        DrawerSlotCache.Summary summary = DrawerSlotCache.summary(handler);
        if (summary == null) {
            return true;
        }
        DrawerSlotCache.SlotInfo info = DrawerSlotCache.resolve(handler, stack);
        if (info == null) {
            // No drawer holds (or is locked to) this item with room: only an unlocked empty
            // drawer can take it.
            return summary.acceptsNewItem();
        }
        return info.count < info.capacity;
    }

    @Override
    public boolean mayAcceptType(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        if (stack.isEmpty()) {
            return true;
        }
        DrawerSlotCache.Summary summary = DrawerSlotCache.summary(handler);
        return summary == null || summary.mayAcceptType(stack);
    }

    /** Hash of the item types held or locked to (see Summary#typeHash), refreshed once per second. */
    @Override
    public long typeSignature(@Nonnull IItemHandler handler) {
        DrawerSlotCache.Summary summary = DrawerSlotCache.summary(handler);
        return summary == null ? Fingerprints.UNKNOWN : summary.typeHash;
    }

    /**
     * Real drawer slots 1..N (slot 0 is virtual). Lets a GT pipe whose routes end in drawers
     * keep its rejections while no drawer changes.
     */
    @Override
    public long fingerprint(@Nonnull IItemHandler handler) {
        return Fingerprints.slots(handler);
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
            // No drawer holds this item with room. Skip Storage Drawers' slot 0 scan when no
            // unlocked empty drawer exists either (locked to other items, or all full).
            DrawerSlotCache.Summary summary = DrawerSlotCache.summary(handler);
            if (summary != null && !summary.acceptsNewItem()) {
                return stack;
            }
        }
        if (info != null && info.slot > 0 && info.slot < handler.getSlots()) {
            ItemStack remaining = handler.insertItem(info.slot, stack, simulate);
            if (!simulate) {
                DrawerSlotCache.invalidateNegative(handler);
            }
            if (remaining.getCount() < stack.getCount()) {
                return remaining;
            }
        }

        // No existing drawer accepted the item: let Storage Drawers allocate a
        // drawer via its virtual slot 0. This keeps the original semantics.
        ItemStack remaining = ItemHandlerHelper.insertItem(handler, stack, simulate);
        if (!simulate && remaining.getCount() != stack.getCount()) {
            DrawerSlotCache.markDirty(handler); // a drawer may have been allocated
        }
        return remaining;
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
