package mcjty.xnet.apiimpl.items;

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

    public static final long CACHE_TTL_NS = 1_000_000_000L; // 20 ticks
    public static final long FULL_TTL_NS = 1_000_000_000L;

    private static final String DRAWER_HANDLER = "com.jaquadro.minecraft.storagedrawers.capabilities.DrawerItemHandler";
    private static final String DRAWER_TE = "com.jaquadro.minecraft.storagedrawers.block.tile.TileEntityDrawers";
    private static final String DRAWER_CONTROLLER = "com.jaquadro.minecraft.storagedrawers.block.tile.TileEntityController";
    private static final String LOCK_ATTRIBUTE = "com.jaquadro.minecraft.storagedrawers.api.storage.attribute.LockAttribute";
    private static final int MAX_ENTRIES_PER_HANDLER = 512;

    private static final Map<IItemHandler, Map<ItemKey, SlotInfo>> CACHE = new WeakHashMap<>();
    // Negative cache: handler → item → expiry (when resolve returned null because group is full)
    private static final Map<IItemHandler, Map<ItemKey, Long>> NEG_CACHE = new WeakHashMap<>();
    private static final long NEG_CACHE_TTL_NS = 5_000_000_000L; // 100 ticks (~5s)
    private static final AtomicLong NEG_HITS = new AtomicLong();
    private static final AtomicLong NEG_MISSES = new AtomicLong();
    private static final Map<String, Method> METHODS = new ConcurrentHashMap<>();
    private static final Map<String, Field> FIELDS = new ConcurrentHashMap<>();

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
        public long fullUntil;

        SlotInfo(int slot, ItemStack lockedItem, boolean lockedEmpty, int capacity, int count, long expires) {
            this.slot = slot;
            this.lockedItem = lockedItem;
            this.lockedEmpty = lockedEmpty;
            this.capacity = capacity;
            this.count = count;
            this.expires = expires;
        }
    }

    public static boolean isDrawerHandler(IItemHandler handler) {
        Class<?> clazz = handler.getClass();
        while (clazz != null) {
            if (DRAWER_HANDLER.equals(clazz.getName())) {
                return true;
            }
            clazz = clazz.getSuperclass();
        }
        return false;
    }

    public static SlotInfo resolve(IItemHandler handler, ItemStack stack) {
        if (handler == null || stack.isEmpty() || !isDrawerHandler(handler)) {
            return null;
        }
        int slots = handler.getSlots();
        if (slots <= 1) {
            return null;
        }
        long now = System.nanoTime();
        ItemKey key = new ItemKey(stack);
        // Check negative cache first
        Map<ItemKey, Long> negMap = NEG_CACHE.get(handler);
        if (negMap != null) {
            Long negUntil = negMap.get(key);
            if (negUntil != null) {
                if (now < negUntil) {
                    NEG_HITS.incrementAndGet();
                    return null;
                }
                negMap.remove(key);
            }
        }
        NEG_MISSES.incrementAndGet();
        Map<ItemKey, SlotInfo> cache = cacheFor(handler);
        SlotInfo cached = cache.get(key);
        if (cached != null && now < cached.expires) {
            if (validate(handler, cached, stack)) {
                HITS.incrementAndGet();
                return cached;
            }
            cache.remove(key);
        }

        MISSES.incrementAndGet();
        Object handlerGroup = getHandlerGroup(handler);
        boolean controllerGroup = handlerGroup != null && isClass(handlerGroup.getClass(), DRAWER_CONTROLLER);
        Object singleDrawerGroup = (handlerGroup != null && !controllerGroup && isClass(handlerGroup.getClass(), DRAWER_TE))
                ? handlerGroup : null;
        if (singleDrawerGroup != null && isLocked(singleDrawerGroup, "LOCK_EMPTY")) {
            LOCK_SKIPS.incrementAndGet();
            return null;
        }

        int lockedPopulatedEmptySlot = -1;
        ItemStack lockedPopulatedProto = ItemStack.EMPTY;
        boolean foundEmptyDrawer = false;
        boolean hasUnlockedEmptyDrawer = false;

        for (int slot = 1; slot < slots; slot++) {
            ItemStack inSlot = handler.getStackInSlot(slot);
            if (!inSlot.isEmpty()) {
                if (!ItemHandlerHelper.canItemStacksStack(inSlot, stack)) {
                    continue;
                }
                Object group = controllerGroup ? getControllerGroupForSlot(handlerGroup, slot) : singleDrawerGroup;
                if (isLocked(group, "LOCK_EMPTY")) {
                    LOCK_SKIPS.incrementAndGet();
                    continue;
                }
                // Real drawer capacity (getAcceptingMaxCapacity), not handler.getSlotLimit():
                // getSlotLimit can be 0 on a full drawer. If the drawer cannot be read,
                // treat the slot as full (capacity == count) instead of open-ended.
                int capacity = getRealDrawerCapacity(handlerGroup, controllerGroup, singleDrawerGroup, slot, inSlot);
                if (capacity <= 0) {
                    capacity = inSlot.getCount();
                }
                SlotInfo info = new SlotInfo(slot, inSlot.copy(), false, capacity, inSlot.getCount(), now + CACHE_TTL_NS);
                if (cache.size() > MAX_ENTRIES_PER_HANDLER) {
                    cache.clear();
                }
                cache.put(key, info);
                if (info.count >= info.capacity) {
                    // Full drawer holding this item: no free space for it. Negative-cache the
                    // handler+item so GT simulations are skipped until the TTL or a real insert.
                    markNegativeForHandler(handler, key, now);
                    FULL_SKIPS.incrementAndGet();
                    return null;
                }
                return info;
            }

            // For empty slots, check if they're LOCK_EMPTY (can't accept any item)
            Object emptyGroup = controllerGroup ? getControllerGroupForSlot(handlerGroup, slot) : singleDrawerGroup;
            if (isLocked(emptyGroup, "LOCK_EMPTY")) {
                LOCK_SKIPS.incrementAndGet();
                continue;
            }

            if (lockedPopulatedEmptySlot == -1 && handlerGroup != null) {
                foundEmptyDrawer = true;
                Object grp = emptyGroup;
                if (isLocked(grp, "LOCK_EMPTY")) {
                    // LOCK_EMPTY drawer can't accept any item — don't mark as unlocked
                } else {
                    ItemStack proto = getLockedPopulatedEmptyPrototype(handlerGroup, controllerGroup, singleDrawerGroup, slot);
                    if (proto.isEmpty()) {
                        if (isLocked(grp, "LOCK_POPULATED")) {
                            // Locked but with no item assigned: not assignable to any item.
                            // Must NOT count as an "unlocked empty" drawer (which would block the negative cache).
                            LOCK_SKIPS.incrementAndGet();
                        } else {
                            // Unlocked empty drawer — can accept any item
                            hasUnlockedEmptyDrawer = true;
                        }
                    } else if (!ItemHandlerHelper.canItemStacksStack(proto, stack)) {
                        // Drawer locked to a different item: never accepts this stack.
                        LOCK_SKIPS.incrementAndGet();
                    } else if (ItemHandlerHelper.canItemStacksStack(proto, stack)) {
                        lockedPopulatedEmptySlot = slot;
                        lockedPopulatedProto = proto;
                    }
                }
            }
        }

        if (lockedPopulatedEmptySlot > 0) {
            int capacity = getRealDrawerCapacity(handlerGroup, controllerGroup, singleDrawerGroup,
                    lockedPopulatedEmptySlot, lockedPopulatedProto);
            if (capacity <= 0) {
                capacity = getDrawerCapacity(handler, handlerGroup, lockedPopulatedEmptySlot, lockedPopulatedProto);
            }
            if (capacity <= 0) {
                capacity = Integer.MAX_VALUE;
            }
            SlotInfo info = new SlotInfo(
                    lockedPopulatedEmptySlot,
                    lockedPopulatedProto.copy(),
                    false,
                    capacity,
                    0,
                    now + CACHE_TTL_NS);
            if (cache.size() > MAX_ENTRIES_PER_HANDLER) {
                cache.clear();
            }
            cache.put(key, info);
            return info;
        }
        // If no usable slot was found (group is truly full for this item), cache the negative result.
        // Only cache when there are no unlocked empty drawers (which could accept any item).
        if (!hasUnlockedEmptyDrawer && lockedPopulatedEmptySlot <= 0) {
            if (NEG_CACHE.size() > MAX_ENTRIES_PER_HANDLER) {
                NEG_CACHE.clear();
            }
            Map<ItemKey, Long> negMap2 = NEG_CACHE.get(handler);
            if (negMap2 == null) {
                negMap2 = new ConcurrentHashMap<>();
                NEG_CACHE.put(handler, negMap2);
            }
            if (negMap2.size() > MAX_ENTRIES_PER_HANDLER) {
                negMap2.clear();
            }
            negMap2.put(key, now + NEG_CACHE_TTL_NS);
        }
        return null;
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

        // Check single drawer group
        if (singleDrawerGroup != null) {
            if (isLocked(singleDrawerGroup, "LOCK_EMPTY")) {
                return true; // locked empty → any item is "different"
            }
            // Stored-item filter: a drawer that already holds an item only accepts that item,
            // whether or not it is locked. Otherwise the item-type filter is the stored item.
            try {
                Object d = invoke(handlerGroup, "getDrawer", 0);
                if (d != null) {
                    Object storedObj = invoke(d, "getStoredItemPrototype");
                    if (storedObj instanceof ItemStack && !((ItemStack) storedObj).isEmpty()
                            && !ItemHandlerHelper.canItemStacksStack((ItemStack) storedObj, stack)) {
                        return true; // holds another item → different
                    }
                }
            } catch (Throwable ignored) {
            }
            if (isLocked(singleDrawerGroup, "LOCK_POPULATED")) {
                // Get prototype and check if it matches
                try {
                    Object drawer = invoke(handlerGroup, "getDrawer", 0);
                    if (drawer != null) {
                        Object protoObj = invoke(drawer, "getStoredItemPrototype");
                        if (protoObj instanceof ItemStack) {
                            ItemStack proto = (ItemStack) protoObj;
                            // Locked with no item assigned: accepts nothing (same as LOCK_EMPTY).
                            if (proto.isEmpty()) {
                                return true;
                            }
                            if (!ItemHandlerHelper.canItemStacksStack(proto, stack)) {
                                return true; // locked to different item
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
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

    /** Negative-cache a handler+item from outside this class (robot arm KEEP_EXACT full). */
    static void markNegativeForStack(IItemHandler handler, ItemStack stack) {
        markNegativeForHandler(handler, new ItemKey(stack), System.nanoTime());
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
        negMap.put(key, now + NEG_CACHE_TTL_NS);
    }

    public static void invalidateNegative(IItemHandler handler) {
        if (handler != null) {
            NEG_CACHE.remove(handler);
        }
    }

    public static void clearCache() {
        CACHE.clear();
    }

    public static String stats() {
        return "slotHits=" + HITS.get() + " slotMiss=" + MISSES.get() + " lockSkips=" + LOCK_SKIPS.get() +
                " negHits=" + NEG_HITS.get() + " negMiss=" + NEG_MISSES.get();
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

    /**
     * Same rule as resolve(), for DrawerTargetCache: an empty slot whose group is
     * LOCK_POPULATED with no item registered (proto empty) accepts nothing.
     * Returns true only when every candidate drawer is in that state, so the
     * target can be negative-cached. Populated slots are left to resolve().
     */
    public static boolean allSlotsLockedWithoutItem(IItemHandler handler) {
        if (handler == null) {
            return false;
        }
        int slots = handler.getSlots();
        if (slots <= 1) {
            return false;
        }
        Object handlerGroup;
        try {
            // DrawerItemHandler has no public getGroup(); the group is the private field "group".
            java.lang.reflect.Field f = handler.getClass().getDeclaredField("group");
            f.setAccessible(true);
            handlerGroup = f.get(handler);
        } catch (Throwable ignored) {
            return false;
        }
        if (handlerGroup == null) {
            return false;
        }
        boolean controllerGroup = handlerGroup != null && isClass(handlerGroup.getClass(), DRAWER_CONTROLLER);
        Object singleDrawerGroup = (handlerGroup != null && !controllerGroup && isClass(handlerGroup.getClass(), DRAWER_TE))
                ? handlerGroup : null;
        for (int slot = 1; slot < slots; slot++) {
            ItemStack inSlot = handler.getStackInSlot(slot);
            if (!inSlot.isEmpty()) {
                return false;
            }
            Object grp = controllerGroup ? getControllerGroupForSlot(handlerGroup, slot) : singleDrawerGroup;
            if (grp == null || !isLocked(grp, "LOCK_POPULATED") || isLocked(grp, "LOCK_EMPTY")) {
                return false;
            }
            ItemStack proto = getLockedPopulatedEmptyPrototype(handlerGroup, controllerGroup, singleDrawerGroup, slot);
            if (!proto.isEmpty()) {
                return false;
            }
        }
        return true;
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
        Class<?> clazz = Class.forName(LOCK_ATTRIBUTE);
        Field field = clazz.getField(name);
        return field.get(null);
    }

    private static boolean isClass(Class<?> clazz, String name) {
        while (clazz != null) {
            if (name.equals(clazz.getName())) {
                return true;
            }
            clazz = clazz.getSuperclass();
        }
        return false;
    }

    private static Field field(Class<?> clazz, String name) throws Exception {
        String key = clazz.getName() + '#' + name;
        Field cached = FIELDS.get(key);
        if (cached != null) {
            return cached;
        }
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                FIELDS.put(key, f);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name + " on " + clazz.getName());
    }

    private static Method method(Class<?> clazz, String name, Class<?>... params) throws Exception {
        String key = clazz.getName() + '#' + name + '/' + params.length;
        Method cached = METHODS.get(key);
        if (cached != null) {
            return cached;
        }
        Method m = clazz.getDeclaredMethod(name, params);
        m.setAccessible(true);
        METHODS.put(key, m);
        return m;
    }

    private static Object invoke(Object target, String name, Object... args) throws Exception {
        if (target == null) {
            throw new NullPointerException(name);
        }
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == args.length) {
                    m.setAccessible(true);
                    return m.invoke(target, args);
                }
            }
        }
        throw new NoSuchMethodException(name + " on " + target.getClass().getName());
    }

    static final class ItemKey {
        final Item item;
        final int meta;
        final NBTTagCompound tag;

        ItemKey(ItemStack stack) {
            this.item = stack.getItem();
            this.meta = stack.getMetadata();
            NBTTagCompound source = stack.getTagCompound();
            this.tag = source == null ? null : source.copy();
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

