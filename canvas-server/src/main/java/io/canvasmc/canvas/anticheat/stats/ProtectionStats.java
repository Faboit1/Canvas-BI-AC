package io.canvasmc.canvas.anticheat.stats;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.canvasmc.canvas.anticheat.AnticheatExecutor;
import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import org.jspecify.annotations.Nullable;

/**
 * Resource usage of the built-in protections (anti-xray, anti-ESP, anti-freecam and the others), shown by
 * {@code /canvas acstats}.
 * <p>
 * Instrumented code calls {@link #start()} before and {@link #end} after the measured work. While the statistics are
 * off, {@link #start()} returns {@code 0} after a single volatile read and {@link #end} returns right away, so the cost
 * of the off state is one branch per hook. While on, every measurement costs two {@link System#nanoTime()} calls and a
 * few {@link LongAdder} increments. {@link LongAdder} spreads contended increments over cells, so region threads and
 * anticheat workers never wait for each other, no locks are taken and no state of another region is touched.
 * <p>
 * Hooks called for every entity or block update of every player ({@link ProtectionModule#isSampled()}) only measure one call out
 * of {@link #SAMPLE_RATE} and count it {@link #SAMPLE_RATE} times, so their numbers are estimates.
 */
public final class ProtectionStats {

    public static final int SAMPLE_RATE = 16;
    private static final int SAMPLE_MASK = SAMPLE_RATE - 1;
    /** allocation is measured on one call out of this many, the result is scaled */
    public static final int ALLOC_SAMPLE_RATE = 8;
    private static final int ALLOC_SAMPLE_MASK = ALLOC_SAMPLE_RATE - 1;

    public static final int THREAD_REGION = 0;
    public static final int THREAD_WORKER = 1;
    public static final int THREAD_OTHER = 2;

    private static volatile boolean enabled;
    private static volatile long enabledSince = System.nanoTime();
    private static volatile long resetAt = System.nanoTime();

    private static final com.sun.management.@Nullable ThreadMXBean THREADS = threadBean();

    private static final Counters[] COUNTERS = new Counters[ProtectionModule.VALUES.length];
    /** nanoseconds all region ticks took, measured while the statistics are on */
    public static final LongAdder REGION_TICK_NANOS = new LongAdder();
    public static final LongAdder REGION_TICKS = new LongAdder();

    static {
        for (int i = 0; i < COUNTERS.length; ++i) {
            COUNTERS[i] = new Counters();
        }
    }

    private ProtectionStats() {
    }

