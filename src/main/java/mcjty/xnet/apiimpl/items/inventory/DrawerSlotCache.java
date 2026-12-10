package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Cache of the real drawer slot for a DrawerItemHandler.
 *
 * Only existing, populated direct slots are cached. Empty drawers are left to
 * Storage Drawers' slot 0 allocation (the caller falls back to GT), because a
 * wrong guess there could place an item in the wrong drawer. Locked-empty slots
 * are treated as no-op.
 *
 * Keys are immutable copies: the NBT tag is copied when the key is created.
 * The per-handler map is bounded and unsynchronized (server thread only).
 */
public final class DrawerSlotCache {

    // TTLs in server ticks (TickClock), 20 ticks = 1 s.
    public static final long CACHE_TTL = 20;

    private static final String DRAWER_HANDLER = "com.jaquadro.minecraft.storagedrawers.capabilities.DrawerItemHandler";
    private static final String DRAWER_TE = "com.jaquadro.minecraft.storagedrawers.block.tile.TileEntityDrawers";
    private static final String DRAWER_CONTROLLER = "com.jaquadro.minecraft.storagedrawers.block.tile.TileEntityController";
    private static final String LOCK_ATTRIBUTE = "com.jaquadro.minecraft.storagedrawers.api.storage.attribute.LockAttribute";
    private static final int MAX_ENTRIES_PER_HANDLER = 512;

    private static final Map<IItemHandler, Map<ItemKey, SlotInfo>> CACHE = new WeakHashMap<>();
    // Negative cache: handler → item → expiry (when resolve returned null because group is full)
    private static final Map<IItemHandler, Map<ItemKey, Long>> NEG_CACHE = new WeakHashMap<>();
    // 1 s: the negative cache is not invalidated when items leave the drawer by another route
    // (players, other pipes), so keep the "full" answer short.
    private static final long NEG_CACHE_TTL = 20; // ticks
    private static final AtomicLong NEG_HITS = new AtomicLong();
    private static final AtomicLong NEG_MISSES = new AtomicLong();

    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong MISSES = new AtomicLong();
    private static final AtomicLong LOCK_SKIPS = new AtomicLong();
    private static final AtomicLong FULL_SKIPS = new AtomicLong();

    private DrawerSlotCache() {
    }

    public static final class SlotInfo {
        public final int slot;
        public final ItemStack lockedItem;
        public final boolean lockedEmpty;
        public final int capacity;
        public int count;
        public long expires;

        SlotInfo(int slot, ItemStack lockedItem, boolean lockedEmpty, int capacity, int count, long expires) {
            this.slot = slot;
            this.lockedItem = lockedItem;
            this.lockedEmpty = lockedEmpty;
            this.capacity = capacity;
            this.count = count;
            this.expires = expires;
        }
    }

    private static final Reflect.ClassMatcher DRAWER_HANDLER_CLASS = new Reflect.ClassMatcher(DRAWER_HANDLER);
    private static final Reflect.ClassMatcher DRAWER_TE_CLASS = new Reflect.ClassMatcher(DRAWER_TE);
    private static final Reflect.ClassMatcher DRAWER_CONTROLLER_CLASS = new Reflect.ClassMatcher(DRAWER_CONTROLLER);
    private static volatile Object lockEmptyAttr;
    private static volatile Object lockPopulatedAttr;

    /** The single place that decides whether an IItemHandler is Storage Drawers' DrawerItemHandler. */
    public static boolean isDrawerHandler(IItemHandler handler) {
        return DRAWER_HANDLER_CLASS.matches(handler);
    }

    /**
     * What one drawer handler can take, read in a single pass over its real slots and reused
     * for every item until it expires (CACHE_TTL) or a real insert marks it dirty. A pipe that
     * tries ~255 item types against a drawer used to rescan the drawer, by reflection, once per
     * item; now it is one scan per drawer per second and a map lookup per item.
     *
     * Applies the agreed rule: locked empty or locked without item -> nothing; locked to X ->
     * only X while not full; unlocked empty -> anything; unlocked with X -> only X. "Full" is
     * the real count against getAcceptingMaxCapacity; upgrades are never handler slots.
     */
    static final class Summary {
        /** Item -> first slot that holds (or is locked to) it with room left. */
        final Map<ItemKey, SlotInfo> roomy;
        /** An empty, unlocked drawer slot exists: any item without a roomy slot goes via slot 0. */
        final boolean anyUnlockedEmpty;
        /** False when the drawer model could not be read: callers must not reject anything. */
        final boolean readable;
        final int slots;
        final long expires;
        boolean dirty;
        /**
         * Every item a drawer holds or is locked to, full or not. With no unlocked empty
         * drawer, nothing outside this set can ever go in until the set itself changes.
         */
        final java.util.Set<ItemKey> types;
        /** Order-independent hash of {@link #types} and the flags; amounts are not part of it. */
        final long typeHash;

