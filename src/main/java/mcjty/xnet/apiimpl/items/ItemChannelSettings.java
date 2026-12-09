package mcjty.xnet.apiimpl.items;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import mcjty.lib.varia.WorldTools;
import mcjty.xnet.XNet;
import mcjty.xnet.api.channels.IChannelSettings;
import mcjty.xnet.api.channels.IConnectorSettings;
import mcjty.xnet.api.channels.IControllerContext;
import mcjty.xnet.api.gui.IEditorGui;
import mcjty.xnet.api.gui.IndicatorIcon;
import mcjty.xnet.api.helper.DefaultChannelSettings;
import mcjty.xnet.apiimpl.EnumStringTranslators;
import mcjty.xnet.api.keys.ConsumerId;
import mcjty.xnet.api.keys.SidedConsumer;
import mcjty.xnet.compat.RFToolsSupport;
import mcjty.xnet.apiimpl.items.inventory.GtItemPipeHandler;
import mcjty.xnet.apiimpl.items.inventory.InventoryHandler;
import mcjty.xnet.apiimpl.items.inventory.InventoryHandlerRegistry;
import mcjty.xnet.apiimpl.items.inventory.StorageDrawersHandler;
import mcjty.xnet.apiimpl.items.inventory.TickClock;
import mcjty.xnet.config.ConfigSetup;
import mcjty.xnet.setup.ModSetup;
import net.minecraft.inventory.IInventory;
import net.minecraft.inventory.ISidedInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.wrapper.InvWrapper;
import net.minecraftforge.items.ItemHandlerHelper;
import net.minecraftforge.items.wrapper.SidedInvWrapper;
import org.apache.commons.lang3.tuple.Pair;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

public class ItemChannelSettings extends DefaultChannelSettings implements IChannelSettings {

    public static final ResourceLocation iconGuiElements = new ResourceLocation(XNet.MODID, "textures/gui/guielements.png");

    public static final String TAG_MODE = "mode";

    // Cache data
    private Map<SidedConsumer, ItemConnectorSettings> itemExtractors = null;
    private List<Pair<SidedConsumer, ItemConnectorSettings>> itemConsumers = null;

    // Negative cache: per consumer + item, remember until when a full simulate was rejected.
    // This is intentionally conservative: it only skips a consumer for a short time after
    // the destination rejected the whole stack, and it is cleared when the channel is rebuilt.
    private static final boolean NEGATIVE_CACHE = Boolean.parseBoolean(System.getProperty("xnet.negativeCache", "true"));
    private static final int NEGATIVE_CACHE_TTL = 20; // ticks
    private final Map<SidedConsumer, Map<ItemKey, Long>> negativeCache = new HashMap<>();

    // Point 1: avoid resolving the destination TileEntity and IItemHandler
    // (world.getTileEntity, capability dispatch, wrappers) on every insert.
    // Entries are short lived and are cleared when the channel cache is rebuilt.
    private static final long HANDLER_CACHE_TTL = 100; // world ticks (5 s)
    private final Map<SidedConsumer, CachedHandler> handlerCache = new HashMap<>();
    private final Map<ConsumerId, BlockPos> consumerPosCache = new HashMap<>();

