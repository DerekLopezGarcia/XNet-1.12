package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraftforge.items.IItemHandler;

import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Precomputed "hard filter" of a GT item pipe used as an XNet destination: the union of the
 * item types its routes can ever deliver (see {@link GtRouteTable#mayAcceptType}).
 *
 * The answer for each item is computed once and reused while the pipe's
 * {@link GtRouteTable#typeSignature} is unchanged. That signature only moves when what the
 * routes accept can change (routes, covers and their filter state, a drawer locked/unlocked,
 * assigned, emptied or given a new item), not when amounts change, so a pipe whose drawers
 * fill and drain every tick keeps its answers. Route filters on intermediate pipes are read
 * live by GT and cannot be hashed cheaply: answers are also dropped after {@link #MAX_AGE}.
 *
 * Only ever says "no" for items no route could take: anything uncertain answers "may accept"
 * and goes through the normal pre-check and simulated insert. Server thread only.
 */
final class GtTypeFilter {

    /** -Dxnet.hardFilter=false turns the type filter off. */
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("xnet.hardFilter"));
    /** Ticks an answer is kept even with an unchanged signature (intermediate route filters). */
    static final long MAX_AGE = Long.getLong("xnet.hardFilterMaxAge", 100L);
    private static final int MAX_ITEMS = 4096;
    private static final int MAX_PIPES = 4096;

    private static final Map<IItemHandler, GtTypeFilter> FILTERS = new WeakHashMap<>();

    static final AtomicLong HITS = new AtomicLong();
    static final AtomicLong MISSES = new AtomicLong();
    static final AtomicLong REJECTS = new AtomicLong();
    static final AtomicLong RESETS = new AtomicLong();
    static final AtomicLong UNTRACKED = new AtomicLong();

    private long signature = Fingerprints.UNKNOWN;
    private long signatureTick = Long.MIN_VALUE;
    private long born;
    private final Map<DrawerSlotCache.ItemKey, Boolean> answers = new HashMap<>();

    private GtTypeFilter() {
    }

    /** False only if no route of this pipe can ever take {@code stack}. */
    static boolean mayAccept(IItemHandler handler, GtRouteTable table, ItemStack stack) throws Exception {
        GtTypeFilter f = FILTERS.get(handler);
        if (f == null) {
            if (FILTERS.size() >= MAX_PIPES) {
                FILTERS.clear();
            }
            f = new GtTypeFilter();
            FILTERS.put(handler, f);
        }
        long now = TickClock.now();
        if (f.signatureTick != now) {
            // Once per tick per pipe, however many items ask.
            f.signatureTick = now;
            long sig = table.typeSignature();
            if (sig == Fingerprints.UNKNOWN || sig != f.signature || now - f.born >= MAX_AGE) {
                if (!f.answers.isEmpty()) {
                    RESETS.incrementAndGet();
                }
                f.answers.clear();
                f.signature = sig;
                f.born = now;
            }
        }
        if (f.signature == Fingerprints.UNKNOWN) {
            UNTRACKED.incrementAndGet();
            return true;
        }
        Boolean answer = f.answers.get(DrawerSlotCache.ItemKey.lookup(stack));
        if (answer == null) {
            MISSES.incrementAndGet();
            answer = table.mayAcceptType(stack);
            if (f.answers.size() >= MAX_ITEMS) {
                f.answers.clear();
            }
            f.answers.put(new DrawerSlotCache.ItemKey(stack), answer);
        } else {
            HITS.incrementAndGet();
        }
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