        Summary(Map<ItemKey, SlotInfo> roomy, java.util.Set<ItemKey> types, boolean anyUnlockedEmpty,
                boolean readable, int slots, long expires) {
            this.roomy = roomy;
            this.types = types;
            this.anyUnlockedEmpty = anyUnlockedEmpty;
            this.readable = readable;
            this.slots = slots;
            this.expires = expires;
            long h = 0;
            for (ItemKey k : types) {
                long x = k.hashCode() * 0x9E3779B97F4A7C15L;
                h += x ^ (x >>> 29);
            }
            h = h * 31 + (anyUnlockedEmpty ? 1 : 0);
            h = h * 31 + (readable ? 1 : 0);
            this.typeHash = h == Fingerprints.UNKNOWN ? h + 1 : h;
        }

        /** Type-level answer: false only if no drawer could ever take this item. */
        boolean mayAcceptType(ItemStack stack) {
            return !readable || anyUnlockedEmpty || types.contains(ItemKey.lookup(stack));
        }

        /** Can this drawer take an item that has no roomy slot? (new drawer via slot 0) */
        boolean acceptsNewItem() {
            return !readable || anyUnlockedEmpty;
        }
    }

    private static final Map<IItemHandler, Summary> SUMMARIES = new WeakHashMap<>();
    private static final int MAX_SUMMARIES = 8192;
    private static final AtomicLong SUMMARY_BUILDS = new AtomicLong();

    /** The handler's summary, rebuilt when expired, dirty or the slot count changed. Null if not a drawer. */
    @javax.annotation.Nullable
    static Summary summary(IItemHandler handler) {
        if (handler == null || !isDrawerHandler(handler)) {
            return null;
        }
        int slots = handler.getSlots();
        long now = TickClock.now();
        Summary s = SUMMARIES.get(handler);
        if (s != null && !s.dirty && s.slots == slots && TickClock.isLive(now, s.expires, CACHE_TTL)) {
            HITS.incrementAndGet();
            return s;
        }
        MISSES.incrementAndGet();
        SUMMARY_BUILDS.incrementAndGet();
        s = build(handler, slots, now + CACHE_TTL);
        if (SUMMARIES.size() > MAX_SUMMARIES) {
            SUMMARIES.clear();
        }
        SUMMARIES.put(handler, s);
        return s;
    }

