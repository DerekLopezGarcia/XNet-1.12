package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;

/**
 * Cheap clock for short-lived caches: the server tick counter.
 *
 * The caches used to call System.nanoTime() on every insert. In the spark profile of
 * 2026-12-09 ItemChannelSettings.resolveTarget() showed ~5 % of the server thread almost
 * entirely as self time, which is what a slow clock source in the VM looks like. A tick
 * counter is a couple of field reads and is precise enough for TTLs of 1-5 s.
 */
public final class TickClock {

    private TickClock() {
    }

    /** Current server tick (20 per second). */
    public static long now() {
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) {
            return System.nanoTime() / 50_000_000L;
        }
        return server.getTickCounter();
    }

    /**
     * True while {@code expires} is still in the future. An entry more than {@code ttl}
     * ticks ahead is treated as expired: that only happens when the tick counter restarted
     * (a single-player world was reloaded) and would otherwise keep a stale entry alive.
     */
    public static boolean isLive(long now, long expires, long ttl) {
        return now < expires && expires - now <= ttl;
    }
}
