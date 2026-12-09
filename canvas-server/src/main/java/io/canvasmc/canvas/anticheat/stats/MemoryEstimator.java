package io.canvasmc.canvas.anticheat.stats;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Estimates the memory retained by the state of a protection module by walking its object graph reflectively.
 * <p>
 * This is an estimate: object sizes assume compressed references (12 byte headers, 4 byte references, 8 byte
 * alignment), objects of the JDK that can't be opened reflectively are counted by their size (number of entries)
 * times a typical entry size, and the walk stops at objects that belong to the world rather than to the module
 * (levels, entities, chunks, block states, packets, configuration). It must run on the thread that owns the state.
 */
public final class MemoryEstimator {

    private static final int HEADER = 12;
    private static final int REFERENCE = 4;
    private static final int ARRAY_HEADER = 16;
    private static final int OPAQUE_ENTRY = 48;
    private static final int MAX_OBJECTS = 2_000_000;

    private static final ClassValue<Layout> LAYOUTS = new ClassValue<>() {
        @Override
        protected Layout computeValue(final Class<?> type) {
            return Layout.of(type);
        }
    };

    private final IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
    private final ArrayDeque<Object> queue = new ArrayDeque<>();
    private long bytes;
    private boolean truncated;

    private MemoryEstimator() {
    }

    /**
     * Walks the roots one after another. Objects reachable from several roots are counted for the first of them
     * only, so roots that reference others (like the disguises referencing their sources) go last.
     *
     * @return the estimated bytes retained by each root, a negative value if the walk was cut short
     */
    public static long[] estimateEach(final Object[] roots) {
        final MemoryEstimator estimator = new MemoryEstimator();
        // every root is only counted as its own
        for (final Object root : roots) {
            if (root != null) {
                estimator.seen.put(root, Boolean.TRUE);
            }
        }
        final long[] ret = new long[roots.length];
        for (int i = 0; i < roots.length; ++i) {
            if (roots[i] == null) {
                continue;
            }
            estimator.bytes = 0L;
            estimator.queue.add(roots[i]);
            estimator.run();
            ret[i] = estimator.truncated ? -estimator.bytes : estimator.bytes;
        }
        return ret;
    }

    private void run() {
        while (!this.queue.isEmpty()) {
            if (this.seen.size() > MAX_OBJECTS) {
                this.truncated = true;
                return;
            }
            final Object object = this.queue.poll();
            final Class<?> type = object.getClass();
            if (type.isArray()) {
                this.visitArray(object, type);
                continue;
            }
            final Layout layout = LAYOUTS.get(type);
            if (layout.opaque) {
                this.bytes += layout.shallow + opaqueSize(object);
                continue;
            }
            this.bytes += layout.shallow;
            for (final Field field : layout.references) {
                final Object value;
                try {
                    value = field.get(object);
                } catch (final ReflectiveOperationException | RuntimeException ignored) {
                    continue;
                }
                this.offer(value);
            }
        }
    }

    private void visitArray(final Object array, final Class<?> type) {
        final int length = Array.getLength(array);
        final Class<?> component = type.getComponentType();
        this.bytes += align(ARRAY_HEADER + (long) length * elementSize(component));
        if (!component.isPrimitive()) {
            final Object[] objects = (Object[]) array;
            for (final Object element : objects) {
                this.offer(element);
            }
        }
    }

    private void offer(final Object value) {
        if (value == null || isShared(value.getClass()) || this.seen.put(value, Boolean.TRUE) != null) {
            return;
        }
        this.queue.add(value);
    }

    private static long opaqueSize(final Object object) {
        if (object instanceof final Map<?, ?> map) {
            return (long) map.size() * OPAQUE_ENTRY;
        }
        if (object instanceof final Collection<?> collection) {
            return (long) collection.size() * OPAQUE_ENTRY;
        }
        return 0L;
    }

    /**
     * Objects that belong to the world, the server or the JVM, and are not retained by a module even if it references
     * them.
     */
    private static boolean isShared(final Class<?> type) {
        if (type.isEnum() || type == Class.class || type == String.class || Thread.class.isAssignableFrom(type)) {
            return true;
        }
        final String name = type.getName();
        return name.startsWith("net.minecraft.")
            || name.startsWith("org.bukkit.")
            || name.startsWith("io.papermc.")
            || name.startsWith("ca.spottedleaf.")
            || name.startsWith("io.netty.")
            || name.startsWith("com.mojang.")
            || name.startsWith("io.canvasmc.canvas.WorldConfig")
            || name.startsWith("io.canvasmc.canvas.GlobalConfiguration")
            || name.equals("io.canvasmc.canvas.anticheat.PlayerVisibility")
            || name.startsWith("java.lang.reflect.")
            || name.startsWith("java.lang.invoke.")
            || name.contains("$$Lambda");
    }

    private static int elementSize(final Class<?> component) {
        if (component == long.class || component == double.class) {
            return 8;
        }
        if (component == int.class || component == float.class) {
            return 4;
        }
        if (component == short.class || component == char.class) {
            return 2;
        }
        if (component == byte.class || component == boolean.class) {
            return 1;
        }
        return REFERENCE;
    }

    private static long align(final long size) {
        return (size + 7L) & ~7L;
    }

    private static final class Layout {

        final long shallow;
        final Field[] references;
        final boolean opaque;

        private Layout(final long shallow, final Field[] references, final boolean opaque) {
            this.shallow = shallow;
            this.references = references;
            this.opaque = opaque;
        }

        static Layout of(final Class<?> type) {
            long size = HEADER;
            final List<Field> references = new ArrayList<>();
            boolean opaque = false;
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                for (final Field field : current.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    final Class<?> fieldType = field.getType();
                    size += elementSize(fieldType);
                    if (fieldType.isPrimitive()) {
                        continue;
                    }
                    try {
                        field.setAccessible(true);
                        references.add(field);
                    } catch (final RuntimeException ignored) {
                        // a JDK class that isn't opened to us, counted by its size
                        opaque = true;
                    }
                }
            }
            if (type == ConcurrentHashMap.class || type.getName().startsWith("java.util.concurrent.")) {
                opaque = true;
            }
            return new Layout(align(size), references.toArray(new Field[0]), opaque);
        }
    }
}