    // Lightweight counters for /xnetcachestats (reset with /xnetcachestats reset).
    public static final AtomicLong SIMULATE_CALLS = new AtomicLong();
    public static final AtomicLong CONSUMER_CHECKS = new AtomicLong();
    public static final AtomicLong CACHE_SKIPS = new AtomicLong();
    public static final AtomicLong SIMULATED_INSERTS = new AtomicLong();
    public static final AtomicLong REAL_INSERTS = new AtomicLong();
    public static final AtomicLong HANDLER_CACHE_HITS = new AtomicLong();
    public static final AtomicLong HANDLER_CACHE_MISSES = new AtomicLong();
    // Diagnostics: per-handler-type simulate counts
    public static final AtomicLong DRAWER_SIMULATES = new AtomicLong();
    public static final AtomicLong GT_PIPE_SIMULATES = new AtomicLong();
    public static final AtomicLong NORMAL_SIMULATES = new AtomicLong();
    public static final AtomicLong DRAWER_SKIP_HITS = new AtomicLong();
    // Diagnostics: top drawer targets by simulate count
    public static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> DRAWER_TARGET_COUNTS = new java.util.concurrent.ConcurrentHashMap<>();
    // Diagnostics: GT pipe insert simulates per pipe position (pipes that feed drawers)
    public static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> GT_PIPE_TARGET_COUNTS = new java.util.concurrent.ConcurrentHashMap<>();
    // Diagnostics: GT pipe insert simulates per (pipe position | item registry name:meta)
    public static final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> GT_PIPE_ITEM_COUNTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_TARGET_TRACKING = 256;
    // Per-position / per-item tallies above build String keys on every simulate (BlockPos.toString()
    // showed up as ~35% of the server thread in a spark profile). Off unless -Dxnet.cacheDebug=true.
    public static final boolean CACHE_DEBUG = Boolean.getBoolean("xnet.cacheDebug");
    public static final AtomicLong DRAWER_SKIP_MISSES = new AtomicLong();
    // Diagnostics: empty drawer fallthrough to virtual slot 0 (kept here for existing scripts)
    public static final AtomicLong EMPTY_DRAWER_FALLTHROUGH = StorageDrawersHandler.EMPTY_DRAWER_FALLTHROUGH;


    public enum ChannelMode {
        PRIORITY,
        ROUNDROBIN
    }

    private ChannelMode channelMode = ChannelMode.PRIORITY;
    private int delay = 0;
    private int roundRobinOffset = 0;
    private Map<ConsumerId, Integer> extractIndices = new HashMap<>();

    public ChannelMode getChannelMode() {
        return channelMode;
    }

    @Override
    public int getColors() {
        return 0;
    }

    @Override
    public JsonObject writeToJson() {
        JsonObject object = new JsonObject();
        object.add("mode", new JsonPrimitive(channelMode.name()));
        return object;
    }

    @Override
    public void readFromJson(JsonObject data) {
        channelMode = EnumStringTranslators.getItemChannelMode(data.get("mode").getAsString());
    }


    @Override
    public void readFromNBT(NBTTagCompound tag) {
        channelMode = ChannelMode.values()[tag.getByte("mode")];
        delay = tag.getInteger("delay");
        roundRobinOffset = tag.getInteger("offset");
        int[] cons = tag.getIntArray("extidx");
        for (int idx = 0 ; idx < cons.length ; idx += 2) {
            extractIndices.put(new ConsumerId(cons[idx]), cons[idx+1]);
        }
    }

    @Override
    public void writeToNBT(NBTTagCompound tag) {
        tag.setByte("mode", (byte) channelMode.ordinal());
        tag.setInteger("delay", delay);
        tag.setInteger("offset", roundRobinOffset);

        if (!extractIndices.isEmpty()) {
            int[] cons = new int[extractIndices.size() * 2];
            int idx = 0;
            for (Map.Entry<ConsumerId, Integer> entry : extractIndices.entrySet()) {
                cons[idx++] = entry.getKey().getId();
                cons[idx++] = entry.getValue();
            }
            tag.setIntArray("extidx", cons);
        }
    }

    private int getExtractIndex(ConsumerId consumer) {
        return extractIndices.getOrDefault(consumer, 0);
    }

    private void rememberExtractIndex(ConsumerId consumer, int index) {
        extractIndices.put(consumer, index);
    }

    private static class MInteger {
        private int i;

        public MInteger(int i) {
            this.i = i;
        }

        // This can return an index out of bounds!
        public int get() {
            return i;
        }

        // Safe get that is always in bounds
        public int getSafe(int bounds) {
            return bounds <= 0 ? i : (i % bounds);
        }

