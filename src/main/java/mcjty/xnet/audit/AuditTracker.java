package mcjty.xnet.audit;

import mcjty.xnet.apiimpl.items.inventory.FluidFilters;
import net.minecraft.block.Block;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.IFluidTankProperties;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.IItemHandler;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.annotation.Nullable;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Conservation audit for a closed test rig: every item and every mB of fluid inside a box is
 * counted at a fixed interval and compared with the count taken at start. A rig with a fixed
 * amount of material moving in a loop must always give the same totals; any difference is a
 * void (negative) or a dupe (positive).
 * <p>
 * Counted: every tile entity in the box (its item handler and fluid handler) and the item
 * entities lying in the box. Sampling happens at the end of the server tick, after every
 * controller has finished its transfers, so an XNet transfer is never seen half done.
 * <p>
 * Off by default: the tick listener is only registered while an audit runs.
 */
public final class AuditTracker {

    private static final Logger LOG = LogManager.getLogger("xnet-audit");
    private static final AuditTracker INSTANCE = new AuditTracker();

    // Area
    private int dimension;
    @Nullable private BlockPos min;
    @Nullable private BlockPos max;

    // Run state
    private boolean running;
    private int interval = 20;
    private int tickCounter;
    private long samples;
    private long badSamples;
    private long skippedSamples;
    private long startedAtWorldTime;
    private final List<BlockPos> sources = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private Map<String, Long> baseline = new TreeMap<>();
    private Map<String, Long> lastDelta = new TreeMap<>();
    private final Map<String, Long> minDelta = new TreeMap<>();
    private final Map<String, Long> maxDelta = new TreeMap<>();
    @Nullable private String firstBad;
    @Nullable private UUID owner;
    @Nullable private PrintWriter out;
    @Nullable private File outFile;

    private AuditTracker() {
    }

    public static AuditTracker get() {
        return INSTANCE;
    }

    public boolean isRunning() {
        return running;
    }

    public void setArea(int dimension, BlockPos a, BlockPos b) {
        this.dimension = dimension;
        this.min = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
        this.max = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
    }

    @Nullable
    public String areaString() {
        return min == null || max == null ? null : "dim " + dimension + " " + fmt(min) + " .. " + fmt(max);
    }

    // ---------------------------------------------------------------- start / stop

    /** @return error message, or null when started */
    @Nullable
    public String start(int interval, @Nullable UUID owner) {
        if (min == null || max == null) {
            return "No area: /xnetaudit area <x1> <y1> <z1> <x2> <y2> <z2>";
        }
        World world = DimensionManager.getWorld(dimension);
        if (world == null) {
            return "Dimension " + dimension + " is not loaded";
        }
        if (!areaLoaded(world)) {
            return "Part of the area is not loaded: stand next to it (or chunk-load it) and try again";
        }
        stopInternal(false);
        this.interval = Math.max(1, interval);
        this.owner = owner;
        TransferAudit.reset();
        collectSources(world);
        Map<String, Long> totals = count(world);
        if (totals == null) {
            return "Could not count the area";
        }
        baseline = totals;
        lastDelta = new TreeMap<>();
        minDelta.clear();
        maxDelta.clear();
        samples = 0;
        badSamples = 0;
        skippedSamples = 0;
        firstBad = null;
        tickCounter = 0;
        startedAtWorldTime = world.getTotalWorldTime();
        openLog();
        log("# XNet conservation audit, area " + areaString() + ", every " + this.interval + " ticks");
        log("# inventories counted: " + sources.size());
        for (String w : warnings) {
            log("# WARNING " + w);
        }
        log("# baseline (key = total)");
        for (Map.Entry<String, Long> e : baseline.entrySet()) {
            log("B " + e.getKey() + " = " + e.getValue());
        }
        log("# lines: S <tick> ok | S <tick> BAD <key> <delta> ... | T <tripwire line>");
        running = true;
        MinecraftForge.EVENT_BUS.register(this);
        LOG.info("Audit started: " + areaString() + ", " + sources.size() + " inventories, " + baseline.size() + " item/fluid kinds, log " + outFile);
        return null;
    }

    public void stop() {
        stopInternal(true);
    }

