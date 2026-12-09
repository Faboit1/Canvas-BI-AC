package io.canvasmc.canvas.slowplugins;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.canvasmc.canvas.GlobalConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Finds plugins that use a lot of region thread time, see {@link GlobalConfiguration.SlowPluginDetector}.
 * <p>
 * Folia can't move a plugin off the region threads, so this only measures: event handlers and scheduler tasks of
 * plugins that run on a region thread are timed per plugin ({@link #begin}/{@link #end}), with the time of nested
 * calls of other plugins (an event fired from a task) taken out, so every plugin is charged for its own code only.
 * <p>
 * A sampler thread looks at calls and region ticks that are running for longer than the threshold and takes one
 * stack sample of them, to tell whether they wait for blocking I/O, and, for slow region ticks outside timed calls,
 * which plugin's code was running.
 * <p>
 * Every region thread has its own {@link Slot}, written by that thread only. The sampler only reads slots, racily,
 * which is fine for sampling. Totals are {@link LongAdder}s, so threads never wait for each other.
 */
public final class SlowPluginDetector {

    private static final Logger LOGGER = LoggerFactory.getLogger("CanvasSlowPlugins");
    private static final long WARN_INTERVAL_NANOS = 60_000_000_000L;
    private static final int MAX_DEPTH = 32;

    private static volatile boolean enabled;
    private static volatile long thresholdNanos = 50_000_000L;
    private static volatile long since = System.nanoTime();

    private static final ThreadLocal<Slot> SLOTS = ThreadLocal.withInitial(Slot::new);
    private static final List<Slot> ALL_SLOTS = new CopyOnWriteArrayList<>();
    private static final Map<String, PluginStats> STATS = new ConcurrentHashMap<>();
    public static final LongAdder SLOW_REGION_TICKS = new LongAdder();
    public static final LongAdder REGION_TICKS = new LongAdder();
    public static final LongAdder REGION_TICK_NANOS = new LongAdder();
    private static volatile @Nullable Thread sampler;

    private SlowPluginDetector() {
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void configure(final GlobalConfiguration.SlowPluginDetector config) {
        thresholdNanos = (long) (config.thresholdMillis * 1_000_000.0);
        setEnabled(config.enabled);
    }

    public static void setEnabled(final boolean value) {
        if (value && !enabled) {
            since = System.nanoTime();
            startSampler();
        }
        enabled = value;
    }

    public static long thresholdNanos() {
        return thresholdNanos;
    }

    public static long since() {
        return since;
    }

    public static void reset() {
        STATS.clear();
        SLOW_REGION_TICKS.reset();
        REGION_TICKS.reset();
        REGION_TICK_NANOS.reset();
        since = System.nanoTime();
    }

    public static Map<String, PluginStats> stats() {
        return STATS;
    }

    // timed calls

    /**
     * Starts timing a call into a plugin.
     *
     * @param what what is called, for the report, like the event or the kind of task
     * @return the value to pass to {@link #end}, {@code 0} if the call isn't timed (detector off, or not on a region
     * thread)
     */
    public static long begin(final Plugin plugin, final String what) {
        if (!enabled || !(Thread.currentThread() instanceof TickThread)) {
            return 0L;
        }
        final Slot slot = SLOTS.get();
        final int depth = slot.depth;
        if (depth >= MAX_DEPTH) {
            return 0L;
        }
        final long now = System.nanoTime();
        slot.plugins[depth] = plugin;
        slot.what[depth] = what;
        slot.starts[depth] = now;
        slot.children[depth] = 0L;
        slot.callIds[depth] = ++slot.nextCallId;
        // publishes the entries above to the sampler
        slot.depth = depth + 1;
        return now;
    }

    public static long begin(final Plugin plugin, final Class<?> what) {
        return enabled ? begin(plugin, what.getSimpleName()) : 0L;
    }

    public static void end(final long start) {
        if (start == 0L) {
            return;
        }
        final long now = System.nanoTime();
        final Slot slot = SLOTS.get();
        final int depth = slot.depth - 1;
        if (depth < 0) {
            return;
        }
        final long elapsed = now - slot.starts[depth];
        final long own = elapsed - slot.children[depth];
        final Plugin plugin = slot.plugins[depth];
        final String what = slot.what[depth];
        final boolean blocking = slot.blockingCallId == slot.callIds[depth];
        slot.plugins[depth] = null;
        slot.depth = depth;
        if (depth > 0) {
            slot.children[depth - 1] += elapsed;
        }
        if (plugin != null) {
            record(plugin, what, own, blocking ? slot.blockingFrame : null);
        }
    }

    private static void record(final Plugin plugin, final @Nullable String what, final long nanos, final @Nullable String blockingFrame) {
        final PluginStats stats = statsOf(plugin.getName());
        stats.nanos.add(nanos);
        stats.calls.increment();
        if (nanos > stats.maxNanos.get()) {
            stats.updateMax(nanos, what);
        }
        if (nanos >= thresholdNanos) {
            stats.slowCalls.increment();
            final long now = System.nanoTime();
            final long last = stats.lastWarn.get();
            if ((last == 0L || now - last >= WARN_INTERVAL_NANOS) && stats.lastWarn.compareAndSet(last, now)) {
                LOGGER.warn(
                    "Plugin {} spent {} ms in one call ({}) on region thread {}, over the {} ms threshold{}",
                    plugin.getName(), format(nanos / 1.0E6), what, Thread.currentThread().getName(), format(thresholdNanos / 1.0E6),
                    blockingFrame == null ? "" : ", blocking I/O seen in " + blockingFrame
                );
            }
        }
    }

    static PluginStats statsOf(final String plugin) {
        final PluginStats stats = STATS.get(plugin);
        return stats != null ? stats : STATS.computeIfAbsent(plugin, PluginStats::new);
    }

    // region ticks

    public static void regionTickStarted(final long tickStart) {
        if (!enabled) {
            return;
        }
        final Slot slot = SLOTS.get();
        slot.tickId++;
        slot.tickStart = tickStart;
    }

    public static void regionTickEnded(final long tickStart, final long tickEnd) {
        if (!enabled) {
            return;
        }
        final Slot slot = SLOTS.get();
        slot.tickStart = 0L;
        final long nanos = tickEnd - tickStart;
        REGION_TICKS.increment();
        REGION_TICK_NANOS.add(nanos);
        if (nanos >= thresholdNanos) {
            SLOW_REGION_TICKS.increment();
        }
    }

    // sampler

    private static synchronized void startSampler() {
        if (sampler != null) {
            return;
        }
        final Thread thread = new Thread(SlowPluginDetector::sample, "Canvas Slow Plugin Sampler");
        thread.setDaemon(true);
        sampler = thread;
        thread.start();
    }

    private static void sample() {
        long nextPackages = 0L;
        Map<String, String> packages = Map.of();
        while (true) {
            try {
                Thread.sleep(Math.max(1, GlobalConfiguration.getInstance().slowPluginDetector.sampleIntervalMillis));
            } catch (final InterruptedException ignored) {
                return;
            }
            if (!enabled) {
                continue;
            }
            final long now = System.nanoTime();
            final long threshold = thresholdNanos;
            for (final Slot slot : ALL_SLOTS) {
                try {
                    final int depth = slot.depth;
                    if (depth > 0) {
                        final int top = depth - 1;
                        final long callId = slot.callIds[top];
                        if (now - slot.starts[top] >= threshold && slot.sampledCallId != callId) {
                            slot.sampledCallId = callId;
                            final String blocking = blockingFrame(slot.thread.getStackTrace());
                            if (blocking != null) {
                                slot.blockingFrame = blocking;
                                slot.blockingCallId = callId;
                                final Plugin plugin = slot.plugins[top];
                                if (plugin != null) {
                                    final PluginStats stats = statsOf(plugin.getName());
                                    stats.blockingSamples.increment();
                                    stats.lastBlockingFrame = blocking;
                                }
                            }
                        }
                        continue;
                    }
                    final long tickStart = slot.tickStart;
                    final long tickId = slot.tickId;
                    if (tickStart != 0L && now - tickStart >= threshold && slot.sampledTickId != tickId) {
                        // a slow region tick outside timed plugin calls: whose code is running?
                        slot.sampledTickId = tickId;
                        if (now >= nextPackages) {
                            packages = pluginPackages();
                            nextPackages = now + 30_000_000_000L;
                        }
                        final StackTraceElement[] stack = slot.thread.getStackTrace();
                        final String plugin = pluginOf(stack, packages);
                        if (plugin != null) {
                            final PluginStats stats = statsOf(plugin);
                            stats.slowTickSamples.increment();
                            final String blocking = blockingFrame(stack);
                            if (blocking != null) {
                                stats.blockingSamples.increment();
                                stats.lastBlockingFrame = blocking;
                            }
                        }
                    }
                } catch (final Throwable thrown) {
                    // sampling must never fail the sampler
                }
            }
        }
    }

    private static Map<String, String> pluginPackages() {
        final Map<String, String> ret = new ConcurrentHashMap<>();
        for (final Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
            final String name = plugin.getClass().getPackageName();
            // a bare package like "me" would match too much
            if (name.indexOf('.') > 0) {
                ret.put(name + ".", plugin.getName());
            }
        }
        return ret;
    }

    private static @Nullable String pluginOf(final StackTraceElement[] stack, final Map<String, String> packages) {
        for (final StackTraceElement frame : stack) {
            final String className = frame.getClassName();
            for (final Map.Entry<String, String> entry : packages.entrySet()) {
                if (className.startsWith(entry.getKey())) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    /**
     * @return the first frame of the stack that waits for blocking I/O or for another thread, {@code null} if none
     */
    static @Nullable String blockingFrame(final StackTraceElement[] stack) {
        // only the top frames tell what the thread is doing right now
        for (int i = 0, len = Math.min(stack.length, 24); i < len; ++i) {
            final StackTraceElement frame = stack[i];
            final String type = frame.getClassName();
            final String method = frame.getMethodName();
            if (isBlocking(type, method)) {
                return type + "." + method;
            }
        }
        return null;
    }

    private static boolean isBlocking(final String type, final String method) {
        if (type.equals("java.lang.Thread") && (method.startsWith("sleep") || method.equals("join"))) {
            return true;
        }
        if (type.equals("java.lang.Object") && method.equals("wait0") || type.equals("java.lang.Object") && method.equals("wait")) {
            return true;
        }
        if ((type.equals("java.util.concurrent.CompletableFuture") && (method.equals("get") || method.equals("join") || method.equals("waitingGet") || method.equals("timedGet")))
            || type.equals("java.util.concurrent.FutureTask") && (method.equals("get") || method.equals("awaitDone"))) {
            return true;
        }
        if (type.startsWith("java.io.File") || type.equals("java.io.RandomAccessFile") || type.startsWith("java.nio.file.")
            || type.startsWith("sun.nio.fs.") || type.equals("sun.nio.ch.FileChannelImpl") || type.equals("sun.nio.ch.FileDispatcherImpl")) {
            return true;
        }
        if (type.startsWith("java.net.Socket") || type.startsWith("sun.nio.ch.NioSocketImpl") || type.startsWith("sun.nio.ch.SocketChannelImpl")
            || type.startsWith("sun.nio.ch.Net") || type.equals("java.net.InetAddress") || type.startsWith("java.net.http.")
            || type.startsWith("jdk.internal.net.http.") || type.startsWith("java.net.HttpURLConnection") || type.startsWith("sun.net.www.")) {
            return true;
        }
        if (type.startsWith("java.sql.") || type.startsWith("javax.sql.")) {
            return true;
        }
        // database drivers and pools, often relocated into the plugin's own package
        final String lower = type.toLowerCase(Locale.ROOT);
        return lower.contains("jdbc") || lower.contains(".mysql.") || lower.contains(".mariadb.") || lower.contains(".sqlite.")
            || lower.contains(".hikari.") || lower.contains(".postgresql.") || lower.contains(".h2.") || lower.contains(".mongodb.")
            || lower.contains(".jedis.") || lower.contains(".lettuce.");
    }

    public static List<PluginStats> sorted() {
        final List<PluginStats> ret = new ArrayList<>(STATS.values());
        ret.sort((final PluginStats a, final PluginStats b) -> Long.compare(b.nanos.sum(), a.nanos.sum()));
        return ret;
    }

    static String format(final double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    /**
     * The state of one region thread, written by that thread only.
     */
    private static final class Slot {

        final Thread thread = Thread.currentThread();
        final @Nullable Plugin[] plugins = new Plugin[MAX_DEPTH];
        final @Nullable String[] what = new String[MAX_DEPTH];
        final long[] starts = new long[MAX_DEPTH];
        final long[] children = new long[MAX_DEPTH];
        final long[] callIds = new long[MAX_DEPTH];
        long nextCallId;
        volatile int depth;
        volatile long tickStart;
        volatile long tickId;
        // written by the sampler
        volatile long sampledCallId;
        volatile long sampledTickId;
        volatile long blockingCallId;
        volatile @Nullable String blockingFrame;

        Slot() {
            ALL_SLOTS.add(this);
        }
    }

    public static final class PluginStats {

        public final String plugin;
        public final LongAdder nanos = new LongAdder();
        public final LongAdder calls = new LongAdder();
        public final LongAdder slowCalls = new LongAdder();
        public final LongAdder slowTickSamples = new LongAdder();
        public final LongAdder blockingSamples = new LongAdder();
        public final AtomicLong maxNanos = new AtomicLong();
        public volatile @Nullable String maxWhat;
        public volatile @Nullable String lastBlockingFrame;
        final AtomicLong lastWarn = new AtomicLong();

        PluginStats(final String plugin) {
            this.plugin = plugin;
        }

        void updateMax(final long nanos, final @Nullable String what) {
            long current = this.maxNanos.get();
            while (nanos > current) {
                if (this.maxNanos.compareAndSet(current, nanos)) {
                    this.maxWhat = what;
                    return;
                }
                current = this.maxNanos.get();
            }
        }
    }
}
