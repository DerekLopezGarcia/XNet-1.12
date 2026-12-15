package mcjty.xnet.audit;

import net.minecraft.item.ItemStack;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fluids.FluidStack;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Always-on tripwire for the second half of every XNet transfer.
 * <p>
 * XNet first simulates an insert into the consumers, then extracts exactly what the simulation
 * accepted and inserts it for real into the same consumers. If the real insert takes less than
 * the simulation promised, the rest has already left the source and nothing puts it back: it is
 * voided. This class counts and logs every such case. It is only called on that rare path, so it
 * costs nothing on a healthy network.
 */
public final class TransferAudit {

    private static final Logger LOG = LogManager.getLogger("xnet-audit");

    public static final AtomicLong ITEM_LEFTOVER_EVENTS = new AtomicLong();
    public static final AtomicLong ITEM_LEFTOVER_COUNT = new AtomicLong();
    public static final AtomicLong FLUID_LEFTOVER_EVENTS = new AtomicLong();
    public static final AtomicLong FLUID_LEFTOVER_MB = new AtomicLong();

    private static final int MAX_LOG_LINES_PER_MINUTE = 20;
    private static long logWindowStart = 0;
    private static int logLinesInWindow = 0;

    private static final int MAX_RECENT = 20;
    private static final List<String> RECENT = new ArrayList<>();

    private TransferAudit() {
    }

    /** The real item insert could not place {@code leftover} items that the simulation accepted. */
    public static void itemLeftover(int dimension, long worldTime, ItemStack stack, int leftover, List<BlockPos> targets) {
        ITEM_LEFTOVER_EVENTS.incrementAndGet();
        ITEM_LEFTOVER_COUNT.addAndGet(leftover);
        String what = leftover + "x " + stack.getItem().getRegistryName() + ":" + stack.getMetadata()
                + (stack.hasTagCompound() ? " (nbt)" : "");
        report("ITEM VOID: " + what + " dim " + dimension + " t=" + worldTime + " targets " + targets);
    }

    /** The real fluid fill could not place {@code leftover} mB that the simulation accepted. */
    public static void fluidLeftover(int dimension, long worldTime, FluidStack stack, int leftover, List<BlockPos> targets) {
        FLUID_LEFTOVER_EVENTS.incrementAndGet();
        FLUID_LEFTOVER_MB.addAndGet(leftover);
        String what = leftover + " mB " + stack.getFluid().getName() + (stack.tag != null ? " (nbt)" : "");
        report("FLUID VOID: " + what + " dim " + dimension + " t=" + worldTime + " targets " + targets);
    }

    private static synchronized void report(String line) {
        if (RECENT.size() >= MAX_RECENT) {
            RECENT.remove(0);
        }
        RECENT.add(line);
        AuditTracker.onTripwire(line);
        long now = System.currentTimeMillis();
        if (now - logWindowStart > 60_000L) {
            if (logLinesInWindow > MAX_LOG_LINES_PER_MINUTE) {
                LOG.warn("(" + (logLinesInWindow - MAX_LOG_LINES_PER_MINUTE) + " more void lines were not logged in the last minute)");
            }
            logWindowStart = now;
            logLinesInWindow = 0;
        }
        logLinesInWindow++;
        if (logLinesInWindow <= MAX_LOG_LINES_PER_MINUTE) {
            LOG.warn(line);
        }
    }

    public static synchronized List<String> recent() {
        return new ArrayList<>(RECENT);
    }

    public static String summary() {
        return "tripwire: item voids " + ITEM_LEFTOVER_EVENTS.get() + " events / " + ITEM_LEFTOVER_COUNT.get()
                + " items, fluid voids " + FLUID_LEFTOVER_EVENTS.get() + " events / " + FLUID_LEFTOVER_MB.get() + " mB"
                + "; put back into the source: " + mcjty.xnet.apiimpl.items.ItemChannelSettings.RETURNED_TO_SOURCE.get()
                + " items, " + mcjty.xnet.apiimpl.fluids.FluidChannelSettings.FLUID_RETURNED_TO_SOURCE.get() + " mB";
    }

    public static synchronized void reset() {
        ITEM_LEFTOVER_EVENTS.set(0);
        ITEM_LEFTOVER_COUNT.set(0);
        FLUID_LEFTOVER_EVENTS.set(0);
        FLUID_LEFTOVER_MB.set(0);
        RECENT.clear();
        mcjty.xnet.apiimpl.items.ItemChannelSettings.RETURNED_TO_SOURCE.set(0);
        mcjty.xnet.apiimpl.fluids.FluidChannelSettings.FLUID_RETURNED_TO_SOURCE.set(0);
    }
}