    private static Summary build(IItemHandler handler, int slots, long expires) {
        Map<ItemKey, SlotInfo> roomy = new java.util.HashMap<>();
        java.util.Set<ItemKey> types = new java.util.HashSet<>();
        if (slots <= 1) {
            return new Summary(roomy, types, false, true, slots, expires);
        }
        Object handlerGroup = getHandlerGroup(handler);
        if (handlerGroup == null) {
            // Cannot read the drawer model: do not claim it rejects anything.
            return new Summary(roomy, types, true, false, slots, expires);
        }
        boolean controllerGroup = isClass(handlerGroup.getClass(), DRAWER_CONTROLLER);
        Object singleDrawerGroup = (!controllerGroup && isClass(handlerGroup.getClass(), DRAWER_TE))
                ? handlerGroup : null;
        if (singleDrawerGroup != null && isLocked(singleDrawerGroup, "LOCK_EMPTY")) {
            LOCK_SKIPS.incrementAndGet();
            return new Summary(roomy, types, false, true, slots, expires);
        }
        boolean anyUnlockedEmpty = false;
        for (int slot = 1; slot < slots; slot++) {
            Object group = controllerGroup ? getControllerGroupForSlot(handlerGroup, slot) : singleDrawerGroup;
            if (isLocked(group, "LOCK_EMPTY")) {
                LOCK_SKIPS.incrementAndGet();
                continue; // accepts nothing
            }
            ItemStack inSlot = handler.getStackInSlot(slot);
            if (!inSlot.isEmpty()) {
                ItemKey key = new ItemKey(inSlot);
                types.add(key);
                // Real capacity (getAcceptingMaxCapacity), never handler.getSlotLimit().
                // Unreadable capacity: treat the slot as full, as before.
                int capacity = getRealDrawerCapacity(handlerGroup, controllerGroup, singleDrawerGroup, slot, inSlot);
                if (capacity <= 0) {
                    capacity = inSlot.getCount();
                }
                if (inSlot.getCount() >= capacity) {
                    FULL_SKIPS.incrementAndGet();
                    continue;
                }
                if (!roomy.containsKey(key)) {
                    roomy.put(key, new SlotInfo(slot, inSlot.copy(), false, capacity, inSlot.getCount(), expires));
                }
                continue;
            }
            ItemStack proto = getLockedPopulatedEmptyPrototype(handlerGroup, controllerGroup, singleDrawerGroup, slot);
            if (proto.isEmpty()) {
                if (isLocked(group, "LOCK_POPULATED")) {
                    LOCK_SKIPS.incrementAndGet(); // locked with no item assigned: accepts nothing
                } else {
                    anyUnlockedEmpty = true; // unlocked empty drawer: accepts anything
                }
                continue;
            }
            // Empty drawer locked to proto: only proto, up to its capacity.
            ItemKey key = new ItemKey(proto);
            types.add(key);
            if (!roomy.containsKey(key)) {
                int capacity = getRealDrawerCapacity(handlerGroup, controllerGroup, singleDrawerGroup, slot, proto);
                if (capacity <= 0) {
                    capacity = getDrawerCapacity(handler, handlerGroup, slot, proto);
                }
                if (capacity <= 0) {
                    capacity = Integer.MAX_VALUE;
                }
                roomy.put(key, new SlotInfo(slot, proto.copy(), false, capacity, 0, expires));
            }
        }
        return new Summary(roomy, types, anyUnlockedEmpty, true, slots, expires);
    }

    /**
     * The slot that holds (or is locked to) this item with room left, from the handler's
     * summary; null when there is none (the item can only go to an unlocked empty drawer).
     */
    public static SlotInfo resolve(IItemHandler handler, ItemStack stack) {
        if (stack.isEmpty()) {
            return null;
        }
        Summary s = summary(handler);
        if (s == null || s.roomy.isEmpty()) {
            return null;
        }
        return s.roomy.get(ItemKey.lookup(stack));
    }

    /** A real insert changed the drawer: rebuild its summary on the next call. */
    static void markDirty(IItemHandler handler) {
        Summary s = SUMMARIES.get(handler);
        if (s != null) {
            s.dirty = true;
        }
    }

