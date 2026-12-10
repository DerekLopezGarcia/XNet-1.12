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

    /** GregTech's machine inventory: inserts go to its import handler, extracts to its export one. */
    private static final Reflect.ClassMatcher GT_PROXY =
            new Reflect.ClassMatcher("gregtech.api.capability.impl.ItemHandlerProxy");

    /**
     * True for an inventory that refuses every insert: a GregTech ItemHandlerProxy whose import
     * side has no slots (output buses and hatches, export-only machines). GT routes still list
     * them, so without this one output bus made a whole pipe "accepts anything".
     */
    /** -Dxnet.fullInventoryFilter=false turns the "no empty slot" rule off. */
    static final boolean FULL_INVENTORY_FILTER =
            !"false".equalsIgnoreCase(System.getProperty("xnet.fullInventoryFilter"));
    /** Larger inventories are not scanned (cost); they keep "may accept". */
    private static final int MAX_SCAN_SLOTS = 256;

    /**
     * The slots inserts can reach: for a GregTech ItemHandlerProxy only its import side
     * (export slots hold outputs, which say nothing about what goes in).
     */
    @Nonnull
    private static IItemHandler insertSide(@Nonnull IItemHandler handler) {
        if (GT_PROXY.matches(handler)) {
            try {
                Object insert = Reflect.field(handler, "insertHandler");
                if (insert instanceof IItemHandler) {
                    return (IItemHandler) insert;
                }
            } catch (Throwable ignored) {
            }
        }
        return handler;
    }

    /**
     * Forge semantics: with no empty slot, an inventory can only take an item into a slot
     * that already holds the same item (item, meta, NBT). True when every insertable slot
     * is occupied and none holds this item, i.e. the item is refused whatever the amounts.
     * Unknown sizes (no slots, more than MAX_SCAN_SLOTS) never refuse.
     */
    static boolean fullOfOtherTypes(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        if (!FULL_INVENTORY_FILTER) {
            return false;
        }
        IItemHandler scan = insertSide(handler);
        int n = scan.getSlots();
        if (n <= 0 || n > MAX_SCAN_SLOTS) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            ItemStack s = scan.getStackInSlot(i);
            if (s.isEmpty() || ItemHandlerHelper.canItemStacksStack(s, stack)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Changes when fullOfOtherTypes can answer differently: a slot empties or fills, or holds
     * another item. Amounts are not part of it.
     */
    static long contentTypes(@Nonnull IItemHandler handler) {
        if (!FULL_INVENTORY_FILTER) {
            return 0;
        }
        IItemHandler scan = insertSide(handler);
        int n = scan.getSlots();
        if (n <= 0 || n > MAX_SCAN_SLOTS) {
            return 0;
        }
        long h = n;
        for (int i = 0; i < n; i++) {
            ItemStack s = scan.getStackInSlot(i);
            if (s.isEmpty()) {
                return 1; // an empty slot: anything may go in
            }
            h = h * 31 + System.identityHashCode(s.getItem());
            h = h * 31 + s.getMetadata();
            h = h * 31 + (s.getTagCompound() == null ? 0 : s.getTagCompound().hashCode());
        }
        return h == Fingerprints.UNKNOWN ? h + 1 : h;
    }

    static boolean insertsNothing(@Nonnull IItemHandler handler) {
        if (!GT_PROXY.matches(handler)) {
            return false;
        }
        try {
            Object insert = Reflect.field(handler, "insertHandler");
            return insert instanceof IItemHandler && ((IItemHandler) insert).getSlots() == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** The handler a GT item filter cover puts in front of a machine side (plain or ore dictionary filter). */
    private static final Reflect.ClassMatcher GT_FILTERED =
            new Reflect.ClassMatcher("gregtech.common.covers.CoverItemFilter$ItemHandlerFiltered");

    /** The handler a GT conveyor or robot arm puts in front of a side. */
    private static final Reflect.ClassMatcher GT_CONVEYOR_WRAPPER =
            new Reflect.ClassMatcher("gregtech.common.covers.CoverConveyor$CoverableItemHandlerWrapper");

    /** The conveyor/robot arm behind a wrapped handler, or null. */
    @Nullable
    private static Object conveyorCover(@Nonnull IItemHandler handler) {
        if (!GT_CONVEYOR_WRAPPER.matches(handler)) {
            return null;
        }
        try {
            return Reflect.field(handler, "this$0");
        } catch (Throwable t) {
            return null;
        }
    }

    /** The CoverItemFilter behind a filtered machine handler, or null. */
    @Nullable
    private static Object filterCover(@Nonnull IItemHandler handler) {
        if (!GT_FILTERED.matches(handler)) {
            return null;
        }
        try {
            return Reflect.field(handler, "this$0");
        } catch (Throwable t) {
            return null;
        }
    }

    /** The inventory a filtered machine handler wraps (ItemHandlerDelegate.delegate). */
    @Nonnull
    private static IItemHandler unwrap(@Nonnull IItemHandler handler) {
        try {
            Object d = Reflect.field(handler, "delegate");
            return d instanceof IItemHandler ? (IItemHandler) d : handler;
        } catch (Throwable t) {
            return handler;
        }
    }

    /**
     * Type-level checks for plain inventories reached directly (an XNet connector on a machine)
     * or at the end of a GT route:
     * - a GT item filter cover on that side: GT's ItemHandlerFiltered refuses everything in
     *   FILTER_EXTRACT mode and whatever the filter (item list or ore dictionary expression,
     *   black/whitelist) does not match;
     * - a GT inventory with no insert slots (output bus): refuses everything;
     * - no empty insertable slot: only the items already in it (fullOfOtherTypes);
     * - behind a filter cover on a GT pipe face: the pipe's own type filter (its routes).
     * Anything else may accept.
     */
    @Override
    public boolean mayAcceptType(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        Object conveyor = conveyorCover(handler);
        if (conveyor != null) {
            // CoverableItemHandlerWrapper.insertItem: EXPORT with manual I/O disabled refuses
            // everything; manual I/O "filtered" lets only what the cover's filter matches.
            try {
                String manual = String.valueOf(Reflect.invoke(conveyor, "getManualImportExportMode"));
                if ("DISABLED".equals(manual)
                        && "EXPORT".equals(String.valueOf(Reflect.invoke(conveyor, "getConveyorMode")))) {
                    return false;
                }
                if ("FILTERED".equals(manual)) {
                    Object container = Reflect.invoke(conveyor, "getItemFilterContainer");
                    Object match = container == null ? null : Reflect.invoke(container, "testItemStack", stack);
                    if (match instanceof Boolean && !(Boolean) match) {
                        return false;
                    }
                }
            } catch (Throwable t) {
                return true;
            }
            handler = unwrap(handler);
            if (GtItemPipeHandler.isGtPipeHandler(handler)) {
                return GtItemPipeHandler.INSTANCE.mayAcceptType(handler, stack);
            }
        }
        Object cover = filterCover(handler);
        if (cover != null) {
            try {
                if ("FILTER_EXTRACT".equals(String.valueOf(Reflect.invoke(cover, "getFilterMode")))) {
                    return false;
                }
                Object match = Reflect.invoke(cover, "testItemStack", stack);
                if (match instanceof Boolean && !(Boolean) match) {
                    return false;
                }
            } catch (Throwable t) {
                return true;
            }
            handler = unwrap(handler);
            if (GtItemPipeHandler.isGtPipeHandler(handler)) {
                // Filter cover on a GT pipe face: the pipe's own type filter (its routes) next.
                return GtItemPipeHandler.INSTANCE.mayAcceptType(handler, stack);
            }
        }
        return !insertsNothing(handler) && !fullOfOtherTypes(handler, stack);
    }

    /** The filter cover's saved state (mode, list or expression) and the no-insert flag. */
    @Override
    public long typeSignature(@Nonnull IItemHandler handler) {
        long sig = 0;
        Object conveyor = conveyorCover(handler);
        if (conveyor != null) {
            sig = GtRouteTable.coverState(conveyor);
            if (sig == Fingerprints.UNKNOWN) {
                return sig;
            }
            handler = unwrap(handler);
        }
        Object cover = filterCover(handler);
        if (cover != null) {
            sig = Fingerprints.combine(sig, GtRouteTable.gateState(cover));
            if (sig == Fingerprints.UNKNOWN) {
                return sig;
            }
            handler = unwrap(handler);
            if (GtItemPipeHandler.isGtPipeHandler(handler)) {
                return sig; // the pipe's routes are tracked by its own GtTypeFilter
            }
        }
        sig = Fingerprints.combine(sig, insertsNothing(handler) ? 1 : 0);
        return Fingerprints.combine(sig, contentTypes(handler));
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
        // A GT pipe face behind a filter cover, conveyor or robot arm: the cover itself was
        // checked by mayAcceptType; whether a route has room is the pipe's own pre-check.
        if (conveyorCover(handler) != null || filterCover(handler) != null) {
            IItemHandler inner = handler;
            for (int depth = 0; depth < 2 && (conveyorCover(inner) != null || filterCover(inner) != null); depth++) {
                inner = unwrap(inner);
            }
            if (GtItemPipeHandler.isGtPipeHandler(inner)) {
                return GtItemPipeHandler.INSTANCE.canAccept(inner, stack);
            }
        }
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
