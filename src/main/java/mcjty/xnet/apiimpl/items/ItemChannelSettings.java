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
import mcjty.xnet.audit.TransferAudit;
import mcjty.xnet.apiimpl.items.inventory.Fingerprints;
import mcjty.xnet.apiimpl.items.inventory.GtItemPipeHandler;
import mcjty.xnet.apiimpl.items.inventory.InsertDebugStats;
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
    // Laid out per item: one lookup per stack gives the entries of every consumer, indexed by the
    // consumer's position in itemConsumers. A real insert into a consumer bumps its epoch, which
    // invalidates all its entries at once (they are dropped lazily when met).
    private final Map<ItemKey, NegRow> negativeCache = new HashMap<>();
    private int[] consumerEpoch = new int[0];
    private final Map<SidedConsumer, Integer> consumerIndex = new HashMap<>();
    private final ItemKey probe = new ItemKey();
    private static final int NEGATIVE_CACHE_MAX_ITEMS = 8192;

    private static final class NegRow {
        NegEntry[] byConsumer;

        NegRow(int consumers) {
            byConsumer = new NegEntry[consumers];
        }
    }
    // After NEGATIVE_CACHE_TTL an entry is re-checked against the destination's content
    // fingerprint: unchanged -> still rejected, extend without simulating. Only after
    // NEGATIVE_CACHE_MAX_AGE (or a changed/unknown fingerprint) is the insert simulated again.
    private static final int NEGATIVE_CACHE_MAX_AGE = Integer.getInteger("xnet.negativeCacheMaxAge", 200); // ticks
    public static final AtomicLong FINGERPRINT_EXTENDS = new AtomicLong();
    public static final AtomicLong FINGERPRINT_CHANGED = new AtomicLong();

    private static final class NegEntry {
        long until;
        final long born;
        final long fingerprint;
        final int epoch;
        /** The destination as resolved when rejected: re-checked without a handlerCache lookup. */
        @Nullable final CachedHandler target;

        NegEntry(long until, long born, long fingerprint, int epoch, @Nullable CachedHandler target) {
            this.until = until;
            this.born = born;
            this.fingerprint = fingerprint;
            this.epoch = epoch;
            this.target = target;
        }
    }

    /** The row for this item, created if needed; sized for the current consumer list. */
    private NegRow rowFor(@Nullable NegRow row, ItemKey key) {
        int n = itemConsumers.size();
        if (row == null) {
            if (negativeCache.size() >= NEGATIVE_CACHE_MAX_ITEMS) {
                negativeCache.clear();
            }
            row = new NegRow(n);
            negativeCache.put(key.frozen(), row);
        } else if (row.byConsumer.length != n) {
            row.byConsumer = new NegEntry[n];
        }
        return row;
    }

    private NegRow putNegative(@Nullable NegRow row, int idx, ItemKey key, long now, CachedHandler target,
                               boolean transientReject) {
        InventoryHandler inventory = target.inventory;
        IItemHandler handler = target.handler;
        long fp = transientReject || inventory == null || handler == null
                ? Fingerprints.UNKNOWN : Fingerprints.of(inventory, handler);
        row = rowFor(row, key);
        row.byConsumer[idx] = new NegEntry(now + NEGATIVE_CACHE_TTL, now, fp, consumerEpoch[idx],
                fp == Fingerprints.UNKNOWN ? null : target);
        return row;
    }

    /** A real insert went into this consumer: forget all its rejections. */
    private void consumerChanged(SidedConsumer consumer) {
        Integer idx = consumerIndex.get(consumer);
        if (idx != null && idx < consumerEpoch.length) {
            consumerEpoch[idx]++;
        }
    }

    /** Is this expired entry still valid because the destination did not change? */
    private boolean stillRejected(SidedConsumer consumer, NegEntry ne, long now) {
        if (ne.fingerprint == Fingerprints.UNKNOWN || now - ne.born >= NEGATIVE_CACHE_MAX_AGE) {
            return false;
        }
        // The handler resolved at rejection time, without a map lookup; once its handlerCache
        // lifetime is over fall back to the current cache entry (refreshed by resolveTarget).
        CachedHandler ch = ne.target;
        if (ch == null || !TickClock.isLive(now, ch.expires, HANDLER_CACHE_TTL)) {
            ch = handlerCache.get(consumer);
        }
        if (ch == null || ch.handler == null || ch.inventory == null || ch.te == null || ch.te.isInvalid()) {
            return false;
        }
        if (Fingerprints.of(ch.inventory, ch.handler) == ne.fingerprint) {
            FINGERPRINT_EXTENDS.incrementAndGet();
            return true;
        }
        FINGERPRINT_CHANGED.incrementAndGet();
        return false;
    }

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
    /** Destinations skipped by InventoryHandler.mayAcceptType (type-level "hard filter"). */
    public static final AtomicLong TYPE_FILTER_SKIPS = new AtomicLong();
    // Per-destination / per-item diagnostics live in InsertDebugStats (off by default,
    // -Dxnet.cacheDebug=true or /xnetpipestats start). They replace the old String-keyed
    // DRAWER_TARGET_COUNTS / GT_PIPE_TARGET_COUNTS / GT_PIPE_ITEM_COUNTS maps.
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
                        transferReal(context, inserted, handler, settings, extractMatcher, stack, toextract - remaining, index, startIdx);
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
        if (consumerEpoch.length != itemConsumers.size()) {
            // Consumer list built elsewhere: start the per-consumer layout afresh.
            negativeCache.clear();
            consumerIndex.clear();
            consumerEpoch = new int[itemConsumers.size()];
            for (int k = 0; k < itemConsumers.size(); k++) {
                consumerIndex.put(itemConsumers.get(k).getKey(), k);
            }
        }
        ItemKey key = probe.set(stack);
        NegRow row = NEGATIVE_CACHE ? negativeCache.get(key) : null;
        if (row != null && row.byConsumer.length != itemConsumers.size()) {
            row.byConsumer = new NegEntry[itemConsumers.size()];
        }
        for (int j = 0 ; j < itemConsumers.size() ; j++) {
            int i = (j + roundRobinOffset) % itemConsumers.size();
            Pair<SidedConsumer, ItemConnectorSettings> entry = itemConsumers.get(i);
            ItemConnectorSettings settings = entry.getValue();

            CONSUMER_CHECKS.incrementAndGet();
            if (settings.getMatcher().test(stack)) {
                SidedConsumer consumer = entry.getKey();
                if (row != null) {
                    NegEntry ne = row.byConsumer[i];
                    if (ne != null) {
                        if (ne.epoch != consumerEpoch[i]) {
                            row.byConsumer[i] = null;
                        } else {
                            boolean skip = now < ne.until;
                            if (!skip && stillRejected(consumer, ne, now)) {
                                ne.until = now + NEGATIVE_CACHE_TTL;
                                skip = true;
                            }
                            if (skip) {
                                CACHE_SKIPS.incrementAndGet();
                                if (InsertDebugStats.enabled) {
                                    recordSkip(context, world, consumer, stack, InsertDebugStats.Kind.SKIP_NEGATIVE);
                                }
                                continue;
                            }
                            row.byConsumer[i] = null;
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
                            if (!inventory.mayAcceptType(handler, stack)) {
                                // Type filter: this destination can never take the item while
                                // what it accepts is unchanged. The negative entry gets the plain
                                // TTL and no fingerprint; the retry after it is cheap because the
                                // filter answers from its own memo (see GtTypeFilter).
                                TYPE_FILTER_SKIPS.incrementAndGet();
                                if (InsertDebugStats.enabled) {
                                    InsertDebugStats.record(world.provider.getDimension(), pos, inventory.getId(), stack,
                                            InsertDebugStats.Kind.SKIP_PRECHECK);
                                }
                                if (NEGATIVE_CACHE) {
                                    row = putNegative(row, i, key, now, resolved, true);
                                }
                                continue;
                            }
                            if (!inventory.canAccept(handler, stack)) {
                                DRAWER_SKIP_HITS.incrementAndGet();
                                if (InsertDebugStats.enabled) {
                                    InsertDebugStats.record(world.provider.getDimension(), pos, inventory.getId(), stack,
                                            InsertDebugStats.Kind.SKIP_PRECHECK);
                                }
                                if (NEGATIVE_CACHE) {
                                    // canAccept ignores pipe throughput: not transient.
                                    row = putNegative(row, i, key, now, resolved, false);
                                }
                                continue;
                            } else {
                                DRAWER_SKIP_MISSES.incrementAndGet();
                            }
                            countSimulate(inventory);
                            remaining = inventory.insert(handler, stack, true);
                            if (InsertDebugStats.enabled) {
                                InsertDebugStats.Kind kind = inventory != GtItemPipeHandler.INSTANCE
                                        ? InsertDebugStats.Kind.SIM_OTHER
                                        : GtItemPipeHandler.lastInsertWasNative()
                                        ? InsertDebugStats.Kind.SIM_GT_NATIVE : InsertDebugStats.Kind.SIM_ROUTE_TABLE;
                                InsertDebugStats.record(world.provider.getDimension(), pos, inventory.getId(), stack, kind);
                            }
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
                        // The whole stack was rejected: skip this consumer for a few ticks, and
                        // longer while its contents do not change. A GT pipe that only refused
                        // because of its per-second limit gets the plain TTL.
                        boolean transientReject = resolved.inventory == GtItemPipeHandler.INSTANCE
                                && GtItemPipeHandler.lastInsertThroughputLimited();
                        if (transientReject) {
                            GtItemPipeHandler.FP_THROUGHPUT.incrementAndGet();
                        }
                        row = putNegative(row, i, key, now, resolved, transientReject);
                    }
                }
            }
        }
        return total;
    }

    public void insertStackReal(@Nonnull IControllerContext context, @Nonnull List<Pair<SidedConsumer, ItemConnectorSettings>> inserted, @Nonnull ItemStack stack) {
        ItemStack extracted = stack;
        int left = insertStackRealLeft(context, inserted, stack);
        if (left > 0) {
            // The source already gave these items up and the simulation said they fit:
            // nothing puts them back, so they are gone. Record it (rare path, see TransferAudit).
            reportItemLeftover(context, inserted, extracted, left);
        }
    }

    private void reportItemLeftover(@Nonnull IControllerContext context, @Nonnull List<Pair<SidedConsumer, ItemConnectorSettings>> inserted,
                                    @Nonnull ItemStack extracted, int left) {
        World world = context.getControllerWorld();
        List<BlockPos> targets = new ArrayList<>();
        for (Pair<SidedConsumer, ItemConnectorSettings> entry : inserted) {
            BlockPos p = getCachedConsumerPos(context, entry.getKey().getConsumerId());
            if (p != null) {
                targets.add(p.offset(entry.getKey().getSide()));
            }
        }
        TransferAudit.itemLeftover(world.provider.getDimension(), world.getTotalWorldTime(), extracted, left, targets);
    }

    /** Real insert; returns how many items of {@code stack} no consumer took. */
    private int insertStackRealLeft(@Nonnull IControllerContext context, @Nonnull List<Pair<SidedConsumer, ItemConnectorSettings>> inserted, @Nonnull ItemStack stack) {
        int total = stack.getCount();
        for (Pair<SidedConsumer, ItemConnectorSettings> entry : inserted) {
            if (total <= 0) {
                return 0;
            }
            ItemStack part = stack.copy();
            part.setCount(total);
            total -= insertInto(context, entry, part, false);
        }
        return Math.max(total, 0);
    }

    /**
     * Insert (or simulate inserting) {@code stack} into one consumer, honouring its filter and
     * its count limit. Returns how many items it took. {@code stack} is not modified.
     */
    private int insertInto(@Nonnull IControllerContext context, @Nonnull Pair<SidedConsumer, ItemConnectorSettings> entry,
                           @Nonnull ItemStack stack, boolean simulate) {
        if (stack.isEmpty()) {
            return 0;
        }
        World world = context.getControllerWorld();
        SidedConsumer consumer = entry.getKey();
        ItemConnectorSettings settings = entry.getValue();
        if (!settings.getMatcher().test(stack)) {
            return 0;
        }
        BlockPos consumerPosition = getCachedConsumerPos(context, consumer.getConsumerId());
        if (consumerPosition == null) {
            return 0;
        }
        BlockPos pos = consumerPosition.offset(consumer.getSide());
        CachedHandler resolved = resolveTarget(world, consumer, pos, settings.getFacing());
        if (resolved == null || resolved.te == null) {
            return 0;
        }
        int toinsert = stack.getCount();
        Integer count = settings.getCount();
        ItemStack remaining;
        if (ModSetup.rftools && resolved.storageScanner) {
            TileEntity te = resolved.te;
            if (count != null) {
                int amount = RFToolsSupport.countItems(te, settings.getMatcher(), count);
                toinsert = Math.min(toinsert, count - amount);
            }
            if (toinsert <= 0) {
                return 0;
            }
            ItemStack part = stack.copy();
            part.setCount(toinsert);
            remaining = RFToolsSupport.insertItem(te, part, simulate);
        } else {
            IItemHandler handler = resolved.handler;
            if (handler == null) {
                return 0;
            }
            if (count != null) {
                int amount = countItems(handler, settings.getMatcher());
                toinsert = Math.min(toinsert, count - amount);
            }
            if (toinsert <= 0) {
                return 0;
            }
            ItemStack part = stack.copy();
            part.setCount(toinsert);
            remaining = resolved.inventory.insert(handler, part, simulate);
        }
        int actuallyinserted = toinsert - (remaining == null ? 0 : remaining.getCount());
        if (actuallyinserted > 0 && !simulate) {
            REAL_INSERTS.incrementAndGet();
            consumerChanged(consumer);
            roundRobinOffset = (roundRobinOffset + 1) % itemConsumers.size();
        }
        return Math.max(actuallyinserted, 0);
    }

    public static final AtomicLong RETURNED_TO_SOURCE = new AtomicLong();

    /**
     * The real half of a transfer, one consumer at a time: for each consumer the simulation
     * picked, ask it again how much it takes now, extract only that from the source, insert it.
     * Asking again matters when two consumers lead to the same inventory (duplicate routed
     * connectors, two connectors or two GT pipes into one machine): the simulation counted that
     * room once per consumer, but it is only there once. Anything a consumer still refuses after
     * the extraction goes back into the source slot; only if the source refuses it too is it lost
     * (and reported).
     */
    private void transferReal(@Nonnull IControllerContext context, @Nonnull List<Pair<SidedConsumer, ItemConnectorSettings>> inserted,
                              @Nonnull IItemHandler source, @Nonnull ItemConnectorSettings settings,
                              @Nonnull Predicate<ItemStack> matcher, @Nonnull ItemStack planned, int amount,
                              @Nonnull MInteger index, int startIdx) {
        for (Pair<SidedConsumer, ItemConnectorSettings> entry : inserted) {
            if (amount <= 0) {
                return;
            }
            ItemStack offer = fetchItem(source, true, matcher, settings.getStackMode(), settings.getExtractAmount(), amount, index, startIdx);
            // Only the item the simulation planned for: once its slot is empty, stop.
            if (offer.isEmpty() || (!planned.isEmpty() && !ItemHandlerHelper.canItemStacksStack(offer, planned))) {
                return;
            }
            if (planned.isEmpty()) {
                planned = offer;
            }
            int fits = insertInto(context, entry, offer, true);
            if (fits <= 0) {
                continue;
            }
            ItemStack taken = fetchItem(source, false, matcher, settings.getStackMode(), settings.getExtractAmount(), fits, index, startIdx);
            if (taken.isEmpty()) {
                return;
            }
            int slot = index.get() % source.getSlots();
            int placed = insertInto(context, entry, taken, false);
            amount -= placed;
            int left = taken.getCount() - placed;
            if (left > 0) {
                ItemStack back = taken.copy();
                back.setCount(left);
                back = source.insertItem(slot, back, false);
                if (!back.isEmpty()) {
                    back = ItemHandlerHelper.insertItem(source, back, false);
                }
                if (back.isEmpty()) {
                    RETURNED_TO_SOURCE.addAndGet(left);
                } else {
                    List<Pair<SidedConsumer, ItemConnectorSettings>> one = Collections.singletonList(entry);
                    reportItemLeftover(context, one, taken, back.getCount());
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


    private static <S> boolean containsConsumer(List<Pair<SidedConsumer, S>> list, SidedConsumer key) {
        for (Pair<SidedConsumer, S> p : list) {
            if (p.getKey().equals(key)) {
                return true;
            }
        }
        return false;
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
                // A router can hand back this controller's own connectors: count each consumer once.
                if (con.getItemMode() == ItemConnectorSettings.ItemMode.INS && !containsConsumer(itemConsumers, entry.getKey())) {
                    itemConsumers.add(Pair.of(entry.getKey(), con));
                }
            }

            itemConsumers.sort((o1, o2) -> o2.getRight().getPriority().compareTo(o1.getRight().getPriority()));
            negativeCache.clear();
            consumerIndex.clear();
            consumerEpoch = new int[itemConsumers.size()];
            for (int k = 0; k < itemConsumers.size(); k++) {
                consumerIndex.put(itemConsumers.get(k).getKey(), k);
            }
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

    /** Cheap per-handler-type counters (always on). */
    private static void countSimulate(InventoryHandler inventory) {
        if (inventory == GtItemPipeHandler.INSTANCE) {
            GT_PIPE_SIMULATES.incrementAndGet();
        } else if (inventory == StorageDrawersHandler.INSTANCE) {
            DRAWER_SIMULATES.incrementAndGet();
        } else {
            NORMAL_SIMULATES.incrementAndGet();
        }
    }

    /** Debug only: record a negative-cache skip against the consumer's destination. */
    private void recordSkip(IControllerContext context, World world, SidedConsumer consumer, ItemStack stack,
                            InsertDebugStats.Kind kind) {
        BlockPos consumerPos = getCachedConsumerPos(context, consumer.getConsumerId());
        if (consumerPos == null) {
            return;
        }
        CachedHandler cached = handlerCache.get(consumer);
        String id = cached != null && cached.inventory != null ? cached.inventory.getId() : null;
        InsertDebugStats.record(world.provider.getDimension(), consumerPos.offset(consumer.getSide()), id, stack, kind);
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
        // Mutable only for the per-channel lookup probe (set()); keys stored in maps are frozen().
        private Item item;
        private int meta;
        @Nullable
        private NBTTagCompound tag;
        private int hash;

        private ItemKey() {
        }

        private ItemKey(Item item, int meta, @Nullable NBTTagCompound tag, int hash) {
            this.item = item;
            this.meta = meta;
            this.tag = tag;
            this.hash = hash;
        }

        /**
         * Item identity hashes are close together and metas are small: 31*h+meta put many GT
         * meta items in the same buckets (treeified bins in the profile). Mix the bits instead.
         */
        private static int hashOf(Item item, int meta, @Nullable NBTTagCompound tag) {
            int h = System.identityHashCode(item) * 0x9E3779B9 + meta * 0x85EBCA6B;
            if (tag != null) {
                h += tag.hashCode() * 0xC2B2AE35;
            }
            h ^= h >>> 16;
            h *= 0x7FEB352D;
            h ^= h >>> 15;
            return h;
        }

        /** Reuse this key for a lookup; never store a probe in a map. */
        private ItemKey set(ItemStack stack) {
            this.item = stack.getItem();
            this.meta = stack.getMetadata();
            this.tag = stack.getTagCompound();
            this.hash = hashOf(item, meta, tag);
            return this;
        }

        /** A copy safe to keep in a map even if the original stack's NBT changes later. */
        private ItemKey frozen() {
            return new ItemKey(item, meta, tag == null ? null : tag.copy(), hash);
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
            return hash == other.hash && meta == other.meta && item == other.item && Objects.equals(tag, other.tag);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

}