        public void set(int i) {
            this.i = i;
        }

        public void inc() {
            i++;
        }
    }

    private static Random random = new Random();

    @Override
    public void tick(int channel, IControllerContext context) {
        delay--;
        if (delay <= 0) {
            delay = 200*6;      // Multiply of the different speeds we have
        }
        if (delay % 5 != 0) {
            return;
        }
        int d = delay/5;

        updateCache(channel, context);
        World world = context.getControllerWorld();
        for (Map.Entry<SidedConsumer, ItemConnectorSettings> entry : itemExtractors.entrySet()) {
            ItemConnectorSettings settings = entry.getValue();
            if (settings.getSpeed() == 0 || d % settings.getSpeed() != 0) {
                continue;
            }

            SidedConsumer consumer = entry.getKey();
            ConsumerId consumerId = consumer.getConsumerId();
            BlockPos extractorPos = getCachedConsumerPos(context, consumerId);
            if (extractorPos != null) {
                EnumFacing side = consumer.getSide();
                BlockPos pos = extractorPos.offset(side);
                if (!WorldTools.chunkLoaded(world, pos)) {
                    continue;
                }

                if (checkRedstone(world, settings, extractorPos)) {
                    continue;
                }
                if (!context.matchColor(settings.getColorsMask())) {
                    continue;
                }

                CachedHandler resolved = resolveTarget(world, consumer, pos, settings.getFacing());
                if (resolved == null || resolved.te == null) {
                    continue;
                }

                if (ModSetup.rftools && resolved.storageScanner) {
                    RFToolsSupport.tickStorageScanner(context, settings, resolved.te, this);
                } else {
                    IItemHandler handler = resolved.handler;
                    if (handler != null) {
                        int idx = getStartExtractIndex(settings, consumerId, handler);
                        idx = tickItemHandler(context, settings, handler, idx);
                        if (handler.getSlots() > 0) {
                            rememberExtractIndex(consumerId, (idx + 1) % handler.getSlots());
                        }
                    }
                }
            }
        }
    }

    private int getStartExtractIndex(ItemConnectorSettings settings, ConsumerId consumerId, IItemHandler handler) {
        switch (settings.getExtractMode()) {
            case FIRST:
                return 0;
            case RND: {
                if (handler.getSlots() <= 0) {
                    return 0;
                }
                // Try 5 times to find a non empty slot
                for (int i = 0 ; i < 5 ; i++) {
                    int idx = random.nextInt(handler.getSlots());
                    if (!handler.getStackInSlot(idx).isEmpty()) {
                        return idx;
                    }
                }
                // Otherwise use a more complicated algorithm
                List<Integer> slots = new ArrayList<>();
                for (int i = 0 ; i < handler.getSlots() ; i++) {
                    if (!handler.getStackInSlot(i).isEmpty()) {
                        slots.add(i);
                    }
                }
                if (slots.isEmpty()) {
                    return 0;
                }
                return slots.get(random.nextInt(slots.size()));
            }
            case ORDER:
                return getExtractIndex(consumerId);
        }
        return 0;
    }


