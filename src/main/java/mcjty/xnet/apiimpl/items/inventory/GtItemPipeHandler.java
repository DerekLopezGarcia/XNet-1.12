package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * GregTech item pipes (ItemNetHandler). A pipe holds nothing: it is a set of routes to
 * other inventories.
 *
 * Inserts run through {@link GtRouteTable}, which applies GT's own algorithm (route order,
 * throughput, route filters, covers, robot arms) with the per-route lookups cached, and
 * uses the {@link InventoryHandler} registered for each destination. Pipes whose source side
 * has a cover (conveyor round robin, filter) and any unexpected error go through GT's
 * ItemNetHandler unchanged.
 *
 * Registered only when GregTech is loaded. Only GT's public API is called (and the pipe
 * field of ItemNetHandler is read); nothing in GregTech is patched.
 */
public final class GtItemPipeHandler implements InventoryHandler {

    public static final String ID = "gregtech_pipe";
    public static final GtItemPipeHandler INSTANCE = new GtItemPipeHandler();

    private static final Reflect.ClassMatcher GT_NET_HANDLER =
            new Reflect.ClassMatcher("gregtech.common.pipelike.itempipe.net.ItemNetHandler");

    /** Disable the route table and always use GT's own insert: -Dxnet.gtRouteTable=false */
    public static final boolean ROUTE_TABLE_ENABLED = !"false".equalsIgnoreCase(System.getProperty("xnet.gtRouteTable"));
    /** Turned off for the rest of the session if the fast path keeps failing (e.g. a GT API change). */
    private static volatile boolean routeTable = ROUTE_TABLE_ENABLED;
    private static final int MAX_ERRORS = 100;

    static final AtomicLong FAST_CALLS = new AtomicLong();
    static final AtomicLong GT_CALLS = new AtomicLong();
    static final AtomicLong ERRORS = new AtomicLong();
    static final AtomicLong REJECTED_BY_PRECHECK = new AtomicLong();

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
        if (!routeTable || stack.isEmpty()) {
            return true;
        }
        GtRouteTable table = GtRouteTable.get(handler);
        // A cover on the source side only narrows what gets through (inserts then go to GT),
        // so "no route can take it" stays a safe answer for those pipes too.
        if (table == null) {
            return true;
        }
        try {
            boolean accept = table.mayAccept(stack);
            if (!accept) {
                REJECTED_BY_PRECHECK.incrementAndGet();
            }
            return accept;
        } catch (Throwable t) {
            onError(t);
            return true;
        }
    }

    /** The pipe's precomputed type filter (see {@link GtTypeFilter}); true when unsure. */
    @Override
    public boolean mayAcceptType(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        if (!routeTable || !GtTypeFilter.ENABLED || stack.isEmpty()) {
            return true;
        }
        GtRouteTable table = GtRouteTable.get(handler);
        if (table == null) {
            return true;
        }
        try {
            return GtTypeFilter.mayAccept(handler, table, stack);
        } catch (Throwable t) {
            onError(t);
            return true;
        }
    }

    /**
     * Changes whenever {@link #mayAcceptType} can answer differently: the table's static
     * signature (routes, destinations, cover states) plus each destination's content types.
     * Memoised per tick and pipe by the caller (see TypeSignatures). UNKNOWN when unsure.
     */
    @Override
    public long typeSignature(@Nonnull IItemHandler handler) {
        if (!routeTable || !GtTypeFilter.ENABLED) {
            return Fingerprints.UNKNOWN;
        }
        GtRouteTable table = GtRouteTable.get(handler);
        if (table == null) {
            return Fingerprints.UNKNOWN;
        }
        try {
            return table.typeSignature();
        } catch (Throwable t) {
            onError(t);
            return Fingerprints.UNKNOWN;
        }
    }

    @Override
    public long freeSpaceFor(@Nonnull IItemHandler handler, @Nonnull ItemStack stack) {
        return -1;
    }

    /** Whether the last {@link #insert} went through GT's own code (server thread only; diagnostics). */
    private static boolean lastNative;

    /**
     * Fingerprint of everything this pipe can deliver to: the route list plus each route
     * destination's contents. UNKNOWN when the fast path is not in use (covers on the source
     * side, table unavailable) or a destination has no fingerprint.
     */
    @Override
    public long fingerprint(@Nonnull IItemHandler handler) {
        if (!routeTable) {
            return Fingerprints.UNKNOWN;
        }
        GtRouteTable table = GtRouteTable.get(handler);
        return table == null ? Fingerprints.UNKNOWN : table.fingerprint();
    }

    /** True when the last route-table insert skipped a route because of the pipe's throughput limit. */
    public static boolean lastInsertThroughputLimited() {
        return GtRouteTable.lastThroughputLimited;
    }

    /** Negative-cache entries that got no fingerprint because the pipe hit its per-second limit. */
    public static final AtomicLong FP_THROUGHPUT = new AtomicLong();

    public static boolean lastInsertWasNative() {
        return lastNative;
    }

    @Nonnull
    @Override
    public ItemStack insert(@Nonnull IItemHandler handler, @Nonnull ItemStack stack, boolean simulate) {
        if (routeTable && !stack.isEmpty()) {
            GtRouteTable table = GtRouteTable.get(handler);
            if (table != null && table.isFastPathUsable()) {
                try {
                    ItemStack remaining = table.insert(handler, stack, simulate);
                    FAST_CALLS.incrementAndGet();
                    lastNative = false;
                    return remaining;
                } catch (GtRouteTable.InsertFailure failure) {
                    onError(failure.getCause());
                    if (!simulate && failure.remaining.getCount() != stack.getCount()) {
                        // Part of a real insert may already have happened: never insert it twice.
                        lastNative = false;
                        return failure.remaining;
                    }
                }
            }
        }
        GT_CALLS.incrementAndGet();
        lastNative = true;
        return ItemHandlerHelper.insertItem(handler, stack, simulate);
    }

    private static void onError(Throwable t) {
        long n = ERRORS.incrementAndGet();
        GtRouteTable.clearCache();
        GtTypeFilter.clearCache();
        if (n == 1 || n == MAX_ERRORS) {
            org.apache.logging.log4j.LogManager.getLogger("xnet").warn(
                    "XNet GT route table error #" + n + (n >= MAX_ERRORS ? ", falling back to GT for the rest of the session" : ""), t);
        }
        if (n >= MAX_ERRORS) {
            routeTable = false;
        }
    }

    @Override
    public void clearCache() {
        GtRouteTable.clearCache();
        GtTypeFilter.clearCache();
    }

    @Nonnull
    @Override
    public String stats() {
        return "routeTable=" + routeTable + " fast=" + FAST_CALLS.get() + " gt=" + GT_CALLS.get()
                + " precheckRejects=" + REJECTED_BY_PRECHECK.get() + " errors=" + ERRORS.get()
                + " " + GtRouteTable.fpReasonStats() + " fpThroughput=" + FP_THROUGHPUT.get()
                + " " + GtTypeFilter.stats();
    }
}
