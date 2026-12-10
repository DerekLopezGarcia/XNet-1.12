package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.ItemStack;
import net.minecraftforge.items.IItemHandler;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Cheap content fingerprints of destination inventories, used to keep a negative-cache entry
 * alive while the destination has not changed. Each handler is hashed at most once per server
 * tick (memo cleared when the tick changes), however many items ask about it.
 *
 * The fingerprint covers slot count and, per slot, item, meta and count. A destination that
 * consumes or receives anything changes it. What it cannot see (NBT-only changes, machine
 * configuration, covers) is bounded by the negative cache's maximum age.
 */
public final class Fingerprints {

    /** No usable fingerprint: the negative-cache entry falls back to its plain TTL. */
    public static final long UNKNOWN = Long.MIN_VALUE;

    private static final Map<IItemHandler, Long> MEMO = new IdentityHashMap<>();
    private static long memoTick = Long.MIN_VALUE;

    private Fingerprints() {
    }

    /** Fingerprint of {@code handler} as {@code inventory} computes it, memoised for this tick. */
    public static long of(InventoryHandler inventory, IItemHandler handler) {
        if (inventory == null || handler == null) {
            return UNKNOWN;
        }
        long now = TickClock.now();
        if (now != memoTick) {
            MEMO.clear();
            memoTick = now;
        }
        Long cached = MEMO.get(handler);
        if (cached != null) {
            return cached;
        }
        long fp;
        try {
            fp = inventory.fingerprint(handler);
        } catch (Throwable t) {
            fp = UNKNOWN;
        }
        MEMO.put(handler, fp);
        return fp;
    }

    private static final Map<IItemHandler, Long> TYPE_MEMO = new IdentityHashMap<>();
    private static long typeMemoTick = Long.MIN_VALUE;

    /**
     * {@code inventory.typeSignature(handler)}, memoised for this tick: many items and
     * consumers re-check type rejections against the same destination in one tick.
     */
    public static long ofType(InventoryHandler inventory, IItemHandler handler) {
        if (inventory == null || handler == null) {
            return UNKNOWN;
        }
        long now = TickClock.now();
        if (now != typeMemoTick) {
            TYPE_MEMO.clear();
            typeMemoTick = now;
        }
        Long cached = TYPE_MEMO.get(handler);
        if (cached != null) {
            return cached;
        }
        long sig;
        try {
            sig = inventory.typeSignature(handler);
        } catch (Throwable t) {
            sig = UNKNOWN;
        }
        TYPE_MEMO.put(handler, sig);
        return sig;
    }

    /** Slot-by-slot hash: item identity, meta and count. */
    static long slots(IItemHandler handler) {
        int n = handler.getSlots();
        long fp = n;
        for (int i = 0; i < n; i++) {
            ItemStack s = handler.getStackInSlot(i);
            if (s.isEmpty()) {
                fp = fp * 31;
            } else {
                fp = fp * 31 + System.identityHashCode(s.getItem());
                fp = fp * 31 + s.getMetadata();
                fp = fp * 31 + s.getCount();
            }
        }
        return fp == UNKNOWN ? fp + 1 : fp;
    }

    /** Combine fingerprints; UNKNOWN anywhere makes the result UNKNOWN. */
    static long combine(long acc, long fp) {
        if (acc == UNKNOWN || fp == UNKNOWN) {
            return UNKNOWN;
        }
        long r = acc * 1_000_003L + fp;
        return r == UNKNOWN ? r + 1 : r;
    }
}