    private int tickItemHandler(IControllerContext context, ItemConnectorSettings settings, IItemHandler handler, int startIdx) {
        Predicate<ItemStack> extractMatcher = settings.getMatcher();

        Integer count = settings.getCount();
        int amount = 0;
        if (count != null) {
            amount = countItems(handler, extractMatcher);
            if (amount < count) {
                return startIdx;
            }
        }

        MInteger index = new MInteger(startIdx);
        while (true) {
            ItemStack stack = fetchItem(handler, true, extractMatcher, settings.getStackMode(), settings.getExtractAmount(), 64, index, startIdx);
            if (!stack.isEmpty()) {
                // Now that we have a stack we first reduce the amount of the stack if we want to keep a certain
                // number of items
                int toextract = stack.getCount();
                if (count != null) {
                    int canextract = amount-count;
                    if (canextract <= 0) {
                        index.inc();
                        continue;
                    }
                    if (canextract < toextract) {
                        toextract = canextract;
                        stack = stack.copy();
                        stack.setCount(toextract);
                    }
                }

                List<Pair<SidedConsumer, ItemConnectorSettings>> inserted = new ArrayList<>();
                int remaining = insertStackSimulate(inserted, context, stack);
                if (!inserted.isEmpty()) {
                    if (context.checkAndConsumeRF(ConfigSetup.controllerOperationRFT.get())) {
                        insertStackReal(context, inserted, fetchItem(handler, false, extractMatcher, settings.getStackMode(), settings.getExtractAmount(), toextract-remaining, index, startIdx));
                    }
                    break;
                } else {
                    index.inc();
                }
            } else {
                break;
            }
        }
        return index.getSafe(handler.getSlots());
    }

    // Returns what could not be inserted
    public int insertStackSimulate(@Nonnull List<Pair<SidedConsumer, ItemConnectorSettings>> inserted, @Nonnull IControllerContext context, @Nonnull ItemStack stack) {
        SIMULATE_CALLS.incrementAndGet();
        World world = context.getControllerWorld();
        if (channelMode == ChannelMode.PRIORITY) {
            roundRobinOffset = 0;       // Always start at 0
        }
        int total = stack.getCount();
        long now = world.getTotalWorldTime();
        ItemKey key = new ItemKey(stack);
        for (int j = 0 ; j < itemConsumers.size() ; j++) {
            int i = (j + roundRobinOffset) % itemConsumers.size();
            Pair<SidedConsumer, ItemConnectorSettings> entry = itemConsumers.get(i);
            ItemConnectorSettings settings = entry.getValue();

            CONSUMER_CHECKS.incrementAndGet();
            if (settings.getMatcher().test(stack)) {
                SidedConsumer consumer = entry.getKey();
                if (NEGATIVE_CACHE) {
                    Map<ItemKey, Long> blocked = negativeCache.get(consumer);
                    if (blocked != null) {
                        Long until = blocked.get(key);
                        if (until != null) {
                            if (now < until) {
                                CACHE_SKIPS.incrementAndGet();
                                continue;
                            }
                            blocked.remove(key);
                        }
                    }
                }
                BlockPos consumerPos = getCachedConsumerPos(context, consumer.getConsumerId());
                if (consumerPos != null) {
                    if (!WorldTools.chunkLoaded(world, consumerPos)) {
                        continue;
                    }

                    if (checkRedstone(world, settings, consumerPos)) {
                        continue;
                    }
                    if (!context.matchColor(settings.getColorsMask())) {
                        continue;
                    }

                    EnumFacing side = consumer.getSide();
                    BlockPos pos = consumerPos.offset(side);
                    CachedHandler resolved = resolveTarget(world, consumer, pos, settings.getFacing());
                    if (resolved == null || resolved.te == null) {
                        continue;
                    }
                    int actuallyinserted;
                    int toinsert = total;
                    ItemStack remaining;
                    Integer count = settings.getCount();

                    if (ModSetup.rftools && resolved.storageScanner) {
                        TileEntity te = resolved.te;
                        if (count != null) {
                            int amount = RFToolsSupport.countItems(te, settings.getMatcher(), count);
                            int caninsert = count - amount;
                            if (caninsert <= 0) {
                                continue;
                            }
                            toinsert = Math.min(toinsert, caninsert);
                            stack = stack.copy();
                            if (toinsert <= 0) {
                                stack.setCount(0);
                            } else {
                                stack.setCount(toinsert);
                            }
                        }
                        remaining = RFToolsSupport.insertItem(te, stack, true);
                    } else {
                        IItemHandler handler = resolved.handler;
                        if (handler != null) {
                            if (count != null) {
                                int amount = countItems(handler, settings.getMatcher());
                                int caninsert = count - amount;
                                if (caninsert <= 0) {
                                    continue;
                                }
                                toinsert = Math.min(toinsert, caninsert);
                                stack = stack.copy();
                                if (toinsert <= 0) {
                                    stack.setCount(0);
                                } else {
                                    stack.setCount(toinsert);
                                }
                            }
                            InventoryHandler inventory = resolved.inventory;
                            if (!inventory.canAccept(handler, stack)) {
                                DRAWER_SKIP_HITS.incrementAndGet();
                                if (NEGATIVE_CACHE) {
                                    negativeCache.computeIfAbsent(consumer, k -> new HashMap<>()).put(key.frozen(), now + NEGATIVE_CACHE_TTL);
                                }
                                continue;
                            } else {
                                DRAWER_SKIP_MISSES.incrementAndGet();
                            }
                            countSimulate(inventory, pos, stack);
                            remaining = inventory.insert(handler, stack, true);
                        } else {
                            continue;
                        }
                    }

                    actuallyinserted = toinsert - remaining.getCount();
                    if (count == null) {
                        // If we are not using a count then we restore 'stack' here as that is what
                        // we actually have to keep inserting until it is empty. If we are using a count
                        // then we don't do this as we don't want to risk stack getting null (on 1.10.2)
                        // from the insertItem() and then not being able to set stacksize a few lines
                        // above this
                        stack = remaining;
                    }
                    if (actuallyinserted > 0) {
                        SIMULATED_INSERTS.incrementAndGet();
                        inserted.add(entry);
                        total -= actuallyinserted;
                        if (total <= 0) {
                            return 0;
                        }
                    } else if (NEGATIVE_CACHE) {
                        // The whole stack was rejected: skip this consumer for a few ticks.
                        negativeCache.computeIfAbsent(consumer, k -> new HashMap<>()).put(key.frozen(), now + NEGATIVE_CACHE_TTL);
                    }
                }
            }
        }
        return total;
    }