    private static com.sun.management.@Nullable ThreadMXBean threadBean() {
        try {
            if (ManagementFactory.getThreadMXBean() instanceof final com.sun.management.ThreadMXBean bean
                && bean.isThreadAllocatedMemorySupported()) {
                if (!bean.isThreadAllocatedMemoryEnabled()) {
                    bean.setThreadAllocatedMemoryEnabled(true);
                }
                return bean;
            }
        } catch (final Throwable ignored) {
            // not supported by this VM
        }
        return null;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static boolean allocationSupported() {
        return THREADS != null;
    }

    public static void setEnabled(final boolean value) {
        if (value && !enabled) {
            enabledSince = System.nanoTime();
            StatsHistory.start();
        }
        enabled = value;
    }

    public static long enabledSince() {
        return enabledSince;
    }

    public static long resetAt() {
        return resetAt;
    }

    /**
     * Clears all counters and the history.
     */
    public static void reset() {
        for (final Counters counters : COUNTERS) {
            counters.reset();
        }
        REGION_TICK_NANOS.reset();
        REGION_TICKS.reset();
        StatsHistory.clear();
        resetAt = System.nanoTime();
    }

    /**
     * @return the start time to pass to {@link #end}, or {@code 0} while the statistics are off
     */
    public static long start() {
        return enabled ? System.nanoTime() : 0L;
    }

    /**
     * Like {@link #start()}, for hooks that are called so often that only every {@link #SAMPLE_RATE}th call is
     * measured. Pass the result to {@link #endSampled}.
     */
    public static long startSampled(final ProtectionModule module) {
        if (!enabled) {
            return 0L;
        }
        // racy on purpose: a lost increment only shifts which call is measured
        final Counters counters = COUNTERS[module.ordinal()];
        if ((++counters.sampleCounter & SAMPLE_MASK) != 0) {
            return 0L;
        }
        return System.nanoTime();
    }

    public static void end(final ProtectionModule module, final long start) {
        end(module, start, 0);
    }

    /**
     * @param units packets, chunks or entities the call processed
     */
    public static void end(final ProtectionModule module, final long start, final int units) {
        if (start == 0L) {
            return;
        }
        record(module, System.nanoTime() - start, 1, units);
    }

    public static void endSampled(final ProtectionModule module, final long start) {
        if (start == 0L) {
            return;
        }
        final long nanos = System.nanoTime() - start;
        final Counters counters = COUNTERS[module.ordinal()];
        counters.nanos[threadKind()].add(nanos * SAMPLE_RATE);
        counters.calls.add(SAMPLE_RATE);
        counters.units.add(SAMPLE_RATE);
        counters.updateMax(nanos);
    }

    /**
     * Adds a measurement that was taken by the caller, for example the time of a nested call that must be removed
     * from the outer measurement.
     */
    public static void record(final ProtectionModule module, final long nanos, final int calls, final int units) {
        final Counters counters = COUNTERS[module.ordinal()];
        counters.nanos[threadKind()].add(nanos);
        counters.calls.add(calls);
        if (units != 0) {
            counters.units.add(units);
        }
        counters.updateMax(nanos);
    }

    /**
     * Counts units (packets, blocks, entities) without timing anything.
     */
    public static void count(final ProtectionModule module, final int units) {
        if (enabled) {
            COUNTERS[module.ordinal()].units.add(units);
        }
    }

    /**
     * Counts packets or blocks the module kept away from a client.
     */
    public static void withheld(final ProtectionModule module, final int amount) {
        if (enabled) {
            COUNTERS[module.ordinal()].withheld.add(amount);
        }
    }

    /**
     * @return the bytes allocated by the current thread so far, or {@code -1} if this call isn't sampled or the VM
     * can't measure allocations. Pass the result to {@link #endAllocation}.
     */
    public static long startAllocation(final ProtectionModule module) {
        final com.sun.management.ThreadMXBean bean = THREADS;
        if (bean == null || !enabled) {
            return -1L;
        }
        final Counters counters = COUNTERS[module.ordinal()];
        if ((++counters.allocCounter & ALLOC_SAMPLE_MASK) != 0) {
            return -1L;
        }
        return bean.getCurrentThreadAllocatedBytes();
    }

    public static void endAllocation(final ProtectionModule module, final long startBytes) {
        if (startBytes < 0L) {
            return;
        }
        final com.sun.management.ThreadMXBean bean = THREADS;
        if (bean == null) {
            return;
        }
        final long bytes = bean.getCurrentThreadAllocatedBytes() - startBytes;
        if (bytes > 0L) {
            COUNTERS[module.ordinal()].allocBytes.add(bytes * ALLOC_SAMPLE_RATE);
        }
    }

    /**
     * Adds the time of a region tick, for the share of region time.
     */
    public static void regionTick(final long nanos) {
        REGION_TICK_NANOS.add(nanos);
        REGION_TICKS.increment();
    }

    public static int threadKind() {
        final Thread thread = Thread.currentThread();
        if (thread instanceof AnticheatExecutor.WorkerThread) {
            return THREAD_WORKER;
        }
        return thread instanceof TickThread ? THREAD_REGION : THREAD_OTHER;
    }

    static Counters counters(final ProtectionModule module) {
        return COUNTERS[module.ordinal()];
    }

    /**
     * A copy of all counters at one point in time.
     */
    public static Snapshot snapshot() {
        final long[][] values = new long[ProtectionModule.VALUES.length][];
        for (int i = 0; i < values.length; ++i) {
            values[i] = COUNTERS[i].copy();
        }
        return new Snapshot(System.nanoTime(), values, REGION_TICK_NANOS.sum(), REGION_TICKS.sum());
    }

    public record Snapshot(long time, long[][] values, long regionTickNanos, long regionTicks) {
    }

    // field indices of Counters#copy
    public static final int F_REGION_NANOS = 0;
    public static final int F_WORKER_NANOS = 1;
    public static final int F_OTHER_NANOS = 2;
    public static final int F_CALLS = 3;
    public static final int F_UNITS = 4;
    public static final int F_WITHHELD = 5;
    public static final int F_ALLOC = 6;
    public static final int F_MAX = 7;
    public static final int FIELDS = 8;

    static final class Counters {

        final LongAdder[] nanos = {new LongAdder(), new LongAdder(), new LongAdder()};
        final LongAdder calls = new LongAdder();
        final LongAdder units = new LongAdder();
        final LongAdder withheld = new LongAdder();
        final LongAdder allocBytes = new LongAdder();
        final AtomicLong maxNanos = new AtomicLong();
        int sampleCounter;
        int allocCounter;

        void updateMax(final long nanos) {
            long current = this.maxNanos.get();
            while (nanos > current) {
                if (this.maxNanos.compareAndSet(current, nanos)) {
                    return;
                }
                current = this.maxNanos.get();
            }
        }

        long[] copy() {
            final long[] ret = new long[FIELDS];
            ret[F_REGION_NANOS] = this.nanos[THREAD_REGION].sum();
            ret[F_WORKER_NANOS] = this.nanos[THREAD_WORKER].sum();
            ret[F_OTHER_NANOS] = this.nanos[THREAD_OTHER].sum();
            ret[F_CALLS] = this.calls.sum();
            ret[F_UNITS] = this.units.sum();
            ret[F_WITHHELD] = this.withheld.sum();
            ret[F_ALLOC] = this.allocBytes.sum();
            ret[F_MAX] = this.maxNanos.get();
            return ret;
        }

        void reset() {
            for (final LongAdder adder : this.nanos) {
                adder.reset();
            }
            this.calls.reset();
            this.units.reset();
            this.withheld.reset();
            this.allocBytes.reset();
            this.maxNanos.set(0L);
        }
    }

    /**
     * Once a second copy of the counters, so rates can be shown over a window of recent seconds.
     */
    static final class StatsHistory {

        static final int MAX_SECONDS = 600;
        private static final AtomicReferenceArray<@Nullable Snapshot> RING = new AtomicReferenceArray<>(MAX_SECONDS + 1);
        private static final AtomicLong WRITTEN = new AtomicLong();
        private static volatile @Nullable Thread thread;

        static synchronized void start() {
            if (thread != null) {
                return;
            }
            final Thread created = new Thread(StatsHistory::run, "Canvas Protection Stats");
            created.setDaemon(true);
            created.setPriority(Thread.MIN_PRIORITY);
            thread = created;
            created.start();
        }

        private static void run() {
            while (true) {
                try {
                    Thread.sleep(1000L);
                } catch (final InterruptedException ignored) {
                    return;
                }
                if (!enabled) {
                    continue;
                }
                final long index = WRITTEN.getAndIncrement();
                RING.set((int) (index % RING.length()), snapshot());
            }
        }

        static void clear() {
            for (int i = 0; i < RING.length(); ++i) {
                RING.set(i, null);
            }
            WRITTEN.set(0L);
        }

        /**
         * @return the snapshot taken about the given amount of seconds ago, or the oldest one there is
         */
        static @Nullable Snapshot ago(final int seconds) {
            final long written = WRITTEN.get();
            if (written == 0L) {
                return null;
            }
            final long back = Math.min(Math.max(1, seconds), Math.min(written, RING.length()));
            return RING.get((int) ((written - back) % RING.length()));
        }
    }
}