    public static boolean isLockedToDifferentItem(IItemHandler handler, ItemStack stack) {
        if (handler == null || stack.isEmpty() || !isDrawerHandler(handler)) {
            return false;
        }
        int slots = handler.getSlots();
        if (slots <= 1) {
            return false;
        }
        Object handlerGroup = getHandlerGroup(handler);
        if (handlerGroup == null) {
            return false;
        }
        boolean controllerGroup = isClass(handlerGroup.getClass(), DRAWER_CONTROLLER);
        Object singleDrawerGroup = (handlerGroup != null && !controllerGroup && isClass(handlerGroup.getClass(), DRAWER_TE))
                ? handlerGroup : null;

        // Check single drawer group: "different" only if NO drawer of the block can take the
        // stack. Every drawer is checked, not just drawer 0: in a 2x2 with cobble in drawer 0 an
        // empty drawer 1 still accepts anything (unlocked), and in a compacting drawer the
        // ingot tier accepts ingots even though drawer 0 holds blocks.
        if (singleDrawerGroup != null) {
            if (isLocked(singleDrawerGroup, "LOCK_EMPTY")) {
                return true; // locked empty → any item is "different"
            }
            boolean lockedPopulated = isLocked(singleDrawerGroup, "LOCK_POPULATED");
            boolean anyDrawer = false;
            boolean anyAccepts = false;
            for (int slot = 1; slot < slots && !anyAccepts; slot++) {
                int rawSlot = getRawDrawerSlot(handlerGroup, slot);
                if (rawSlot < 0) {
                    continue;
                }
                try {
                    Object drawer = invoke(handlerGroup, "getDrawer", rawSlot);
                    if (drawer == null) {
                        continue;
                    }
                    anyDrawer = true;
                    Object protoObj = invoke(drawer, "getStoredItemPrototype");
                    ItemStack proto = protoObj instanceof ItemStack ? (ItemStack) protoObj : ItemStack.EMPTY;
                    if (proto.isEmpty()) {
                        // Empty drawer: accepts anything unless the block is LOCK_POPULATED
                        // (locked with no item assigned accepts nothing).
                        if (!lockedPopulated) {
                            anyAccepts = true;
                        }
                    } else if (ItemHandlerHelper.canItemStacksStack(proto, stack)) {
                        anyAccepts = true; // holds (or is locked to) this item
                    }
                } catch (Throwable ignored) {
                    // Cannot read this drawer: do not claim the block rejects the stack.
                    anyAccepts = true;
                }
            }
            if (anyDrawer && !anyAccepts) {
                return true;
            }
        }

        // Check controller group: if ALL drawer groups are locked to different items
        if (controllerGroup) {
            boolean allLockedDifferent = true;
            boolean hasAnyGroup = false;
            for (int slot = 1; slot < slots; slot++) {
                Object group = getControllerGroupForSlot(handlerGroup, slot);
                if (group == null) {
                    continue;
                }
                hasAnyGroup = true;
                if (isLocked(group, "LOCK_EMPTY")) {
                    continue; // locked empty → different
                }
                if (isLocked(group, "LOCK_POPULATED")) {
                    try {
                        int rawSlot = getRawDrawerSlot(handlerGroup, slot);
                        if (rawSlot >= 0) {
                            Object drawer = invoke(handlerGroup, "getDrawer", rawSlot);
                            if (drawer != null) {
                                Object protoObj = invoke(drawer, "getStoredItemPrototype");
                                if (protoObj instanceof ItemStack) {
                                    ItemStack proto = (ItemStack) protoObj;
                                    // LOCK_POPULATED with no item assigned accepts nothing: counts as "different".
                                    if (!proto.isEmpty() && ItemHandlerHelper.canItemStacksStack(proto, stack)) {
                                        allLockedDifferent = false; // at least one group accepts
                                        break;
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    continue; // locked populated, didn't match → different
                }
                // Not locked → can accept
                allLockedDifferent = false;
                break;
            }
            if (hasAnyGroup && allLockedDifferent) {
                return true;
            }
        }

        return false;
    }

    /**
     * True when at least one real drawer slot (1..N-1; upgrades are never in the handler)
     * could accept the stack: an empty unlocked slot, or a populated slot holding the same
     * item with room left. A full single-type drawer holding another item returns false.
     */
    static boolean hasFreeRealSlot(IItemHandler handler, ItemStack stack) {
        int slots = handler.getSlots();
        Object handlerGroup = getHandlerGroup(handler);
        if (handlerGroup == null) {
            // Cannot read the drawer model: do not claim it is full.
            return true;
        }
        boolean controllerGroup = isClass(handlerGroup.getClass(), DRAWER_CONTROLLER);
        Object singleDrawerGroup = (!controllerGroup && isClass(handlerGroup.getClass(), DRAWER_TE))
                ? handlerGroup : null;
        for (int slot = 1; slot < slots; slot++) {
            Object group = controllerGroup ? getControllerGroupForSlot(handlerGroup, slot) : singleDrawerGroup;
            if (isLocked(group, "LOCK_EMPTY")) {
                continue; // accepts nothing
            }
            ItemStack inSlot = handler.getStackInSlot(slot);
            if (inSlot.isEmpty()) {
                ItemStack proto = getLockedPopulatedEmptyPrototype(handlerGroup, controllerGroup, singleDrawerGroup, slot);
                if (proto.isEmpty()) {
                    // Locked with no item assigned accepts nothing; only an unlocked empty drawer is free.
                    if (isLocked(group, "LOCK_POPULATED")) {
                        continue;
                    }
                    return true; // unlocked empty drawer
                }
                if (ItemHandlerHelper.canItemStacksStack(proto, stack)) {
                    return true; // locked to this item
                }
                continue; // locked to another item
            }
            if (ItemHandlerHelper.canItemStacksStack(inSlot, stack)) {
                int capacity = getRealDrawerCapacity(handlerGroup, controllerGroup, singleDrawerGroup, slot, inSlot);
                if (capacity <= 0 || inSlot.getCount() < capacity) {
                    return true; // same item with room
                }
            }
        }
        return false;
    }

    /**
     * How many more of {@code stack} the drawer group could take: room left in real slots
     * holding the item, plus the capacity of empty slots that would accept it (unlocked, or
     * locked to this item). Upgrades are never handler slots. -1 when the drawer model
     * cannot be read.
     */
    static long freeSpaceFor(IItemHandler handler, ItemStack stack) {
        Object handlerGroup = getHandlerGroup(handler);
        if (handlerGroup == null) {
            return -1;
        }
        boolean controllerGroup = isClass(handlerGroup.getClass(), DRAWER_CONTROLLER);
        Object singleDrawerGroup = (!controllerGroup && isClass(handlerGroup.getClass(), DRAWER_TE))
                ? handlerGroup : null;
        long free = 0;
        int slots = handler.getSlots();
        for (int slot = 1; slot < slots; slot++) {
            Object group = controllerGroup ? getControllerGroupForSlot(handlerGroup, slot) : singleDrawerGroup;
            if (isLocked(group, "LOCK_EMPTY")) {
                continue;
            }
            ItemStack inSlot = handler.getStackInSlot(slot);
            if (inSlot.isEmpty()) {
                ItemStack proto = getLockedPopulatedEmptyPrototype(handlerGroup, controllerGroup, singleDrawerGroup, slot);
                if (proto.isEmpty()) {
                    if (isLocked(group, "LOCK_POPULATED")) {
                        continue;
                    }
                    int cap = getRealDrawerCapacity(handlerGroup, controllerGroup, singleDrawerGroup, slot, stack);
                    if (cap > 0) {
                        free += cap;
                    }
                } else if (ItemHandlerHelper.canItemStacksStack(proto, stack)) {
                    int cap = getRealDrawerCapacity(handlerGroup, controllerGroup, singleDrawerGroup, slot, proto);
                    if (cap > 0) {
                        free += cap;
                    }
                }
                continue;
            }
            if (ItemHandlerHelper.canItemStacksStack(inSlot, stack)) {
                int cap = getRealDrawerCapacity(handlerGroup, controllerGroup, singleDrawerGroup, slot, inSlot);
                if (cap > 0) {
                    free += Math.max(0, cap - inSlot.getCount());
                }
            }
        }
        return free;
    }

    /** Negative-cache a handler+item from outside this class (robot arm KEEP_EXACT full). */
    static void markNegativeForStack(IItemHandler handler, ItemStack stack) {
        markNegativeForHandler(handler, new ItemKey(stack), TickClock.now());
    }

    static void markNegativeForHandler(IItemHandler handler, ItemKey key, long now) {
        if (NEG_CACHE.size() > MAX_ENTRIES_PER_HANDLER) {
            NEG_CACHE.clear();
        }
        Map<ItemKey, Long> negMap = NEG_CACHE.get(handler);
        if (negMap == null) {
            negMap = new ConcurrentHashMap<>();
            NEG_CACHE.put(handler, negMap);
        }
        if (negMap.size() > MAX_ENTRIES_PER_HANDLER) {
            negMap.clear();
        }
        negMap.put(key, now + NEG_CACHE_TTL);
    }

    public static void invalidateNegative(IItemHandler handler) {
        if (handler != null) {
            NEG_CACHE.remove(handler);
            markDirty(handler);
        }
    }

    public static void clearCache() {
        CACHE.clear();
        SUMMARIES.clear();
        // The negative cache must go too: after a channel change an item stayed blocked for
        // up to NEG_CACHE_TTL even though the channel had been rebuilt.
        NEG_CACHE.clear();
    }

    public static String stats() {
        return "summaryHits=" + HITS.get() + " summaryBuilds=" + SUMMARY_BUILDS.get()
                + " lockSkips=" + LOCK_SKIPS.get() + " fullSkips=" + FULL_SKIPS.get();
    }

    private static boolean validate(IItemHandler handler, SlotInfo info, ItemStack stack) {
        if (info.slot <= 0 || info.slot >= handler.getSlots()) {
            return false;
        }
        if (info.lockedEmpty) {
            return false;
        }
        if (info.lockedItem != null && !info.lockedItem.isEmpty()
                && !ItemHandlerHelper.canItemStacksStack(info.lockedItem, stack)) {
            return false;
        }
        ItemStack inSlot = handler.getStackInSlot(info.slot);
        if (!inSlot.isEmpty()) {
            if (!ItemHandlerHelper.canItemStacksStack(inSlot, stack)) {
                return false;
            }
            info.count = inSlot.getCount();
            return true;
        }
        // Slot is currently empty: valid only if it is still LOCK_POPULATED to the same prototype.
        Object handlerGroup = getHandlerGroup(handler);
        if (handlerGroup == null) {
            return false;
        }
        boolean controllerGroup = isClass(handlerGroup.getClass(), DRAWER_CONTROLLER);
        Object singleDrawerGroup = (!controllerGroup && isClass(handlerGroup.getClass(), DRAWER_TE))
                ? handlerGroup : null;
        ItemStack proto = getLockedPopulatedEmptyPrototype(handlerGroup, controllerGroup, singleDrawerGroup, info.slot);
        if (proto.isEmpty() || !ItemHandlerHelper.canItemStacksStack(proto, stack)) {
            return false;
        }
        info.count = 0;
        return true;
    }

    private static Map<ItemKey, SlotInfo> cacheFor(IItemHandler handler) {
        Map<ItemKey, SlotInfo> map = CACHE.get(handler);
        if (map == null) {
            map = new ConcurrentHashMap<>();
            CACHE.put(handler, map);
        }
        return map;
    }

    private static Object getHandlerGroup(IItemHandler handler) {
        try {
            Field field = field(handler.getClass(), "group");
            return field.get(handler);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object getControllerGroupForSlot(Object controllerGroup, int slot) {
        try {
            int rawSlot = getRawDrawerSlot(controllerGroup, slot);
            if (rawSlot < 0) {
                return null;
            }
            Method method = method(controllerGroup.getClass(), "getGroupForDrawerSlot", int.class);
            return method.invoke(controllerGroup, rawSlot);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int getRawDrawerSlot(Object handlerGroup, int slot) {
        try {
            Object orderObj = invoke(handlerGroup, "getAccessibleDrawerSlots");
            if (orderObj instanceof int[]) {
                int[] order = (int[]) orderObj;
                int idx = slot - 1;
                if (idx >= 0 && idx < order.length) {
                    return order[idx];
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static ItemStack getLockedPopulatedEmptyPrototype(Object handlerGroup, boolean controllerGroup, Object singleDrawerGroup, int slot) {
        try {
            int rawSlot = getRawDrawerSlot(handlerGroup, slot);
            if (rawSlot < 0) {
                return ItemStack.EMPTY;
            }
            Object group = controllerGroup ? getControllerGroupForSlot(handlerGroup, slot) : singleDrawerGroup;
            if (group == null || isLocked(group, "LOCK_EMPTY") || !isLocked(group, "LOCK_POPULATED")) {
                return ItemStack.EMPTY;
            }
            Object drawer = invoke(handlerGroup, "getDrawer", rawSlot);
            if (drawer == null) {
                return ItemStack.EMPTY;
            }
            Object enabled = invoke(drawer, "isEnabled");
            if (!(enabled instanceof Boolean) || !((Boolean) enabled)) {
                return ItemStack.EMPTY;
            }
            Object protoObj = invoke(drawer, "getStoredItemPrototype");
            if (protoObj instanceof ItemStack) {
                ItemStack proto = (ItemStack) protoObj;
                if (!proto.isEmpty()) {
                    return proto;
                }
            }
        } catch (Throwable ignored) {
        }
        return ItemStack.EMPTY;
    }

    /**
     * Real capacity of a drawer slot for the item it stores: getAcceptingMaxCapacity
     * (StandardDrawerGroup$DrawerData). Returns -1 when it cannot be read, so the
     * caller treats the slot as full rather than open-ended.
     */
    static int getRealDrawerCapacity(Object handlerGroup, boolean controllerGroup, Object singleDrawerGroup,
                                     int slot, ItemStack proto) {
        try {
            int rawSlot = getRawDrawerSlot(handlerGroup, slot);
            if (rawSlot < 0) {
                return -1;
            }
            Object drawer = invoke(handlerGroup, "getDrawer", rawSlot);
            if (drawer == null) {
                return -1;
            }
            Object maxCap = invoke(drawer, "getAcceptingMaxCapacity", proto);
            if (maxCap instanceof Integer && (Integer) maxCap > 0) {
                return (Integer) maxCap;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static int getDrawerCapacity(IItemHandler handler, Object handlerGroup, int slot, ItemStack proto) {
        try {
            int rawSlot = getRawDrawerSlot(handlerGroup, slot);
            if (rawSlot >= 0) {
                Object drawer = invoke(handlerGroup, "getDrawer", rawSlot);
                if (drawer != null) {
                    Object remCap = invoke(drawer, "getRemainingCapacity");
                    if (remCap instanceof Integer && (Integer) remCap > 0) {
                        return (Integer) remCap;
                    }
                    Object maxCap = invoke(drawer, "getMaxCapacity", proto);
                    if (maxCap instanceof Integer && (Integer) maxCap > 0) {
                        return (Integer) maxCap;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return handler.getSlotLimit(slot);
    }

    private static boolean isLocked(Object group, String name) {
        if (group == null) {
            return false;
        }
        try {
            Object attributes = invoke(group, "getDrawerAttributes");
            Object lock = lockAttribute(name);
            Object result = invoke(attributes, "isItemLocked", lock);
            return result instanceof Boolean && (Boolean) result;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object lockAttribute(String name) throws Exception {
        // LockAttribute is an enum: resolve the two constants once.
        if ("LOCK_EMPTY".equals(name)) {
            Object v = lockEmptyAttr;
            if (v == null) {
                v = Class.forName(LOCK_ATTRIBUTE).getField(name).get(null);
                lockEmptyAttr = v;
            }
            return v;
        }
        if ("LOCK_POPULATED".equals(name)) {
            Object v = lockPopulatedAttr;
            if (v == null) {
                v = Class.forName(LOCK_ATTRIBUTE).getField(name).get(null);
                lockPopulatedAttr = v;
            }
            return v;
        }
        return Class.forName(LOCK_ATTRIBUTE).getField(name).get(null);
    }

    private static boolean isClass(Class<?> clazz, String name) {
        if (DRAWER_CONTROLLER.equals(name)) {
            return DRAWER_CONTROLLER_CLASS.matches(clazz);
        }
        if (DRAWER_TE.equals(name)) {
            return DRAWER_TE_CLASS.matches(clazz);
        }
        return new Reflect.ClassMatcher(name).matches(clazz);
    }

    private static Field field(Class<?> clazz, String name) throws Exception {
        return Reflect.field(clazz, name);
    }

    private static Method method(Class<?> clazz, String name, Class<?>... params) throws Exception {
        return Reflect.method(clazz, name, params.length);
    }

    private static Object invoke(Object target, String name, Object... args) throws Exception {
        return Reflect.invoke(target, name, args);
    }

    static final class ItemKey {
        final Item item;
        final int meta;
        final NBTTagCompound tag;

        ItemKey(ItemStack stack) {
            this(stack, true);
        }

        private ItemKey(ItemStack stack, boolean copyTag) {
            this.item = stack.getItem();
            this.meta = stack.getMetadata();
            NBTTagCompound source = stack.getTagCompound();
            this.tag = source == null ? null : (copyTag ? source.copy() : source);
        }

        /** Transient key for a map lookup only: shares the stack's tag, never store it. */
        static ItemKey lookup(ItemStack stack) {
            return new ItemKey(stack, false);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ItemKey)) return false;
            ItemKey other = (ItemKey) o;
            return meta == other.meta && item == other.item && java.util.Objects.equals(tag, other.tag);
        }

        @Override
        public int hashCode() {
            int result = item.hashCode();
            result = 31 * result + meta;
            result = 31 * result + (tag != null ? tag.hashCode() : 0);
            return result;
        }
    }
}

