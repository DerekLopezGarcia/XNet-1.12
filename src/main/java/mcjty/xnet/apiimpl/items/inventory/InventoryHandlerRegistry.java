package mcjty.xnet.apiimpl.items.inventory;

import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.items.IItemHandler;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Registry of {@link InventoryHandler}s. XNet asks it once per destination which handler to
 * use (the answer is cached together with the IItemHandler in ItemChannelSettings).
 *
 * Built-in handlers are registered on first use, each only if its mod is loaded:
 *   - Storage Drawers ("storagedrawers"), priority 100
 *   - GregTech item pipes ("gregtech"), priority 50
 *   - generic, always, lowest priority
 *
 * Other code (an addon, a Groovy script) can call {@link #register} to add a handler for
 * another inventory that needs special treatment.
 */
public final class InventoryHandlerRegistry {

    private static volatile List<InventoryHandler> handlers = null;

    private InventoryHandlerRegistry() {
    }

    private static List<InventoryHandler> handlers() {
        List<InventoryHandler> list = handlers;
        if (list == null) {
            synchronized (InventoryHandlerRegistry.class) {
                list = handlers;
                if (list == null) {
                    list = new ArrayList<>();
                    list.add(GenericItemHandler.INSTANCE);
                    if (Loader.isModLoaded("storagedrawers")) {
                        list.add(StorageDrawersHandler.INSTANCE);
                    }
                    if (Loader.isModLoaded("gregtech")) {
                        list.add(GtItemPipeHandler.INSTANCE);
                    }
                    list = sorted(list);
                    handlers = list;
                }
            }
        }
        return list;
    }

    private static List<InventoryHandler> sorted(List<InventoryHandler> list) {
        List<InventoryHandler> copy = new ArrayList<>(list);
        copy.sort((a, b) -> Integer.compare(b.getPriority(), a.getPriority()));
        return Collections.unmodifiableList(copy);
    }

    /** Add a handler. A handler with the same id replaces the old one. */
    public static synchronized void register(@Nonnull InventoryHandler handler) {
        List<InventoryHandler> list = new ArrayList<>(handlers());
        list.removeIf(h -> h.getId().equals(handler.getId()));
        list.add(handler);
        handlers = sorted(list);
    }

    /** The highest-priority handler that accepts this inventory; never null. */
    @Nonnull
    public static InventoryHandler get(@Nullable TileEntity te, @Nonnull IItemHandler handler) {
        for (InventoryHandler h : handlers()) {
            try {
                if (h.canHandle(te, handler)) {
                    return h;
                }
            } catch (RuntimeException ignored) {
                // A broken integration must not break the XNet tick: try the next one.
            }
        }
        return GenericItemHandler.INSTANCE;
    }

    @Nonnull
    public static List<InventoryHandler> getHandlers() {
        return handlers();
    }

    public static void clearCaches() {
        for (InventoryHandler h : handlers()) {
            h.clearCache();
        }
    }

    @Nonnull
    public static String stats() {
        StringBuilder sb = new StringBuilder();
        for (InventoryHandler h : handlers()) {
            String s = h.stats();
            if (!s.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(h.getId()).append(": ").append(s);
            }
        }
        sb.append(" | negFingerprint: extends=")
                .append(mcjty.xnet.apiimpl.items.ItemChannelSettings.FINGERPRINT_EXTENDS.get())
                .append(" changed=")
                .append(mcjty.xnet.apiimpl.items.ItemChannelSettings.FINGERPRINT_CHANGED.get())
                .append(" | negSummary: skips=")
                .append(mcjty.xnet.apiimpl.items.ItemChannelSettings.SUMMARY_SKIPS.get())
                .append(" builds=")
                .append(mcjty.xnet.apiimpl.items.ItemChannelSettings.SUMMARY_BUILDS.get());
        return sb.toString();
    }
}
