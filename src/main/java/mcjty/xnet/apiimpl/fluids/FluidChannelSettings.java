package mcjty.xnet.apiimpl.fluids;

import mcjty.xnet.audit.TransferAudit;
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
import mcjty.xnet.apiimpl.items.inventory.FluidFilters;
import mcjty.xnet.apiimpl.items.inventory.InsertDebugStats;
import mcjty.xnet.api.keys.SidedConsumer;
import mcjty.xnet.config.ConfigSetup;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.IFluidTankProperties;
import org.apache.commons.lang3.tuple.Pair;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

public class FluidChannelSettings extends DefaultChannelSettings implements IChannelSettings {

    public static final ResourceLocation iconGuiElements = new ResourceLocation(XNet.MODID, "textures/gui/guielements.png");

    public static final String TAG_MODE = "mode";

    public enum ChannelMode {
        PRIORITY,
        DISTRIBUTE
    }

    private ChannelMode channelMode = ChannelMode.DISTRIBUTE;
    private int delay = 0;
    private int roundRobinOffset = 0;

    // Cache data
    private Map<SidedConsumer, FluidConnectorSettings> fluidExtractors = null;
    private List<Pair<SidedConsumer, FluidConnectorSettings>> fluidConsumers = null;

    private static final boolean NEGATIVE_CACHE = Boolean.parseBoolean(System.getProperty("xnet.negativeCache", "true"));
    private static final int NEGATIVE_CACHE_TTL = 20;
    // Per fluid: one row with an expiry per consumer (index in fluidConsumers). A real fill into a
    // consumer bumps its epoch, which drops its rejections. No allocation per reject or fill.
    private final Map<FluidKey, NegRow> negativeCache = new HashMap<>();
    private int[] consumerEpoch = new int[0];
    private final Map<SidedConsumer, Integer> consumerIndex = new HashMap<>();
    private final FluidKey probe = new FluidKey();

    private static final class NegRow {
        long[] until;
        int[] epoch;

        NegRow(int n) {
            until = new long[n];
            epoch = new int[n];
        }
    }

    private void syncLayout() {
        if (consumerEpoch.length != fluidConsumers.size()) {
            negativeCache.clear();
            consumerIndex.clear();
            consumerEpoch = new int[fluidConsumers.size()];
            for (int k = 0; k < fluidConsumers.size(); k++) {
                consumerIndex.put(fluidConsumers.get(k).getKey(), k);
            }
        }
    }

    private void consumerFilled(SidedConsumer consumer) {
        Integer idx = consumerIndex.get(consumer);
        if (idx != null && idx < consumerEpoch.length) {
            consumerEpoch[idx]++;
        }
    }

    // World ticks instead of System.nanoTime(), as for items: 100 ticks = the former 5 s.
    private static final long HANDLER_CACHE_TTL = 100;
    private final Map<SidedConsumer, CachedFluidHandler> handlerCache = new HashMap<>();
    private final Map<mcjty.xnet.api.keys.ConsumerId, BlockPos> consumerPosCache = new HashMap<>();
    // Transient: next fluid index to try first for unfiltered extractors on multi-fluid handlers.
    private final Map<SidedConsumer, Integer> fluidRotation = new HashMap<>();

    // Lightweight counters for /xnetcachestats (reset with /xnetcachestats reset).
    public static final AtomicLong FLUID_SIMULATE_CALLS = new AtomicLong();
    public static final AtomicLong FLUID_CONSUMER_CHECKS = new AtomicLong();
    public static final AtomicLong FLUID_CACHE_SKIPS = new AtomicLong();
    public static final AtomicLong FLUID_SIMULATED_FILLS = new AtomicLong();
    public static final AtomicLong FLUID_REAL_FILLS = new AtomicLong();
    public static final AtomicLong FLUID_HANDLER_CACHE_HITS = new AtomicLong();
    public static final AtomicLong FLUID_HANDLER_CACHE_MISSES = new AtomicLong();
    public static final AtomicLong FLUID_TYPE_SKIPS = new AtomicLong();
    public static final AtomicLong FLUID_ROOM_SKIPS = new AtomicLong();
    public static final AtomicLong FLUID_PIPE_SIMULATES = new AtomicLong();
    public static final AtomicLong FLUID_OTHER_SIMULATES = new AtomicLong();