    private void stopInternal(boolean writeSummary) {
        if (running) {
            MinecraftForge.EVENT_BUS.unregister(this);
            running = false;
            if (writeSummary) {
                for (String line : report()) {
                    log("# " + line);
                }
            }
        }
        if (out != null) {
            out.close();
            out = null;
        }
    }

    /** Take the current totals as the new baseline (after adding or removing material on purpose). */
    @Nullable
    public String rebase() {
        if (!running) {
            return "Not running";
        }
        World world = DimensionManager.getWorld(dimension);
        if (world == null || !areaLoaded(world)) {
            return "Area not loaded";
        }
        collectSources(world);
        Map<String, Long> totals = count(world);
        if (totals == null) {
            return "Could not count the area";
        }
        baseline = totals;
        lastDelta = new TreeMap<>();
        log("# REBASE at tick " + (world.getTotalWorldTime() - startedAtWorldTime) + ", " + sources.size() + " inventories");
        for (Map.Entry<String, Long> e : baseline.entrySet()) {
            log("B " + e.getKey() + " = " + e.getValue());
        }
        return null;
    }

    // ---------------------------------------------------------------- sampling

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !running) {
            return;
        }
        if (++tickCounter < interval) {
            return;
        }
        tickCounter = 0;
        World world = DimensionManager.getWorld(dimension);
        if (world == null || !areaLoaded(world)) {
            skippedSamples++;
            return;
        }
        Map<String, Long> totals = count(world);
        if (totals == null) {
            skippedSamples++;
            return;
        }
        samples++;
        long tick = world.getTotalWorldTime() - startedAtWorldTime;
        Map<String, Long> delta = new TreeMap<>();
        Set<String> keys = new TreeSet<>(baseline.keySet());
        keys.addAll(totals.keySet());
        for (String k : keys) {
            long d = totals.getOrDefault(k, 0L) - baseline.getOrDefault(k, 0L);
            if (d != 0) {
                delta.put(k, d);
                minDelta.merge(k, d, Long::min);
                maxDelta.merge(k, d, Long::max);
            }
        }
        if (delta.isEmpty()) {
            if (!lastDelta.isEmpty()) {
                log("S " + tick + " ok (back to baseline)");
                tell(TextFormatting.GREEN + "[XNet audit] t=" + tick + " totals back to baseline");
            } else if (samples % 60 == 0) {
                log("S " + tick + " ok");
            }
        } else {
            badSamples++;
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Long> e : delta.entrySet()) {
                sb.append(' ').append(e.getKey()).append(' ').append(e.getValue() > 0 ? "+" : "").append(e.getValue());
            }
            String line = "S " + tick + " BAD" + sb;
            log(line);
            if (!delta.equals(lastDelta)) {
                if (firstBad == null) {
                    firstBad = "t=" + tick + sb;
                }
                LOG.warn("Audit mismatch " + line);
                tell(TextFormatting.RED + "[XNet audit] t=" + tick + sb);
            }
        }
        lastDelta = delta;
    }

    static void onTripwire(String line) {
        AuditTracker t = INSTANCE;
        if (t.running) {
            t.log("T " + line);
            t.tell(TextFormatting.RED + "[XNet tripwire] " + line);
        }
    }

    // ---------------------------------------------------------------- counting

    private boolean areaLoaded(World world) {
        if (min == null || max == null) {
            return false;
        }
        for (int cx = min.getX() >> 4; cx <= max.getX() >> 4; cx++) {
            for (int cz = min.getZ() >> 4; cz <= max.getZ() >> 4; cz++) {
                if (!world.isBlockLoaded(new BlockPos(cx << 4, 64, cz << 4))) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean inside(BlockPos p) {
        return min != null && max != null
                && p.getX() >= min.getX() && p.getX() <= max.getX()
                && p.getY() >= min.getY() && p.getY() <= max.getY()
                && p.getZ() >= min.getZ() && p.getZ() <= max.getZ();
    }

    private void collectSources(World world) {
        sources.clear();
        warnings.clear();
        for (int cx = min.getX() >> 4; cx <= max.getX() >> 4; cx++) {
            for (int cz = min.getZ() >> 4; cz <= max.getZ() >> 4; cz++) {
                Chunk chunk = world.getChunk(new BlockPos(cx << 4, 0, cz << 4));
                for (BlockPos p : chunk.getTileEntityMap().keySet()) {
                    if (inside(p)) {
                        sources.add(p.toImmutable());
                    }
                }
            }
        }
        sources.sort(Comparator.comparingInt(BlockPos::getY).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ));
        for (BlockPos p : sources) {
            String id = blockId(world, p);
            if (id.startsWith("storagedrawers:") && (id.contains("comp") || id.contains("controller"))) {
                warnings.add(id + " at " + fmt(p) + " is not counted (compacting drawers and drawer controllers"
                        + " show the same items more than once); keep them out of the rig");
            }
        }
    }

    private static String blockId(World world, BlockPos p) {
        Block b = world.getBlockState(p).getBlock();
        ResourceLocation rl = b.getRegistryName();
        return rl == null ? "?" : rl.toString();
    }

    /** Totals by key for the whole area, or null if something is not readable right now. */
    @Nullable
    private Map<String, Long> count(World world) {
        Map<String, Long> totals = new TreeMap<>();
        for (BlockPos p : sources) {
            if (!countBlock(world, p, totals, null)) {
                return null;
            }
        }
        AxisAlignedBB box = new AxisAlignedBB(min, max.add(1, 1, 1));
        for (EntityItem ei : world.getEntitiesWithinAABB(EntityItem.class, box)) {
            addItem(totals, ei.getItem());
        }
        return totals;
    }

    /**
     * Adds what one block holds. Returns false only if a tile entity that was there at start
     * disappeared (rig broken or chunk reloaded): such a sample is skipped.
     */
    private boolean countBlock(World world, BlockPos p, Map<String, Long> totals, @Nullable List<String> detail) {
        TileEntity te = world.getTileEntity(p);
        if (te == null || te.isInvalid()) {
            return detail != null;
        }
        String id = blockId(world, p);
        if (id.startsWith("storagedrawers:") && (id.contains("comp") || id.contains("controller"))) {
            return true;
        }
        Map<String, Long> mine = detail != null ? new TreeMap<String, Long>() : totals;
        if (te instanceof IInventory && !id.startsWith("storagedrawers:")) {
            // Vanilla-style inventories: read this block's own slots. Their capability is per side
            // (furnace) or spans the double chest, which would miss or double count.
            IInventory inv = (IInventory) te;
            for (int i = 0; i < inv.getSizeInventory(); i++) {
                addItem(mine, inv.getStackInSlot(i));
            }
        } else {
            IItemHandler items = capability(te, CapabilityItemHandler.ITEM_HANDLER_CAPABILITY);
            if (items != null) {
                for (int i = 0; i < items.getSlots(); i++) {
                    addItem(mine, items.getStackInSlot(i));
                }
            }
        }
        IFluidHandler fluids = capability(te, CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY);
        // SuSy tankless pipes hold nothing; what they report belongs to the tanks at their ends.
        if (fluids != null && !FluidFilters.isTanklessPipe(fluids)) {
            IFluidTankProperties[] props = fluids.getTankProperties();
            if (props != null) {
                for (IFluidTankProperties prop : props) {
                    if (prop != null) {
                        addFluid(mine, prop.getContents());
                    }
                }
            }
        }
        if (detail != null) {
            if (!mine.isEmpty()) {
                detail.add(fmt(p) + " " + id + ": " + mine);
            }
        }
        return true;
    }

    /** The side-less handler if there is one, else the first side that has one. */
    @Nullable
    private static <T> T capability(TileEntity te, net.minecraftforge.common.capabilities.Capability<T> cap) {
        try {
            if (te.hasCapability(cap, null)) {
                T h = te.getCapability(cap, null);
                if (h != null) {
                    return h;
                }
            }
            for (EnumFacing f : EnumFacing.VALUES) {
                if (te.hasCapability(cap, f)) {
                    T h = te.getCapability(cap, f);
                    if (h != null) {
                        return h;
                    }
                }
            }
        } catch (RuntimeException e) {
            // Some tile entities throw for a null side; treat as no handler.
        }
        return null;
    }

    private static void addItem(Map<String, Long> totals, ItemStack s) {
        if (s == null || s.isEmpty()) {
            return;
        }
        ResourceLocation rl = s.getItem().getRegistryName();
        String key = "item:" + rl + ":" + s.getMetadata() + (s.hasTagCompound() ? "#" + Integer.toHexString(s.getTagCompound().hashCode()) : "");
        totals.merge(key, (long) s.getCount(), Long::sum);
    }

    private static void addFluid(Map<String, Long> totals, @Nullable FluidStack f) {
        if (f == null || f.amount <= 0 || f.getFluid() == null) {
            return;
        }
        String key = "fluid:" + f.getFluid().getName() + (f.tag != null ? "#" + Integer.toHexString(f.tag.hashCode()) : "");
        totals.merge(key, (long) f.amount, Long::sum);
    }

    // ---------------------------------------------------------------- output

    public List<String> report() {
        List<String> r = new ArrayList<>();
        r.add((running ? "RUNNING" : "stopped") + ", area " + areaString() + ", every " + interval + " ticks, "
                + sources.size() + " inventories");
        r.add("samples " + samples + ", with mismatch " + badSamples + ", skipped (area unloaded/broken) " + skippedSamples);
        r.add(TransferAudit.summary());
        if (firstBad != null) {
            r.add("first mismatch: " + firstBad);
        }
        if (!lastDelta.isEmpty()) {
            r.add("current difference: " + lastDelta);
        }
        Set<String> keys = new TreeSet<>(minDelta.keySet());
        keys.addAll(maxDelta.keySet());
        for (String k : keys) {
            r.add("  " + k + " baseline " + baseline.getOrDefault(k, 0L) + ", worst -" + Math.abs(Math.min(0, minDelta.getOrDefault(k, 0L)))
                    + " / +" + Math.max(0, maxDelta.getOrDefault(k, 0L)));
        }
        if (badSamples == 0 && samples > 0 && TransferAudit.ITEM_LEFTOVER_EVENTS.get() == 0 && TransferAudit.FLUID_LEFTOVER_EVENTS.get() == 0) {
            r.add("RESULT: no void or dupe seen so far");
        }
        for (String w : warnings) {
            r.add("WARNING " + w);
        }
        if (outFile != null) {
            r.add("log: " + outFile.getPath());
        }
        return r;
    }

    public List<String> baselineLines() {
        List<String> r = new ArrayList<>();
        for (Map.Entry<String, Long> e : baseline.entrySet()) {
            r.add(e.getKey() + " = " + e.getValue());
        }
        return r;
    }

    /** What each block in the area holds right now (to check the audit reads them right). */
    public List<String> listBlocks() {
        List<String> r = new ArrayList<>();
        World world = min == null ? null : DimensionManager.getWorld(dimension);
        if (world == null || !areaLoaded(world)) {
            r.add("Area not set or not loaded");
            return r;
        }
        if (!running) {
            collectSources(world);
        }
        for (BlockPos p : sources) {
            countBlock(world, p, null, r);
        }
        AxisAlignedBB box = new AxisAlignedBB(min, max.add(1, 1, 1));
        for (EntityItem ei : world.getEntitiesWithinAABB(EntityItem.class, box)) {
            r.add("dropped item at " + fmt(ei.getPosition()) + ": " + ei.getItem());
        }
        r.add(sources.size() + " tile entities in the area");
        return r;
    }

    private void openLog() {
        try {
            File dir = new File("xnet-audit");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return;
            }
            outFile = new File(dir, "audit-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()) + ".log");
            out = new PrintWriter(new FileWriter(outFile), true);
        } catch (IOException e) {
            LOG.warn("Could not open audit log", e);
            out = null;
            outFile = null;
        }
    }

    private void log(String line) {
        if (out != null) {
            out.println(line);
        }
    }

    private void tell(String msg) {
        if (owner == null) {
            return;
        }
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) {
            return;
        }
        EntityPlayerMP player = server.getPlayerList().getPlayerByUUID(owner);
        if (player != null) {
            player.sendMessage(new TextComponentString(msg));
        }
    }

    private static String fmt(BlockPos p) {
        return p.getX() + "," + p.getY() + "," + p.getZ();
    }
}
