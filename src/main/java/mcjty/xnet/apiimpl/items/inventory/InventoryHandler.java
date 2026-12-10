package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.List;

/**
 * How XNet talks to one kind of item inventory.
 *
 * {@link GenericItemHandler} works for any {@link IItemHandler}. Inventories that behave
 * badly with the generic approach (Storage Drawers' virtual slot 0, GT item pipes that are
 * only a route to another inventory, ...) register their own handler in
 * {@link InventoryHandlerRegistry} and override the parts that differ.
 *
 * All methods run on the server thread.
 */
public interface InventoryHandler {

    /** Short stable id, used in diagnostics (/xnetcachestats). */
    @Nonnull
    String getId();

    /** Higher runs first. The generic handler has priority {@link Integer#MIN_VALUE}. */
    int getPriority();

    /**
     * True if this handler knows how to deal with the inventory. Called once when XNet
     * resolves a destination, not on every insert, but keep it cheap.
     *
     * @param te the tile entity the handler came from, may be null (for example the
     *           destination behind a pipe when it could not be resolved)
     */
    boolean canHandle(@Nullable TileEntity te, @Nonnull IItemHandler handler);

    /**
     * Contents of the inventory as one entry per distinct item (item + meta + NBT) with the
     * real amount, not capped at 64 or at the slot limit.
     */
    @Nonnull
    List<ItemAmount> getContents(@Nonnull IItemHandler handler);

    /** How many items matching {@code stack} (item + meta + NBT) the inventory holds. */
    default long countItem(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        long total = 0;
        for (ItemAmount a : getContents(handler)) {
            if (ItemHandlerHelper.canItemStacksStack(a.getPrototype(), stack)) {
                total += a.getAmount();
            }
        }
        return total;
    }

    /**
     * Cheap pre-check before a simulated insert. Must be conservative: return false only when
     * the inventory is known to reject the whole stack (full, locked to another item, ...).
     * When unsure, return true and let {@link #insert} decide.
     */
    boolean canAccept(@Nonnull IItemHandler handler, @Nonnull ItemStack stack);

    /**
     * Type-level pre-check, independent of amounts: false only when the inventory cannot take
     * this item (item + meta + NBT) at all, full or not, for as long as
     * {@link #typeSignature} is unchanged (a drawer locked or holding other items, a pipe
     * whose routes all end in such inventories or filter it out). When unsure, return true.
     */
    default boolean mayAcceptType(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        return true;
    }

    /**
     * Changes whenever the answer of {@link #mayAcceptType} can change for some item (lock or
     * item assignment, a drawer that empties or takes a new item, a filter), but not when only
     * amounts change. A constant for inventories whose answer never changes (always true).
     * {@link Fingerprints#UNKNOWN} when it cannot be tracked.
     */
    default long typeSignature(@Nonnull IItemHandler handler) {
        return 0;
    }

    /**
     * How many more of {@code stack} the inventory could take right now, or -1 if unknown.
     */
    long freeSpaceFor(@Nonnull IItemHandler handler, @Nonnull ItemStack stack);

    /**
     * Insert like {@link ItemHandlerHelper#insertItem}: returns what could not be inserted.
     */
    @Nonnull
    ItemStack insert(@Nonnull IItemHandler handler, @Nonnull ItemStack stack, boolean simulate);

    /**
     * Fingerprint of the inventory's contents, or {@link Fingerprints#UNKNOWN}. While it is
     * unchanged, a "rejected" answer for an item stays valid (up to a maximum age). Default:
     * slot-by-slot hash. Use {@link Fingerprints#of} to get the per-tick memoised value.
     */
    default long fingerprint(@Nonnull IItemHandler handler) {
        return Fingerprints.slots(handler);
    }

    /** Drop any cached state (channel rebuilt, settings changed). */
    default void clearCache() {
    }

    /** Diagnostics for /xnetcachestats, or an empty string. */
    @Nonnull
    default String stats() {
        return "";
    }
}