    public ChannelMode getChannelMode() {
        return channelMode;
    }

    @Override
    public JsonObject writeToJson() {
        JsonObject object = new JsonObject();
        object.add("mode", new JsonPrimitive(channelMode.name()));
        return object;
    }

    @Override
    public void readFromJson(JsonObject data) {
        channelMode = EnumStringTranslators.getFluidChannelMode(data.get("mode").getAsString());
    }


    @Override
    public void readFromNBT(NBTTagCompound tag) {
        channelMode = ChannelMode.values()[tag.getByte("mode")];
        delay = tag.getInteger("delay");
        roundRobinOffset = tag.getInteger("offset");
    }

    @Override
    public void writeToNBT(NBTTagCompound tag) {
        tag.setByte("mode", (byte) channelMode.ordinal());
        tag.setInteger("delay", delay);
        tag.setInteger("offset", roundRobinOffset);
    }

    @Override
    public void tick(int channel, IControllerContext context) {
        delay--;
        if (delay <= 0) {
            delay = 200*6;      // Multiply of the different speeds we have
        }
        if (delay % 10 != 0) {
            return;
        }
        int d = delay/10;

        updateCache(channel, context);
        // @todo optimize
        World world = context.getControllerWorld();
        for (Map.Entry<SidedConsumer, FluidConnectorSettings> entry : fluidExtractors.entrySet()) {
            FluidConnectorSettings settings = entry.getValue();
            if (settings.getSpeed() == 0 || d % settings.getSpeed() != 0) {
                continue;
            }

            SidedConsumer consumer = entry.getKey();
            BlockPos extractorPos = getCachedConsumerPos(context, consumer.getConsumerId());
            if (extractorPos != null) {
                EnumFacing side = consumer.getSide();
                BlockPos pos = extractorPos.offset(side);
                if (!WorldTools.chunkLoaded(world, pos)) {
                    continue;
                }

                IFluidHandler handler = resolveFluidHandler(world, consumer, pos, settings.getFacing());
                // @todo report error somewhere?
                if (handler != null) {
                    if (checkRedstone(world, settings, extractorPos)) {
                        continue;
                    }
                    if (!context.matchColor(settings.getColorsMask())) {
                        continue;
                    }

                    FluidStack extractMatcher = settings.getMatcher();

                    int rate = settings.getRate();
                    Integer count = settings.getMinmax();

                    if (extractMatcher != null) {
                        int toextract = limitByMinmax(handler, extractMatcher, count, rate);
                        if (toextract > 0) {
                            transferFluid(context, handler, extractMatcher, toextract);
                        }
                        continue;
                    }

                    // No filter: handler.drain(int) only ever drains the FIRST tank that has fluid (multi-tank
                    // blocks, GT quad pipes...). If no consumer accepts that fluid, the rest were never tried.
                    // Try every distinct drainable fluid, starting at a rotating index so none is starved.
                    List<FluidStack> candidates = collectDrainableFluids(handler);
                    if (candidates.isEmpty()) {
                        // Legacy path: min/max counts every fluid together (null matcher).
                        int toextract = limitByMinmax(handler, null, count, rate);
                        if (toextract > 0) {
                            transferFluid(context, handler, null, toextract);
                        }
                        continue;
                    }
                    int n = candidates.size();
                    int start = Math.floorMod(fluidRotation.getOrDefault(consumer, 0), n);
                    for (int k = 0; k < n; k++) {
                        int idx = (start + k) % n;
                        // Min/max without a filter applies to each fluid separately.
                        int toextract = limitByMinmax(handler, candidates.get(idx), count, rate);
                        if (toextract <= 0) {
                            continue;
                        }
                        if (transferFluid(context, handler, candidates.get(idx), toextract)) {
                            fluidRotation.put(consumer, idx + 1);
                            break;
                        }
                    }
                }
            }
        }

    }

