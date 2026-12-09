package mcjty.xnet.apiimpl.fluids;

import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.common.capabilities.Capability;

import javax.annotation.Nullable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Optional bridge to GregTech's cover-aware capability lookup.
 *
 * GT machines expose the raw machine capability from {@code getCapability}; covers are only applied by
 * {@code MetaTileEntity.getCoverCapability(Capability, EnumFacing)}. XNet has no GT dependency, so this
 * class finds that public method reflectively. When GT is absent, or the target is not coverable, it simply
 * returns null and the caller keeps the raw capability.
 */
public final class CoverCapabilityCompat {

    private static final Map<Class<?>, Optional<Method>> CACHE = new ConcurrentHashMap<>();

    private CoverCapabilityCompat() {
    }

    @Nullable
    @SuppressWarnings("unchecked")
    public static <T> T getCoverCapability(@Nullable TileEntity te, Capability<T> capability, EnumFacing side) {
        if (te == null || capability == null || side == null) {
            return null;
        }
        Optional<Method> method = CACHE.computeIfAbsent(te.getClass(), CoverCapabilityCompat::findMethod);
        if (!method.isPresent()) {
            return null;
        }
        try {
            Object result = method.get().invoke(te, capability, side);
            return result == null ? null : (T) result;
        } catch (ReflectiveOperationException | RuntimeException e) {
            // A modded tile can throw from its capability lookup; never let that break the XNet tick.
            return null;
        }
    }

    private static Optional<Method> findMethod(Class<?> clazz) {
        for (Class<?> current = clazz; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod("getCoverCapability", Capability.class, EnumFacing.class);
                if (Modifier.isPublic(method.getModifiers())) {
                    return Optional.of(method);
                }
            } catch (NoSuchMethodException ignored) {
            }
        }
        return Optional.empty();
    }
}
