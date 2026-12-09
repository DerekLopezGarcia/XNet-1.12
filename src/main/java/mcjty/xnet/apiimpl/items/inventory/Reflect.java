package mcjty.xnet.apiimpl.items.inventory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reflection helpers for optional mod integrations (Storage Drawers, GregTech) without a
 * compile-time dependency. Every lookup is resolved once per (class, name, arity) and cached,
 * including misses, so the hot path never scans a class's methods again. Callers must pass
 * name literals (or other long-lived Strings): the cache key is the String itself.
 */
final class Reflect {

    private static final Object MISSING = new Object();

    /**
     * Per-class lookup tables. Keys are the method/field name literals used by the callers, so a
     * lookup is ClassValue.get + one HashMap.get with a cached String hash: no key is built per
     * call (building "class#name/argc" strings dominated the profile).
     */
    private static final ClassValue<Map<String, Object[]>> METHODS = new ClassValue<Map<String, Object[]>>() {
        @Override
        protected Map<String, Object[]> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };
    private static final ClassValue<Map<String, Object>> FIELDS = new ClassValue<Map<String, Object>>() {
        @Override
        protected Map<String, Object> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };
    private static final int MAX_ARGC = 8;

    private Reflect() {
    }

    static Method method(Class<?> clazz, String name, int argc) throws NoSuchMethodException {
        Map<String, Object[]> byName = METHODS.get(clazz);
        Object[] byArgc = byName.get(name);
        if (byArgc == null) {
            byArgc = new Object[MAX_ARGC + 1];
            Object[] prev = ((ConcurrentHashMap<String, Object[]>) byName).putIfAbsent(name, byArgc);
            if (prev != null) {
                byArgc = prev;
            }
        }
        Object cached = argc <= MAX_ARGC ? byArgc[argc] : null;
        if (cached == null) {
            Method found = find(clazz, name, argc);
            cached = found == null ? MISSING : found;
            if (argc <= MAX_ARGC) {
                byArgc[argc] = cached;
            }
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
        Map<String, Object> byName = FIELDS.get(clazz);
        Object cached = byName.get(name);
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
            byName.put(name, cached);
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
        private final ClassValue<Boolean> cache = new ClassValue<Boolean>() {
            @Override
            protected Boolean computeValue(Class<?> type) {
                for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                    if (name.equals(c.getName())) {
                        return Boolean.TRUE;
                    }
                }
                return Boolean.FALSE;
            }
        };

        ClassMatcher(String name) {
            this.name = name;
        }

        boolean matches(Object o) {
            return o != null && matches(o.getClass());
        }

        boolean matches(Class<?> clazz) {
            return cache.get(clazz);
        }
    }
}