    public void insertStackReal(@Nonnull IControllerContext context, @Nonnull List<Pair<SidedConsumer, ItemConnectorSettings>> inserted, @Nonnull ItemStack stack) {
        int total = stack.getCount();
        World world = context.getControllerWorld();
        for (Pair<SidedConsumer, ItemConnectorSettings> entry : inserted) {
            SidedConsumer consumer = entry.getKey();
            BlockPos consumerPosition = getCachedConsumerPos(context, consumer.getConsumerId());
            if (consumerPosition == null) {
                continue;
            }
            EnumFacing side = consumer.getSide();
            ItemConnectorSettings settings = entry.getValue();
            BlockPos pos = consumerPosition.offset(side);
            CachedHandler resolved = resolveTarget(world, consumer, pos, settings.getFacing());
            if (resolved == null || resolved.te == null) {
                continue;
            }
            if (ModSetup.rftools && resolved.storageScanner) {
                TileEntity te = resolved.te;
                int toinsert = total;
                Integer count = settings.getCount();
                if (count != null) {
                    int amount = RFToolsSupport.countItems(te, settings.getMatcher(), count);
                    int caninsert = count - amount;
                    if (caninsert <= 0) {
                        continue;
                    }
                    toinsert = Math.min(toinsert, caninsert);
                    stack = stack.copy();
                    if (toinsert <= 0) {
                        stack.setCount(0);
                    } else {
                        stack.setCount(toinsert);
                    }
                }
                ItemStack remaining = RFToolsSupport.insertItem(te, stack, false);
                int actuallyinserted = toinsert - remaining.getCount();
                if (count == null) {
                    // If we are not using a count then we restore 'stack' here as that is what
                    // we actually have to keep inserting until it is empty. If we are using a count
                    // then we don't do this as we don't want to risk stack getting null (on 1.10.2)
                    // from the insertItem() and then not being able to set stacksize a few lines
                    // above this
                    stack = remaining;
                }

                if (actuallyinserted > 0) {
                    REAL_INSERTS.incrementAndGet();
                    negativeCache.remove(consumer);
                    roundRobinOffset = (roundRobinOffset + 1) % itemConsumers.size();
                    total -= actuallyinserted;
                    if (total <= 0) {
                        return;
                    }
                }

            } else {
                IItemHandler handler = resolved.handler;
                if (handler == null) {
                    continue;
                }

                int toinsert = total;
                Integer count = settings.getCount();
                if (count != null) {
                    int amount = countItems(handler, settings.getMatcher());
                    int caninsert = count - amount;
                    if (caninsert <= 0) {
                        continue;
                    }
                    toinsert = Math.min(toinsert, caninsert);
                    stack = stack.copy();
                    if (toinsert <= 0) {
                        stack.setCount(0);
                    } else {
                        stack.setCount(toinsert);
                    }
                }
                ItemStack remaining = resolved.inventory.insert(handler, stack, false);
                int actuallyinserted = toinsert - remaining.getCount();
                if (count == null) {
                    // If we are not using a count then we restore 'stack' here as that is what
                    // we actually have to keep inserting until it is empty. If we are using a count
                    // then we don't do this as we don't want to risk stack getting null (on 1.10.2)
                    // from the insertItem() and then not being able to set stacksize a few lines
                    // above this
                    stack = remaining;
                }

                if (actuallyinserted > 0) {
                    REAL_INSERTS.incrementAndGet();
                    negativeCache.remove(consumer);
                    roundRobinOffset = (roundRobinOffset + 1) % itemConsumers.size();
                    total -= actuallyinserted;
                    if (total <= 0) {
                        return;
                    }
                }
            }
        }
    }