    /** Amount an extractor may take of {@code fluid} (null = all fluids together) so the source keeps {@code minmax}. */
    private int limitByMinmax(IFluidHandler handler, @Nullable FluidStack fluid, @Nullable Integer minmax, int rate) {
        if (minmax == null) {
            return rate;
        }
        int canextract = countFluid(handler, fluid) - minmax;
        return canextract <= 0 ? 0 : Math.min(rate, canextract);
    }

    /**
     * Simulate then perform one transfer from {@code handler} to the consumers.
     * @param matcher fluid to drain, or null to use the legacy {@code drain(int)} path
     * @return true if a destination was found (one operation spent for this extractor), false if nothing could move
     */
    private boolean transferFluid(@Nonnull IControllerContext context, @Nonnull IFluidHandler handler, @Nullable FluidStack matcher, int toextract) {
        List<Pair<SidedConsumer, FluidConnectorSettings>> inserted = new ArrayList<>();
        int remaining;
        do {
            // Imagine the pathological case where we're extracting from a container that works in 13mB
            // increments and inserting into a container that works in 17mB increments. We should end up
            // with toextract = 884 at the end of this loop, given that it started at 1000.
            FluidStack stack = fetchFluid(handler, true, matcher, toextract);
            if (stack == null || stack.amount <= 0) {
                return false;
            }
            toextract = stack.amount;
            inserted.clear();
            remaining = insertFluidSimulate(inserted, context, stack);
            toextract -= remaining;
            if (inserted.isEmpty() || toextract <= 0) {
                return false;
            }
        } while (remaining > 0);
        if (context.checkAndConsumeRF(ConfigSetup.controllerOperationRFT.get())) {
            transferFluidReal(context, inserted, handler, matcher, toextract);
        }
        return true;
    }

    private final List<FluidStack> drainableScratch = new ArrayList<>();

