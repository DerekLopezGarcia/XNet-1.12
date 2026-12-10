package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraftforge.items.IItemHandler;

import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Precomputed "hard filter" of a GT item pipe used as an XNet destination: the union of the
 * item types its routes can ever deliver (see {@link GtRouteTable#mayAcceptType}), in two
 * halves:
 *
 * - static, memoised per item: which routes the filters and covers let the item through
 *   (GT route filters, covers on the target pipe face and on the destination face). Kept
 *   while the table's {@link GtRouteTable#staticSignature} (route list, destinations, every
 *   cover's saved state, read once per table build) is unchanged and for at most
 *   {@link #MAX_AGE} ticks (GT evaluates filters on intermediate pipes live);
 * - dynamic, per call: whether one of those routes' destinations can take the item type
 *   with its current contents (drawer summary, full inventory, output bus). No filter runs
 *   here, so a machine whose inputs empty and refill no longer throws the memo away.
 *
 * Only ever says "no" for items no route could take: anything uncertain answers "may accept"
 * and goes through the normal pre-check and simulated insert. Server thread only.
 */
final class GtTypeFilter {

    /** -Dxnet.hardFilter=false turns the type filter off. */
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("xnet.hardFilter"));
    /** Ticks a static answer is kept even with an unchanged signature (intermediate route filters). */
    static final long MAX_AGE = Long.getLong("xnet.hardFilterMaxAge", 200L);
    private static final int MAX_ITEMS = 4096;
    private static final int MAX_PIPES = 4096;

    private static final Map<IItemHandler, GtTypeFilter> FILTERS = new WeakHashMap<>();

    static final AtomicLong HITS = new AtomicLong();
    static final AtomicLong MISSES = new AtomicLong();
    static final AtomicLong REJECTS = new AtomicLong();
    static final AtomicLong RESETS = new AtomicLong();
    static final AtomicLong UNTRACKED = new AtomicLong();

    private long signature = Fingerprints.UNKNOWN;
    private long born;
    private final Map<DrawerSlotCache.ItemKey, int[]> routesByItem = new HashMap<>();

    private GtTypeFilter() {
    }

    /** False only if no route of this pipe can ever take {@code stack}. */
    static boolean mayAccept(IItemHandler handler, GtRouteTable table, ItemStack stack) throws Exception {
        long sig = table.staticSignature;
        if (sig == Fingerprints.UNKNOWN) {
            UNTRACKED.incrementAndGet();
            return true;
        }
        GtTypeFilter f = FILTERS.get(handler);
        if (f == null) {
            if (FILTERS.size() >= MAX_PIPES) {
                FILTERS.clear();
            }
            f = new GtTypeFilter();
            FILTERS.put(handler, f);
        }
        long now = TickClock.now();
        if (sig != f.signature || now - f.born >= MAX_AGE) {
            if (!f.routesByItem.isEmpty()) {
                RESETS.incrementAndGet();
            }
            f.routesByItem.clear();
            f.signature = sig;
            f.born = now;
        }
        int[] routes = f.routesByItem.get(DrawerSlotCache.ItemKey.lookup(stack));
        if (routes == null) {
            MISSES.incrementAndGet();
            routes = table.staticRoutes(stack);
            if (f.routesByItem.size() >= MAX_ITEMS) {
                f.routesByItem.clear();
            }
            f.routesByItem.put(new DrawerSlotCache.ItemKey(stack), routes);
        } else {
            HITS.incrementAndGet();
        }
        boolean answer = routes.length > 0 && table.mayAcceptContents(routes, stack);
        if (!answer) {
            REJECTS.incrementAndGet();
        }
        return answer;
    }

    static void clearCache() {
        FILTERS.clear();
    }

    static String stats() {
        return "typeFilter[on=" + ENABLED + " hits=" + HITS.get() + " misses=" + MISSES.get()
                + " rejects=" + REJECTS.get() + " resets=" + RESETS.get() + " untracked=" + UNTRACKED.get() + "]";
    }
}
