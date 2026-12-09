package mcjty.xnet.apiimpl.items.inventory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reflection helpers for optional mod integrations (Storage Drawers, GregTech) without a
 * compile-time dependency. Every lookup is resolved once per (class, name, arity) and cached,
 * including misses, so the hot path never scans a class's methods again.
 */
final class Reflect {

    private static final Object MISSING = new Object();
    private static final Map<String, Object> METHODS = new ConcurrentHashMap<>();
    private static final Map<String, Object> FIELDS = new ConcurrentHashMap<>();

    private Reflect() {
    }

    static Method method(Class<?> clazz, String name, int argc) throws NoSuchMethodException {
        String key = clazz.getName() + '#' + name + '/' + argc;
        Object cached = METHODS.get(key);
        if (cached == null) {
            Method found = find(clazz, name, argc);
            cached = found == null ? MISSING : found;
            METHODS.put(key, cached);
        }
        if (cached == MISSING) {
            throw new NoSuchMethodException(name + " on " + clazz.getName());
        }
        return (Method) cached;
    }

    private static Method find(Class<?> clazz, String name, int argc) {
        // Public methods first (includes inherited and interface default methods), then any
        // declared method up the hierarchy. Bridge methods are only used as a last resort.
        Method bridge = null;
        for (Method m : clazz.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == argc) {
                if (!m.isBridge()) {
                    m.setAccessible(true);
                    return m;
                }
                bridge = m;
            }
        }
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == argc) {
                    if (!m.isBridge()) {
                        m.setAccessible(true);
                        return m;
                    }
                    if (bridge == null) {
                        bridge = m;
                    }
                }
            }
        }
        if (bridge != null) {
            bridge.setAccessible(true);
        }
        return bridge;
    }

    static Object invoke(Object target, String name, Object... args) throws Exception {
        if (target == null) {
            throw new NullPointerException(name);
        }
        return method(target.getClass(), name, args.length).invoke(target, args);
    }

    static Field field(Class<?> clazz, String name) throws NoSuchFieldException {
        String key = clazz.getName() + '#' + name;
        Object cached = FIELDS.get(key);
        if (cached == null) {
            Field found = null;
            for (Class<?> c = clazz; c != null && found == null; c = c.getSuperclass()) {
                try {
                    found = c.getDeclaredField(name);
                    found.setAccessible(true);
                } catch (NoSuchFieldException ignored) {
                }
            }
            cached = found == null ? MISSING : found;
            FIELDS.put(key, cached);
        }
        if (cached == MISSING) {
            throw new NoSuchFieldException(name + " on " + clazz.getName());
        }
        return (Field) cached;
    }

    static Object field(Object target, String name) throws Exception {
        if (target == null) {
            throw new NullPointerException(name);
        }
        return field(target.getClass(), name).get(target);
    }

    /** Cached "is this class (or a superclass) named X" test. */
    static final class ClassMatcher {
        private final String name;
        private final Map<Class<?>, Boolean> cache = new ConcurrentHashMap<>();

        ClassMatcher(String name) {
            this.name = name;
        }

        boolean matches(Object o) {
            return o != null && matches(o.getClass());
        }

        boolean matches(Class<?> clazz) {
            Boolean cached = cache.get(clazz);
            if (cached == null) {
                cached = Boolean.FALSE;
                for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
                    if (name.equals(c.getName())) {
                        cached = Boolean.TRUE;
                        break;
                    }
                }
                cache.put(clazz, cached);
            }
            return cached;
        }
    }
}