    private int countItems(IItemHandler handler, Predicate<ItemStack> matcher) {
        int cnt = 0;
        for (int i = 0 ; i < handler.getSlots() ; i++) {
            ItemStack s = handler.getStackInSlot(i);
            if (!s.isEmpty()) {
                if (matcher.test(s)) {
                    cnt += s.getCount();
                }
            }
        }
        return cnt;
    }


    private ItemStack fetchItem(IItemHandler handler, boolean simulate, Predicate<ItemStack> matcher, ItemConnectorSettings.StackMode stackMode, int extractAmount, int maxamount, MInteger index, int startIdx) {
        if (handler.getSlots() <= 0) {
            return ItemStack.EMPTY;
        }
        for (int i = index.get(); i < handler.getSlots()+startIdx ; i++) {
            int j = i % handler.getSlots();
            ItemStack stack = handler.getStackInSlot(j);
            if (!stack.isEmpty()) {
                int s = 0;
                switch (stackMode) {
                    case SINGLE:
                        s = 1;
                        break;
                    case STACK:
                        s = stack.getMaxStackSize();
                        break;
                    case COUNT:
                        s = extractAmount;
                        break;
                }
                s = Math.min(s, maxamount);
                stack = handler.extractItem(j, s, simulate);
                if (!stack.isEmpty() && matcher.test(stack)) {
                    index.set(i);
                    return stack;
                }
            }
        }
        return ItemStack.EMPTY;
    }


    private void updateCache(int channel, IControllerContext context) {
        if (itemExtractors == null) {
            handlerCache.clear();
            consumerPosCache.clear();
            InventoryHandlerRegistry.clearCaches();
            itemExtractors = new HashMap<>();
            itemConsumers = new ArrayList<>();
            Map<SidedConsumer, IConnectorSettings> connectors = context.getConnectors(channel);
            for (Map.Entry<SidedConsumer, IConnectorSettings> entry : connectors.entrySet()) {
                ItemConnectorSettings con = (ItemConnectorSettings) entry.getValue();
                if (con.getItemMode() == ItemConnectorSettings.ItemMode.EXT) {
                    itemExtractors.put(entry.getKey(), con);
                } else {
                    itemConsumers.add(Pair.of(entry.getKey(), con));
                }
            }
            connectors = context.getRoutedConnectors(channel);
            for (Map.Entry<SidedConsumer, IConnectorSettings> entry : connectors.entrySet()) {
                ItemConnectorSettings con = (ItemConnectorSettings) entry.getValue();
                if (con.getItemMode() == ItemConnectorSettings.ItemMode.INS) {
                    itemConsumers.add(Pair.of(entry.getKey(), con));
                }
            }

            itemConsumers.sort((o1, o2) -> o2.getRight().getPriority().compareTo(o1.getRight().getPriority()));
        }
    }

