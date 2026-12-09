package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;

/**
 * One item type in an inventory and how many of it there are. The prototype has count 1;
 * the amount is a long so drawers, mass storage and similar blocks are not capped at 64
 * (or at Integer.MAX_VALUE when several slots are added up).
 */
public final class ItemAmount {

    private final ItemStack prototype;
    private long amount;

    public ItemAmount(ItemStack stack, long amount) {
        ItemStack copy = stack.copy();
        copy.setCount(1);
        this.prototype = copy;
        this.amount = amount;
    }

    /** A copy-safe prototype (count 1). Do not modify it. */
    public ItemStack getPrototype() {
        return prototype;
    }

    public long getAmount() {
        return amount;
    }

    void add(long more) {
        amount += more;
    }

    @Override
    public String toString() {
        return amount + "x" + prototype.getItem().getRegistryName() + ":" + prototype.getMetadata();
    }
}
