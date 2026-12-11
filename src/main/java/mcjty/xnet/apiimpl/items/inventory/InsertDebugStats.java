package mcjty.xnet.apiimpl.items.inventory;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Optional per-destination / per-item counters for XNet item inserts: which destinations
 * (GT pipes, drawers, other inventories) get simulated inserts that do NOT skip, which items
 * they are, and how many were skipped by the caches.
 *
 * Off by default. When off, the only cost on the hot path is one read of {@link #enabled}.
 * Turn it on with -Dxnet.cacheDebug=true or at run time with {@link #setEnabled} (the
 * Groovy command /xnetpipestats start). Keys are (dimension, BlockPos.toLong()) and
 * (Item, meta, NBT hash); text is only built by {@link #dump}.
 *
 * Server thread only (XNet ticks and commands both run there).
 */
public final class InsertDebugStats {

    /** Read on every simulated insert; volatile so a command can flip it at run time. */
    public static volatile boolean enabled = Boolean.getBoolean("xnet.cacheDebug");

    public enum Kind {
        /** Skipped by the channel's negative cache (consumer + item rejected recently). */
        SKIP_NEGATIVE,
        /** Skipped by the destination handler's canAccept() pre-check. */
        SKIP_PRECHECK,
        /** Simulated insert into a GT pipe that went through GT's own ItemNetHandler code. */
        SIM_GT_NATIVE,
        /** Simulated insert into a GT pipe handled by XNet's route table. */
        SIM_ROUTE_TABLE,
        /** Simulated insert into any other destination. */
        SIM_OTHER
    }

    private static final int KINDS = Kind.values().length;
    private static final int MAX_DESTINATIONS = 4096;
    /** Items tracked per destination from skip events alone (-Dxnet.statsItemsPerDest). */
    private static final int MAX_ITEMS_PER_DESTINATION = Integer.getInteger("xnet.statsItemsPerDest", 256);
    /**
     * Items whose first event is a simulation are tracked up to this larger cap, so the items
     * that actually cost a simulation are never hidden behind hundreds of skipped ones.
     */
    private static final int MAX_SIM_ITEMS_PER_DESTINATION =
            Math.max(MAX_ITEMS_PER_DESTINATION, Integer.getInteger("xnet.statsSimItemsPerDest", 4096));

    private static final Int2ObjectOpenHashMap<Long2ObjectOpenHashMap<Dest>> BY_DIM = new Int2ObjectOpenHashMap<>();
    private static int destinations = 0;
    private static long startedAt = System.currentTimeMillis();
    private static long dropped = 0;

    private InsertDebugStats() {
    }

    private static final class Dest {
        final int dim;
        final long pos;
        String handlerId;
        final long[] counts = new long[KINDS];
        final Map<ItemKey, long[]> items = new HashMap<>();
        /** Simulations of items that hit the per-destination cap and are not listed. */
        long untrackedSims;
        /** Last fluid handler seen here (fluid destinations only), to describe pipe routes in dumps. */
        java.lang.ref.WeakReference<net.minecraftforge.fluids.capability.IFluidHandler> fluidHandler;

        Dest(int dim, long pos) {
            this.dim = dim;
            this.pos = pos;
        }

        long noSkip() {
            return counts[Kind.SIM_GT_NATIVE.ordinal()] + counts[Kind.SIM_ROUTE_TABLE.ordinal()]
                    + counts[Kind.SIM_OTHER.ordinal()];
        }

        long skips() {
            return counts[Kind.SKIP_NEGATIVE.ordinal()] + counts[Kind.SKIP_PRECHECK.ordinal()];
        }
    }

    private static final class ItemKey {
        /** An Item, or a Fluid for fluid channel events. */
        final Object item;
        final int meta;
        final int nbtHash;

        ItemKey(ItemStack stack) {
            this.item = stack.getItem();
            this.meta = stack.getMetadata();
            NBTTagCompound tag = stack.getTagCompound();
            this.nbtHash = tag == null ? 0 : tag.hashCode();
        }

        ItemKey(net.minecraftforge.fluids.FluidStack fluid) {
            this.item = fluid.getFluid();
            this.meta = 0;
            this.nbtHash = fluid.tag == null ? 0 : fluid.tag.hashCode();
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof ItemKey)) {
                return false;
            }
            ItemKey k = (ItemKey) o;
            return item == k.item && meta == k.meta && nbtHash == k.nbtHash;
        }

        @Override
        public int hashCode() {
            return (System.identityHashCode(item) * 31 + meta) * 31 + nbtHash;
        }

        String name() {
            String s = item instanceof Item ? ((Item) item).getRegistryName() + ":" + meta
                    : item instanceof net.minecraftforge.fluids.Fluid
                    ? "fluid:" + ((net.minecraftforge.fluids.Fluid) item).getName() : String.valueOf(item);
            return nbtHash == 0 ? s : s + " nbt#" + Integer.toHexString(nbtHash);
        }
    }

    /** Record one event. Callers check {@link #enabled} first so the off path stays one read. */
    public static void record(int dim, BlockPos pos, String handlerId, ItemStack stack, Kind kind) {
        if (!enabled || pos == null || stack.isEmpty()) {
            return;
        }
        record(dim, pos, handlerId, new ItemKey(stack), kind);
    }

    /**
     * Record one fluid channel event against the consumer's destination block. Handler ids:
     * "fluid_pipe" (SuSy tankless pipe), "fluid" (anything else). SIM_OTHER = a simulated fill
     * that really ran, SKIP_NEGATIVE / SKIP_PRECHECK = avoided by the negative cache / the
     * type or room pre-check.
     */
    public static void recordFluid(int dim, BlockPos pos, String handlerId,
                                   @javax.annotation.Nullable net.minecraftforge.fluids.FluidStack fluid, Kind kind) {
        if (!enabled || pos == null || fluid == null || fluid.getFluid() == null) {
            return;
        }
        record(dim, pos, handlerId, new ItemKey(fluid), kind);
    }

    /** As above, also remembering the destination handler so a dump can list a pipe's routes. */
    public static void recordFluid(int dim, BlockPos pos, String handlerId,
                                   @javax.annotation.Nullable net.minecraftforge.fluids.FluidStack fluid, Kind kind,
                                   @javax.annotation.Nullable net.minecraftforge.fluids.capability.IFluidHandler handler) {
        recordFluid(dim, pos, handlerId, fluid, kind);
        if (!enabled || pos == null || handler == null) {
            return;
        }
        Long2ObjectOpenHashMap<Dest> byPos = BY_DIM.get(dim);
        Dest dest = byPos == null ? null : byPos.get(pos.toLong());
        if (dest != null && (dest.fluidHandler == null || dest.fluidHandler.get() != handler)) {
            dest.fluidHandler = new java.lang.ref.WeakReference<>(handler);
        }
    }

    private static void record(int dim, BlockPos pos, String handlerId, ItemKey itemKey, Kind kind) {
        Long2ObjectOpenHashMap<Dest> byPos = BY_DIM.get(dim);
        if (byPos == null) {
            byPos = new Long2ObjectOpenHashMap<>();
            BY_DIM.put(dim, byPos);
        }
        long key = pos.toLong();
        Dest dest = byPos.get(key);
        if (dest == null) {
            if (destinations >= MAX_DESTINATIONS) {
                dropped++;
                return;
            }
            dest = new Dest(dim, key);
            byPos.put(key, dest);
            destinations++;
        }
        if (handlerId != null) {
            dest.handlerId = handlerId;
        }
        dest.counts[kind.ordinal()]++;
        long[] perItem = dest.items.get(itemKey);
        if (perItem == null) {
            boolean sim = kind == Kind.SIM_GT_NATIVE || kind == Kind.SIM_ROUTE_TABLE || kind == Kind.SIM_OTHER;
            if (dest.items.size() >= (sim ? MAX_SIM_ITEMS_PER_DESTINATION : MAX_ITEMS_PER_DESTINATION)) {
                dropped++;
                if (sim) {
                    dest.untrackedSims++;
                }
                return;
            }
            perItem = new long[KINDS];
            dest.items.put(itemKey, perItem);
        }
        perItem[kind.ordinal()]++;
    }

    public static void setEnabled(boolean on) {
        enabled = on;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void reset() {
        BY_DIM.clear();
        destinations = 0;
        dropped = 0;
        startedAt = System.currentTimeMillis();
    }

    /**
     * Text report: the top {@code topDestinations} destinations by simulated inserts that did
     * not skip, each with its top {@code topItems} items.
     *
     * @param handlerFilter only destinations of this handler id ("gregtech_pipe",
     *                      "storagedrawers", "generic"), or null/"all" for every one
     */
    public static List<String> dump(int topDestinations, int topItems, String handlerFilter) {
        boolean all = handlerFilter == null || handlerFilter.isEmpty() || "all".equalsIgnoreCase(handlerFilter);
        List<Dest> list = new ArrayList<>();
        long[] totals = new long[KINDS];
        for (Long2ObjectOpenHashMap<Dest> byPos : BY_DIM.values()) {
            for (Long2ObjectMap.Entry<Dest> e : byPos.long2ObjectEntrySet()) {
                Dest d = e.getValue();
                if (!all && !handlerFilter.equals(d.handlerId)) {
                    continue;
                }
                list.add(d);
                for (int i = 0; i < KINDS; i++) {
                    totals[i] += d.counts[i];
                }
            }
        }
        list.sort((a, b) -> Long.compare(b.noSkip(), a.noSkip()));

        List<String> out = new ArrayList<>();
        long seconds = Math.max(1, (System.currentTimeMillis() - startedAt) / 1000);
        out.add("XNet insert stats (" + (enabled ? "ON" : "OFF") + ", " + seconds + " s, filter="
                + (all ? "all" : handlerFilter) + ", destinations=" + list.size()
                + (dropped > 0 ? ", dropped=" + dropped : "") + ")");
        out.add("TOTAL " + format(totals));
        int n = 0;
        for (Dest d : list) {
            if (n++ >= topDestinations) {
                break;
            }
            BlockPos p = BlockPos.fromLong(d.pos);
            out.add("#" + n + " dim " + d.dim + " (" + p.getX() + "," + p.getY() + "," + p.getZ() + ") "
                    + d.handlerId + ": " + format(d.counts)
                    + (d.untrackedSims > 0 ? " untrackedSims=" + d.untrackedSims : ""));
            net.minecraftforge.fluids.capability.IFluidHandler fh = d.fluidHandler == null ? null : d.fluidHandler.get();
            if (fh != null && FluidFilters.isTanklessDestination(fh)) {
                out.add("    routes: " + TanklessRouteTable.describe(FluidFilters.peel(fh)));
            }
            List<Map.Entry<ItemKey, long[]>> items = new ArrayList<>(d.items.entrySet());
            items.sort((a, b) -> Long.compare(noSkip(b.getValue()), noSkip(a.getValue())));
            int m = 0;
            for (Map.Entry<ItemKey, long[]> it : items) {
                if (m++ >= topItems) {
                    out.add("    ... " + (items.size() - topItems) + " more items");
                    break;
                }
                out.add("    " + it.getKey().name() + ": " + format(it.getValue()));
            }
        }
        return out;
    }

    private static long noSkip(long[] c) {
        return c[Kind.SIM_GT_NATIVE.ordinal()] + c[Kind.SIM_ROUTE_TABLE.ordinal()] + c[Kind.SIM_OTHER.ordinal()];
    }

    private static String format(long[] c) {
        long skipNeg = c[Kind.SKIP_NEGATIVE.ordinal()];
        long skipPre = c[Kind.SKIP_PRECHECK.ordinal()];
        long gt = c[Kind.SIM_GT_NATIVE.ordinal()];
        long table = c[Kind.SIM_ROUTE_TABLE.ordinal()];
        long other = c[Kind.SIM_OTHER.ordinal()];
        return "noSkip=" + (gt + table + other) + " (gtNative=" + gt + " routeTable=" + table + " other=" + other
                + ") skip=" + (skipNeg + skipPre) + " (negCache=" + skipNeg + " precheck=" + skipPre + ")";
    }
}