    /** Distinct (fluid + NBT) contents of every tank that reports it can be drained. */
    @Nonnull
    private List<FluidStack> collectDrainableFluids(@Nonnull IFluidHandler handler) {
        // Reused between calls (server thread only); the caller is done with the previous
        // result before asking again. Only used when the extractor has no filter.
        List<FluidStack> result = drainableScratch;
        result.clear();
        IFluidTankProperties[] props = handler.getTankProperties();
        if (props == null) {
            return result;
        }
        for (IFluidTankProperties p : props) {
            if (p == null) {
                continue;
            }
            FluidStack contents = p.getContents();
            if (contents == null || contents.amount <= 0 || !p.canDrain() || !p.canDrainFluidType(contents)) {
                continue;
            }
            boolean dup = false;
            for (FluidStack seen : result) {
                if (seen.isFluidEqual(contents)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                result.add(contents.copy());
            }
        }
        return result;
    }


    @Override
    public void cleanCache() {
        fluidExtractors = null;
        fluidConsumers = null;
        negativeCache.clear();
        handlerCache.clear();
        consumerPosCache.clear();
        fluidRotation.clear();
    }

    private FluidStack fetchFluid(IFluidHandler handler, boolean simulate, @Nullable FluidStack matcher, int rate) {
        return matcher == null ? handler.drain(rate, !simulate) : handler.drain(new FluidStack(matcher, rate), !simulate);
    }

    // Returns what could not be filled
    private int insertFluidSimulate(@Nonnull List<Pair<SidedConsumer, FluidConnectorSettings>> inserted, @Nonnull IControllerContext context, @Nonnull FluidStack stack) {
        FLUID_SIMULATE_CALLS.incrementAndGet();
        World world = context.getControllerWorld();
        if (channelMode == ChannelMode.PRIORITY) {
            roundRobinOffset = 0;       // Always start at 0
        }
        int amount = stack.amount;
        long now = world.getTotalWorldTime();
        NegRow row = null;
        if (NEGATIVE_CACHE) {
            syncLayout();
            row = negativeCache.get(probe.set(stack));
            if (row != null && row.until.length != fluidConsumers.size()) {
                row = null;
            }
        }
        for (int j = 0 ; j < fluidConsumers.size() ; j++) {
            int i = (j + roundRobinOffset)  % fluidConsumers.size();
            Pair<SidedConsumer, FluidConnectorSettings> entry = fluidConsumers.get(i);
            SidedConsumer consumer = entry.getKey();
            FluidConnectorSettings settings = entry.getValue();

            FLUID_CONSUMER_CHECKS.incrementAndGet();
            FluidStack consumerMatcher = settings.getMatcher();
            if (consumerMatcher == null || consumerMatcher.equals(stack)) {
                if (row != null && now < row.until[i] && row.epoch[i] == consumerEpoch[i]) {
                    FLUID_CACHE_SKIPS.incrementAndGet();
                    if (InsertDebugStats.isEnabled()) {
                        BlockPos cp = getCachedConsumerPos(context, consumer.getConsumerId());
                        if (cp != null) {
                            InsertDebugStats.recordFluid(world.provider.getDimension(), cp.offset(consumer.getSide()),
                                    negativeSkipId(consumer), stack, InsertDebugStats.Kind.SKIP_NEGATIVE);
                        }
                    }
                    continue;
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
                    IFluidHandler handler = resolveFluidHandler(world, consumer, pos, settings.getFacing());
                    // @todo report error somewhere?
                    if (handler != null) {
                        int toinsert = Math.min(settings.getRate(), amount);

                        Integer count = settings.getMinmax();
                        if (count != null) {
                            // Without a filter, min/max applies to the fluid being inserted, not to the total.
                            int a = countFluid(handler, consumerMatcher != null ? consumerMatcher : stack);
                            int caninsert = count-a;
                            if (caninsert <= 0) {
                                continue;
                            }
                            toinsert = Math.min(toinsert, caninsert);
                        }

                        FluidStack copy = stack.copy();
                        copy.amount = toinsert;

                        boolean pipe = FluidFilters.isTanklessDestination(handler);
                        int pre = FluidFilters.precheck(handler, copy);
                        int filled;
                        if (pre != FluidFilters.PASS) {
                            (pre == FluidFilters.TYPE_REJECT ? FLUID_TYPE_SKIPS : FLUID_ROOM_SKIPS).incrementAndGet();
                            if (InsertDebugStats.isEnabled()) {
                                InsertDebugStats.recordFluid(world.provider.getDimension(), pos,
                                        pipe ? "fluid_pipe" : "fluid", stack, InsertDebugStats.Kind.SKIP_PRECHECK, handler);
                            }
                            filled = 0;
                        } else {
                            (pipe ? FLUID_PIPE_SIMULATES : FLUID_OTHER_SIMULATES).incrementAndGet();
                            if (InsertDebugStats.isEnabled()) {
                                InsertDebugStats.recordFluid(world.provider.getDimension(), pos,
                                        pipe ? "fluid_pipe" : "fluid", stack, InsertDebugStats.Kind.SIM_OTHER, handler);
                            }
                            filled = handler.fill(copy, false);
                        }
                        if (filled > 0) {
                            FLUID_SIMULATED_FILLS.incrementAndGet();
                            // No rejection of this fluid was live for this consumer (it would
                            // have been skipped); the real fill bumps its epoch.
                            inserted.add(entry);
                            amount -= filled;
                            if (amount <= 0) {
                                return 0;
                            }
                        } else if (NEGATIVE_CACHE) {
                            if (row == null) {
                                if (negativeCache.size() >= 4096) {
                                    negativeCache.clear();
                                }
                                row = new NegRow(fluidConsumers.size());
                                negativeCache.put(probe.frozen(), row);
                            }
                            row.until[i] = now + NEGATIVE_CACHE_TTL;
                            row.epoch[i] = consumerEpoch[i];
                        }
                    }
                }
            }
        }
        return amount;
    }

    private int countFluid(IFluidHandler handler, @Nullable FluidStack matcher) {
        int cnt = 0;
        for (IFluidTankProperties properties : handler.getTankProperties()) {
            if (properties.getContents() != null && (matcher == null || matcher.equals(properties.getContents()))) {
                cnt += properties.getContents().amount;
            }
        }
        return cnt;
    }


    /**
     * Fill (or simulate filling) one consumer with {@code stack}, honouring its filter, rate and
     * min/max. Returns the mB it took. {@code stack} is not modified.
     */
    private int fillInto(@Nonnull IControllerContext context, @Nonnull Pair<SidedConsumer, FluidConnectorSettings> pair,
                         @Nonnull FluidStack stack, boolean simulate) {
        if (stack.amount <= 0) {
            return 0;
        }
        SidedConsumer consumer = pair.getKey();
        FluidConnectorSettings settings = pair.getValue();
        FluidStack consumerMatcher = settings.getMatcher();
        if (consumerMatcher != null && !consumerMatcher.equals(stack)) {
            return 0;
        }
        BlockPos consumerPosition = getCachedConsumerPos(context, consumer.getConsumerId());
        if (consumerPosition == null) {
            return 0;
        }
        BlockPos pos = consumerPosition.offset(consumer.getSide());
        IFluidHandler handler = resolveFluidHandler(context.getControllerWorld(), consumer, pos, settings.getFacing());
        if (handler == null) {
            return 0;
        }
        int toinsert = Math.min(settings.getRate(), stack.amount);
        Integer count = settings.getMinmax();
        if (count != null) {
            // Without a filter, min/max applies to the fluid being inserted, not to the total.
            int a = countFluid(handler, consumerMatcher != null ? consumerMatcher : stack);
            toinsert = Math.min(toinsert, count - a);
        }
        if (toinsert <= 0) {
            return 0;
        }
        FluidStack copy = stack.copy();
        copy.amount = toinsert;
        int filled = handler.fill(copy, !simulate);
        if (filled > 0 && !simulate) {
            FLUID_REAL_FILLS.incrementAndGet();
            consumerFilled(consumer);
            roundRobinOffset = (roundRobinOffset+1) % fluidConsumers.size();
        }
        return Math.max(filled, 0);
    }

    public static final AtomicLong FLUID_RETURNED_TO_SOURCE = new AtomicLong();

    /**
     * The real half of a fluid transfer, one consumer at a time: ask each consumer the
     * simulation picked how much it takes now, drain only that, fill it. Two consumers that lead
     * to the same tank (duplicate routed connectors, two connectors or pipes into one machine)
     * were each promised the same room by the simulation; asking again stops the source from
     * being drained for room that is not there. What a consumer still refuses goes back into the
     * source; only if the source refuses it too is it lost (and reported).
     */
    private void transferFluidReal(@Nonnull IControllerContext context, @Nonnull List<Pair<SidedConsumer, FluidConnectorSettings>> inserted,
                                   @Nonnull IFluidHandler source, @Nullable FluidStack matcher, int amount) {
        for (Pair<SidedConsumer, FluidConnectorSettings> pair : inserted) {
            if (amount <= 0) {
                return;
            }
            FluidStack offer = fetchFluid(source, true, matcher, amount);
            if (offer == null || offer.amount <= 0) {
                return;
            }
            if (matcher == null) {
                // Keep draining the fluid the simulation planned for, not whatever comes first now.
                matcher = offer;
            }
            int fits = fillInto(context, pair, offer, true);
            if (fits <= 0) {
                continue;
            }
            FluidStack taken = fetchFluid(source, false, matcher, fits);
            if (taken == null || taken.amount <= 0) {
                return;
            }
            int placed = fillInto(context, pair, taken, false);
            amount -= placed;
            int left = taken.amount - placed;
            if (left > 0) {
                FluidStack back = taken.copy();
                back.amount = left;
                int returned = source.fill(back, true);
                if (returned >= left) {
                    FLUID_RETURNED_TO_SOURCE.addAndGet(left);
                } else {
                    if (returned > 0) {
                        FLUID_RETURNED_TO_SOURCE.addAndGet(returned);
                    }
                    World world = context.getControllerWorld();
                    List<BlockPos> targets = new ArrayList<>();
                    BlockPos p = getCachedConsumerPos(context, pair.getKey().getConsumerId());
                    if (p != null) {
                        targets.add(p.offset(pair.getKey().getSide()));
                    }
                    TransferAudit.fluidLeftover(world.provider.getDimension(), world.getTotalWorldTime(), taken, left - returned, targets);
                }
            }
        }
    }

    private static boolean containsConsumer(List<Pair<SidedConsumer, FluidConnectorSettings>> list, SidedConsumer key) {
        for (Pair<SidedConsumer, FluidConnectorSettings> p : list) {
            if (p.getKey().equals(key)) {
                return true;
            }
        }
        return false;
    }

    private void updateCache(int channel, IControllerContext context) {
        if (fluidExtractors == null) {
            handlerCache.clear();
            consumerPosCache.clear();
            fluidRotation.clear();
            fluidExtractors = new HashMap<>();
            fluidConsumers = new ArrayList<>();
            Map<SidedConsumer, IConnectorSettings> connectors = context.getConnectors(channel);
            for (Map.Entry<SidedConsumer, IConnectorSettings> entry : connectors.entrySet()) {
                FluidConnectorSettings con = (FluidConnectorSettings) entry.getValue();
                if (con.getFluidMode() == FluidConnectorSettings.FluidMode.EXT) {
                    fluidExtractors.put(entry.getKey(), con);
                } else {
                    fluidConsumers.add(Pair.of(entry.getKey(), con));
                }
            }

            connectors = context.getRoutedConnectors(channel);
            for (Map.Entry<SidedConsumer, IConnectorSettings> entry : connectors.entrySet()) {
                FluidConnectorSettings con = (FluidConnectorSettings) entry.getValue();
                // A router can hand back this controller's own connectors: count each consumer once.
                if (con.getFluidMode() == FluidConnectorSettings.FluidMode.INS && !containsConsumer(fluidConsumers, entry.getKey())) {
                    fluidConsumers.add(Pair.of(entry.getKey(), con));
                }
            }

            fluidConsumers.sort((o1, o2) -> o2.getRight().getPriority().compareTo(o1.getRight().getPriority()));
            consumerEpoch = new int[0];
            syncLayout();
        }
    }

    @Override
    public boolean isEnabled(String tag) {
        return true;
    }

    @Nullable
    @Override
    public IndicatorIcon getIndicatorIcon() {
        return new IndicatorIcon(iconGuiElements, 22, 80, 11, 10);
    }

    @Nullable
    @Override
    public String getIndicator() {
        return null;
    }

    @Override
    public void createGui(IEditorGui gui) {
        gui.nl().choices(TAG_MODE, "Fluid distribution mode", channelMode, ChannelMode.values());
    }

    @Override
    public void update(Map<String, Object> data) {
        channelMode = ChannelMode.valueOf(((String)data.get(TAG_MODE)).toUpperCase());
        negativeCache.clear();
        handlerCache.clear();
        consumerPosCache.clear();
    }

    @Override
    public int getColors() {
        return 0;
    }

    @Nullable
    private BlockPos getCachedConsumerPos(IControllerContext context, mcjty.xnet.api.keys.ConsumerId consumerId) {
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
    private IFluidHandler resolveFluidHandler(World world, SidedConsumer consumer, BlockPos targetPos, EnumFacing facing) {
        long now = world.getTotalWorldTime();
        CachedFluidHandler cached = handlerCache.get(consumer);
        if (cached != null && cached.side == facing && cached.world == world) {
            if (cached.checkedTick == now) {
                // Already validated this tick (simulate, real fill and extract share it).
                FLUID_HANDLER_CACHE_HITS.incrementAndGet();
                return cached.handler;
            }
            if (cached.handler != null
                    && mcjty.xnet.apiimpl.items.inventory.TickClock.isLive(now, cached.expires, HANDLER_CACHE_TTL)
                    && cached.te != null && !cached.te.isInvalid() && cached.te.getWorld() == world) {
                cached.checkedTick = now;
                FLUID_HANDLER_CACHE_HITS.incrementAndGet();
                return cached.handler;
            }
            if (cached.handler == null
                    && mcjty.xnet.apiimpl.items.inventory.TickClock.isLive(now, cached.expires, NULL_HANDLER_TTL)) {
                // No handler there a moment ago: do not ask the world again on every call.
                cached.checkedTick = now;
                FLUID_HANDLER_CACHE_HITS.incrementAndGet();
                return null;
            }
        }
        FLUID_HANDLER_CACHE_MISSES.incrementAndGet();
        TileEntity te = world.getTileEntity(targetPos);
        IFluidHandler handler = te == null || te.isInvalid() ? null : getFluidHandlerAt(te, facing);
        CachedFluidHandler fresh = handler != null
                ? new CachedFluidHandler(world, te, handler, facing, now + HANDLER_CACHE_TTL)
                : new CachedFluidHandler(world, null, null, facing, now + NULL_HANDLER_TTL);
        fresh.checkedTick = now;
        handlerCache.put(consumer, fresh);
        return handler;
    }

    /** Stats id of a consumer's last resolved handler, for negative-cache skips (stats only). */
    @Nullable
    private String negativeSkipId(SidedConsumer consumer) {
        CachedFluidHandler c = handlerCache.get(consumer);
        if (c == null || c.handler == null) {
            return null;
        }
        return FluidFilters.isTanklessDestination(c.handler) ? "fluid_pipe" : "fluid";
    }

    /** Ticks a "no fluid handler at this side" answer is kept (a block placed there shows up within 1 s). */
    private static final long NULL_HANDLER_TTL = 20;

    private static final class CachedFluidHandler {
        private final World world;
        @Nullable private final TileEntity te;
        @Nullable private final IFluidHandler handler;
        private final EnumFacing side;
        private final long expires;
        private long checkedTick = Long.MIN_VALUE;

        private CachedFluidHandler(World world, @Nullable TileEntity te, @Nullable IFluidHandler handler,
                                   EnumFacing side, long expires) {
            this.world = world;
            this.te = te;
            this.handler = handler;
            this.side = side;
            this.expires = expires;
        }
    }

    @Nullable
    public static IFluidHandler getFluidHandlerAt(@Nullable TileEntity te, EnumFacing intSide) {
        if (te != null && te.hasCapability(CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY, intSide)) {
            IFluidHandler handler = te.getCapability(CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY, intSide);
            if (handler != null) {
                // GT machines expose the raw tank from getCapability; a cover (e.g. a FILTERED fluid
                // regulator) only applies through getCoverCapability. Prefer the cover-aware handler so
                // XNet does not bypass the cover's filter/import-export restrictions.
                IFluidHandler covered = CoverCapabilityCompat.getCoverCapability(
                        te, CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY, intSide);
                return covered != null ? covered : handler;
            }
        }
        return null;
    }

    private static final class FluidKey {
        // Mutable only for the lookup probe (set()); keys stored in the map are frozen().
        private Fluid fluid;
        private NBTTagCompound tag;
        private int hash;

        private FluidKey() {
        }

        private FluidKey set(FluidStack stack) {
            this.fluid = stack.getFluid();
            this.tag = stack.tag;
            this.hash = 31 * (fluid == null ? 0 : fluid.hashCode()) + (tag == null ? 0 : tag.hashCode());
            return this;
        }

        private FluidKey frozen() {
            FluidKey k = new FluidKey();
            k.fluid = fluid;
            k.tag = tag == null ? null : tag.copy();
            k.hash = hash;
            return k;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FluidKey)) return false;
            FluidKey other = (FluidKey) o;
            if (hash != other.hash || fluid != other.fluid) return false;
            return tag == null ? other.tag == null : tag.equals(other.tag);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