    @Override
    public void cleanCache() {
        itemExtractors = null;
        itemConsumers = null;
        negativeCache.clear();
        handlerCache.clear();
        consumerPosCache.clear();
        InventoryHandlerRegistry.clearCaches();
    }

    @Override
    public boolean isEnabled(String tag) {
        return true;
    }

    @Nullable
    @Override
    public IndicatorIcon getIndicatorIcon() {
        return new IndicatorIcon(iconGuiElements, 0, 80, 11, 10);
    }

    @Nullable
    @Override
    public String getIndicator() {
        return null;
    }

    @Override
    public void createGui(IEditorGui gui) {
        gui.nl().choices(TAG_MODE, "Item distribution mode", channelMode, ChannelMode.values());
    }

    @Override
    public void update(Map<String, Object> data) {
        channelMode = ChannelMode.valueOf(((String)data.get(TAG_MODE)).toUpperCase());
        roundRobinOffset = 0;
        negativeCache.clear();
        handlerCache.clear();
        consumerPosCache.clear();
        InventoryHandlerRegistry.clearCaches();
    }

    @Nullable
    public static IItemHandler getItemHandlerAt(@Nullable TileEntity te, EnumFacing intSide) {
        if (te != null && te.hasCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, intSide)) {
            IItemHandler handler = te.getCapability(CapabilityItemHandler.ITEM_HANDLER_CAPABILITY, intSide);
            if (handler != null) {
                return handler;
            }
        } else if (te instanceof ISidedInventory) {
            // Support for old inventory
            ISidedInventory sidedInventory = (ISidedInventory) te;
            return new SidedInvWrapper(sidedInventory, intSide);
        } else if (te instanceof IInventory) {
            // Support for old inventory
            IInventory inventory = (IInventory) te;
            return new InvWrapper(inventory);
        }
        return null;
    }

    /** Diagnostics per destination handler type (same counters as before the handler registry). */
    private static void countSimulate(InventoryHandler inventory, BlockPos pos, ItemStack stack) {
        String id = inventory.getId();
        if (GtItemPipeHandler.ID.equals(id)) {
            GT_PIPE_SIMULATES.incrementAndGet();
            if (!CACHE_DEBUG) {
                return;
            }
            // Per-pipe tally: which GT pipes get the most insert simulates.
            if (GT_PIPE_TARGET_COUNTS.size() < MAX_TARGET_TRACKING || GT_PIPE_TARGET_COUNTS.containsKey(pos.toString())) {
                GT_PIPE_TARGET_COUNTS.computeIfAbsent(pos.toString(), k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
            }
            // Per (pipe, item) tally: separates "filter too wide" from "extractor tries many items".
            String pairKey = pos.toString() + "|" + stack.getItem().getRegistryName() + ":" + stack.getMetadata();
            if (GT_PIPE_ITEM_COUNTS.size() < MAX_TARGET_TRACKING * 4 || GT_PIPE_ITEM_COUNTS.containsKey(pairKey)) {
                GT_PIPE_ITEM_COUNTS.computeIfAbsent(pairKey, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
            }
        } else if (StorageDrawersHandler.ID.equals(id)) {
            DRAWER_SIMULATES.incrementAndGet();
            if (!CACHE_DEBUG) {
                return;
            }
            // Track top drawer targets
            if (DRAWER_TARGET_COUNTS.size() < MAX_TARGET_TRACKING || DRAWER_TARGET_COUNTS.containsKey(pos.toString())) {
                DRAWER_TARGET_COUNTS.computeIfAbsent(pos.toString(), k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
            }
        } else {
            NORMAL_SIMULATES.incrementAndGet();
        }
    }

    @Nullable
    private BlockPos getCachedConsumerPos(IControllerContext context, ConsumerId consumerId) {
        BlockPos cached = consumerPosCache.get(consumerId);
        if (cached != null) {
            return cached;
        }
        BlockPos resolved = context.findConsumerPosition(consumerId);
        if (resolved != null) {
            consumerPosCache.put(consumerId, resolved);
        }
        return resolved;
    }

    @Nullable
    private CachedHandler resolveTarget(World world, SidedConsumer consumer, BlockPos targetPos, EnumFacing facing) {
        // World ticks instead of System.nanoTime(): this runs for every consumer on every simulate.
        long now = world.getTotalWorldTime();
        CachedHandler cached = handlerCache.get(consumer);
        if (cached != null && TickClock.isLive(now, cached.expires, HANDLER_CACHE_TTL) && cached.side == facing
                && cached.te != null && !cached.te.isInvalid() && cached.te.getWorld() == world) {
            HANDLER_CACHE_HITS.incrementAndGet();
            return cached;
        }
        HANDLER_CACHE_MISSES.incrementAndGet();
        TileEntity te = world.getTileEntity(targetPos);
        if (te == null || te.isInvalid()) {
            handlerCache.remove(consumer);
            return null;
        }
        boolean scanner = ModSetup.rftools && RFToolsSupport.isStorageScanner(te);
        IItemHandler handler = scanner ? null : getItemHandlerAt(te, facing);
        if (!scanner && handler == null) {
            handlerCache.remove(consumer);
            return null;
        }
        InventoryHandler inventory = handler == null ? null : InventoryHandlerRegistry.get(te, handler);
        CachedHandler created = new CachedHandler(te, handler, inventory, facing, scanner, now + HANDLER_CACHE_TTL);
        handlerCache.put(consumer, created);
        return created;
    }

    private static final class CachedHandler {
        private final TileEntity te;
        private final IItemHandler handler;
        /** Handler registered for {@link #handler}; null only for an RFTools storage scanner. */
        private final InventoryHandler inventory;
        private final EnumFacing side;
        private final boolean storageScanner;
        private final long expires;

        private CachedHandler(TileEntity te, IItemHandler handler, InventoryHandler inventory, EnumFacing side, boolean storageScanner, long expires) {
            this.te = te;
            this.handler = handler;
            this.inventory = inventory;
            this.side = side;
            this.storageScanner = storageScanner;
            this.expires = expires;
        }
    }

    /**
     * Item + meta + NBT. Without the NBT, rejecting one variant of an item (a damaged tool,
     * a filled cell...) blocked every other variant of it for NEGATIVE_CACHE_TTL ticks.
     * Lookups use the stack's tag as is; {@link #frozen()} copies it before it is stored.
     */
    private static final class ItemKey {
        private final Item item;
        private final int meta;
        @Nullable
        private final NBTTagCompound tag;

        private ItemKey(ItemStack stack) {
            this(stack.getItem(), stack.getMetadata(), stack.getTagCompound());
        }

        private ItemKey(Item item, int meta, @Nullable NBTTagCompound tag) {
            this.item = item;
            this.meta = meta;
            this.tag = tag;
        }

        /** A copy safe to keep in a map even if the original stack's NBT changes later. */
        private ItemKey frozen() {
            return tag == null ? this : new ItemKey(item, meta, tag.copy());
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof ItemKey)) {
                return false;
            }
            ItemKey other = (ItemKey) o;
            return meta == other.meta && item == other.item && Objects.equals(tag, other.tag);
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


