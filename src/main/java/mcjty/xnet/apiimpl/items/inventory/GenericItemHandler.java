package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * Fallback for any {@link IItemHandler}: plain Forge semantics, exactly what XNet did before
 * handlers existed. Other handlers can extend it and override only what differs.
 */
public class GenericItemHandler implements InventoryHandler {

    public static final String ID = "generic";
    public static final GenericItemHandler INSTANCE = new GenericItemHandler();

    @Nonnull
    @Override
    public String getId() {
        return ID;
    }

    @Override
    public int getPriority() {
        return Integer.MIN_VALUE;
    }

    @Override
    public boolean canHandle(@Nullable TileEntity te, @Nonnull IItemHandler handler) {
        return true;
    }

    @Nonnull
    @Override
    public List<ItemAmount> getContents(@Nonnull IItemHandler handler) {
        return collect(handler, 0);
    }

    /** Adds up slots {@code firstSlot..getSlots()-1} into one entry per distinct item. */
    @Nonnull
    protected static List<ItemAmount> collect(@Nonnull IItemHandler handler, int firstSlot) {
        List<ItemAmount> result = new ArrayList<>();
        int slots = handler.getSlots();
        outer:
        for (int slot = firstSlot; slot < slots; slot++) {
            ItemStack inSlot = handler.getStackInSlot(slot);
            if (inSlot.isEmpty()) {
                continue;
            }
            for (ItemAmount a : result) {
                if (ItemHandlerHelper.canItemStacksStack(a.getPrototype(), inSlot)) {
                    a.add(inSlot.getCount());
                    continue outer;
                }
            }
            result.add(new ItemAmount(inSlot, inSlot.getCount()));
        }
        return result;
    }

    @Override
    public long countItem(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        return count(handler, 0, stack);
    }

    /** Sum of slots {@code firstSlot..getSlots()-1} that stack with {@code stack}, without allocating. */
    protected static long count(@Nonnull IItemHandler handler, int firstSlot, @Nonnull ItemStack stack) {
        long total = 0;
        int slots = handler.getSlots();
        for (int slot = firstSlot; slot < slots; slot++) {
            ItemStack inSlot = handler.getStackInSlot(slot);
            if (!inSlot.isEmpty() && ItemHandlerHelper.canItemStacksStack(inSlot, stack)) {
                total += inSlot.getCount();
            }
        }
        return total;
    }

    @Override
    public boolean canAccept(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        // Unknown inventory: never skip on a guess, the simulated insert decides.
        return true;
    }

    @Override
    public long freeSpaceFor(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        long free = 0;
        int slots = handler.getSlots();
        for (int slot = 0; slot < slots; slot++) {
            ItemStack inSlot = handler.getStackInSlot(slot);
            int limit = Math.min(handler.getSlotLimit(slot), stack.getMaxStackSize());
            if (inSlot.isEmpty()) {
                free += limit;
            } else if (ItemHandlerHelper.canItemStacksStack(inSlot, stack)) {
                free += Math.max(0, limit - inSlot.getCount());
            }
        }
        // Slot limits are only a hint (isItemValid can still refuse), so this is an upper bound.
        return free;
    }

    @Nonnull
    @Override
    public ItemStack insert(@Nonnull IItemHandler handler, @Nonnull ItemStack stack, boolean simulate) {
        return ItemHandlerHelper.insertItem(handler, stack, simulate);
    }
}
