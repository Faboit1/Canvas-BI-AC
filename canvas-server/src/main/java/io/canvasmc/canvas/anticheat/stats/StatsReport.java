package io.canvasmc.canvas.anticheat.stats;

import io.canvasmc.canvas.GlobalConfiguration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.bukkit.command.CommandSender;
import org.jspecify.annotations.Nullable;

/**
 * The output of {@code /canvas acstats}. Reads counters only; the memory estimate is computed on the region thread of
 * every player and the reply is sent once all of them answered.
 */
public final class StatsReport {

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("CanvasAcStats");
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final String HEAD = "<#a05af5>";
    private static final String NAME = "<#d0a8fc>";
    private static final String MUTED = "<gray>";
    private static final String VALUE = "<white>";

    private static volatile int window = -1;

    private StatsReport() {
    }

    private static int window() {
        final int value = window;
        return value > 0 ? value : GlobalConfiguration.getInstance().anticheat.stats.defaultWindowSeconds;
    }

    private static void send(final CommandSender sender, final String miniMessage) {
        // every line on its own: tags are never closed, and adventure limits the nesting depth of styles to 128
        final java.util.List<net.kyori.adventure.text.Component> lines = new java.util.ArrayList<>();
        for (final String line : miniMessage.split("\n")) {
            lines.add(MM.deserialize(line));
        }
        sender.sendMessage(net.kyori.adventure.text.Component.join(net.kyori.adventure.text.JoinConfiguration.newlines(), lines));
    }

    public static void toggle(final CommandSender sender, final boolean on) {
        ProtectionStats.setEnabled(on);
        send(sender, HEAD + "Protection stats " + (on ? "<green>on</green>" : "<red>off</red>")
            + MUTED + (on ? " (counting from now, rates need a few seconds)" : " (counters kept, /canvas acstats reset clears them)"));
    }

    public static void reset(final CommandSender sender) {
        ProtectionStats.reset();
        for (final ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) {
            player.canvas$visibility.statRegionNanos.reset();
            player.canvas$visibility.statWorkerNanos.reset();
        }
        send(sender, HEAD + "Protection stats reset");
    }

    public static void showWindow(final CommandSender sender) {
        send(sender, HEAD + "Window: " + VALUE + window() + "s" + MUTED + " (1-" + ProtectionStats.StatsHistory.MAX_SECONDS + ")");
    }

    public static void setWindow(final CommandSender sender, final int seconds) {
        window = seconds;
        send(sender, HEAD + "Window set to " + VALUE + seconds + "s" + MUTED + " for this server session");
    }

    /**
     * Rates of one module over the window.
     */
    private record Rates(ProtectionModule module, double seconds, long regionNanos, long workerNanos, long otherNanos,
                         long calls, long units, long withheld, long alloc, long max, double regionTickNanos) {

        long cpuNanos() {
            return this.regionNanos + this.workerNanos + this.otherNanos;
        }

        double msPerSecond() {
            return this.cpuNanos() / 1.0E6 / this.seconds;
        }

        double regionShare() {
            return this.regionTickNanos <= 0.0 ? Double.NaN : this.regionNanos / this.regionTickNanos * 100.0;
        }
    }

    private static List<Rates> rates() {
        final ProtectionStats.Snapshot now = ProtectionStats.snapshot();
        ProtectionStats.Snapshot then = ProtectionStats.StatsHistory.ago(window());
        if (then != null && then.time() < ProtectionStats.resetAt()) {
            then = null;
        }
        final long start = then != null ? then.time() : Math.max(ProtectionStats.resetAt(), ProtectionStats.enabledSince());
        final double seconds = Math.max(0.001, (now.time() - start) / 1.0E9);
        final double regionTicks = now.regionTickNanos() - (then == null ? 0L : then.regionTickNanos());
        final List<Rates> ret = new ArrayList<>();
        for (final ProtectionModule module : ProtectionModule.VALUES) {
            final long[] a = now.values()[module.ordinal()];
            final long[] b = then == null ? new long[ProtectionStats.FIELDS] : then.values()[module.ordinal()];
            ret.add(new Rates(module, seconds,
                a[ProtectionStats.F_REGION_NANOS] - b[ProtectionStats.F_REGION_NANOS],
                a[ProtectionStats.F_WORKER_NANOS] - b[ProtectionStats.F_WORKER_NANOS],
                a[ProtectionStats.F_OTHER_NANOS] - b[ProtectionStats.F_OTHER_NANOS],
                a[ProtectionStats.F_CALLS] - b[ProtectionStats.F_CALLS],
                a[ProtectionStats.F_UNITS] - b[ProtectionStats.F_UNITS],
                a[ProtectionStats.F_WITHHELD] - b[ProtectionStats.F_WITHHELD],
                a[ProtectionStats.F_ALLOC] - b[ProtectionStats.F_ALLOC],
                a[ProtectionStats.F_MAX], regionTicks));
        }
        return ret;
    }

    private static String header(final String title, final List<Rates> rates) {
        final double seconds = rates.isEmpty() ? 0.0 : rates.get(0).seconds();
        double total = 0.0;
        double totalRegion = 0.0;
        double regionTicks = 0.0;
        for (final Rates rate : rates) {
            if (rate.module().partOf() == null) {
                total += rate.msPerSecond();
                totalRegion += rate.regionNanos();
            }
            regionTicks = rate.regionTickNanos();
        }
        final String state = ProtectionStats.isEnabled() ? "<green>on</green>" : "<red>off</red> (showing what was measured while on)";
        return HEAD + "<bold>" + title + "</bold></" + HEAD.substring(1) + MUTED + " stats " + state + MUTED + ", last " + VALUE + fmt(seconds, 0) + "s"
            + MUTED + ", " + VALUE + MinecraftServer.getServer().getPlayerList().getPlayerCount() + MUTED + " players"
            + "\n" + MUTED + "Total " + VALUE + fmt(total, 2) + " ms/s" + MUTED + " = " + VALUE + fmt(total / 10.0, 2) + "%" + MUTED + " of one core"
            + (regionTicks > 0.0 ? ", " + VALUE + fmt(totalRegion / regionTicks * 100.0, 2) + "%" + MUTED + " of region tick time" : "");
    }

    public static void summary(final CommandSender sender) {
        final List<Rates> rates = rates();
        // the reply runs on a player's region thread, server wide state is read here on the command's thread
        final String header = header("Protection resource usage", rates);
        withMemory(sender, (final long @Nullable [] memory) -> {
            final StringBuilder out = new StringBuilder(header);
            final List<String> idle = new ArrayList<>();
            for (final Rates rate : rates) {
                final long mem = memory == null ? 0L : memory[rate.module().ordinal()];
                if (rate.calls() == 0L && rate.units() == 0L && mem == 0L) {
                    idle.add(rate.module().id());
                    continue;
                }
                out.append('\n').append(line(rate, mem));
            }
            if (!idle.isEmpty()) {
                out.append('\n').append(MUTED).append("idle: ").append(String.join(", ", idle));
            }
            out.append('\n').append("<dark_gray>mem~ is an estimate of retained per-player state; ")
                .append("tracker-check and health-obfuscation time 1 call in ").append(ProtectionStats.SAMPLE_RATE)
                .append("; alloc samples 1 in ").append(ProtectionStats.ALLOC_SAMPLE_RATE)
                .append(ProtectionStats.allocationSupported() ? "" : " (not supported by this VM)")
                .append(". /canvas acstats detail <module> for more");
            send(sender, out.toString());
        });
    }

    private static String line(final Rates rate, final long memory) {
        final double ms = rate.msPerSecond();
        final StringBuilder out = new StringBuilder();
        out.append(NAME).append(rate.module().id());
        if (rate.module().partOf() != null) {
            out.append(MUTED).append(" (in ").append(rate.module().partOf()).append(')');
        }
        out.append(' ').append(VALUE).append(fmt(ms, 2)).append(MUTED).append(" ms/s ")
            .append(VALUE).append(fmt(ms / 10.0, 2)).append('%').append(MUTED).append(" core");
        final double share = rate.regionShare();
        if (!Double.isNaN(share)) {
            out.append(' ').append(VALUE).append(fmt(share, 2)).append('%').append(MUTED).append(" region");
        }
        out.append(" avg ").append(VALUE).append(time(rate.calls() == 0L ? 0L : rate.cpuNanos() / rate.calls()))
            .append(MUTED).append(" max ").append(VALUE).append(time(rate.max()))
            .append(MUTED).append(' ').append(VALUE).append(fmt(rate.calls() / rate.seconds(), 0)).append(MUTED).append("/s");
        out.append("\n  ").append(MUTED).append("region/worker/other ")
            .append(VALUE).append(split(rate))
            .append(MUTED).append(" alloc ").append(VALUE).append(bytes(rate.alloc() / rate.seconds())).append("/s");
        if (memory != 0L) {
            out.append(MUTED).append(" mem~ ").append(VALUE).append(bytes(Math.abs(memory))).append(memory < 0L ? "+" : "");
        }
        if (rate.units() != 0L) {
            out.append(MUTED).append(" processed ").append(VALUE).append(fmt(rate.units() / rate.seconds(), 1)).append("/s");
        }
        if (rate.withheld() != 0L) {
            out.append(MUTED).append(" withheld ").append(VALUE).append(fmt(rate.withheld() / rate.seconds(), 1)).append("/s");
        }
        return out.toString();
    }

    private static String split(final Rates rate) {
        final double total = Math.max(1L, rate.cpuNanos());
        return fmt(rate.regionNanos() / total * 100.0, 0) + "/" + fmt(rate.workerNanos() / total * 100.0, 0) + "/" + fmt(rate.otherNanos() / total * 100.0, 0) + "%";
    }

    public static void top(final CommandSender sender) {
        final List<Rates> rates = rates();
        final List<Rates> sorted = new ArrayList<>(rates);
        sorted.sort(Comparator.comparingDouble(Rates::msPerSecond).reversed());
        final StringBuilder out = new StringBuilder(header("Protections by CPU", rates));
        int rank = 0;
        for (final Rates rate : sorted) {
            if (rate.calls() == 0L) {
                continue;
            }
            out.append('\n').append(MUTED).append(++rank).append(". ").append(NAME).append(rate.module().id()).append(' ')
                .append(VALUE).append(fmt(rate.msPerSecond(), 2)).append(MUTED).append(" ms/s, max ").append(VALUE).append(time(rate.max()))
                .append(MUTED).append(", ").append(split(rate)).append(" region/worker/other");
        }
        if (rank == 0) {
            out.append('\n').append(MUTED).append("Nothing measured yet").append(ProtectionStats.isEnabled() ? "" : ", turn it on with /canvas acstats on");
        }
        send(sender, out.toString());
    }

    public static void players(final CommandSender sender) {
        final long now = System.nanoTime();
        final long from = Math.max(ProtectionStats.resetAt(), ProtectionStats.enabledSince());
        record PlayerCost(String name, double msPerSecond, double workerShare) {
        }
        final List<PlayerCost> costs = new ArrayList<>();
        for (final ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) {
            final long region = player.canvas$visibility.statRegionNanos.sum();
            final long worker = player.canvas$visibility.statWorkerNanos.sum();
            final double seconds = Math.max(0.001, (now - Math.max(from, player.canvas$visibility.statSince)) / 1.0E9);
            costs.add(new PlayerCost(player.getScoreboardName(), (region + worker) / 1.0E6 / seconds, region + worker == 0L ? 0.0 : worker * 100.0 / (region + worker)));
        }
        costs.sort(Comparator.comparingDouble(PlayerCost::msPerSecond).reversed());
        final StringBuilder out = new StringBuilder(HEAD + "<bold>Players by protection cost</bold></" + HEAD.substring(1)
            + MUTED + " (since reset or join, region ticks, async jobs and chunk packets)");
        for (int i = 0; i < Math.min(10, costs.size()); ++i) {
            final PlayerCost cost = costs.get(i);
            out.append('\n').append(MUTED).append(i + 1).append(". ").append(NAME).append(cost.name()).append(' ')
                .append(VALUE).append(fmt(cost.msPerSecond(), 3)).append(MUTED).append(" ms/s, ")
                .append(fmt(cost.workerShare(), 0)).append("% on workers");
        }
        if (costs.isEmpty()) {
            out.append('\n').append(MUTED).append("No players online");
        }
        send(sender, out.toString());
    }

    public static void detail(final CommandSender sender, final String id) {
        final ProtectionModule module = ProtectionModule.byId(id);
        if (module == null) {
            send(sender, "<red>Unknown module " + MM.escapeTags(id) + ", one of: " + String.join(", ", java.util.Arrays.stream(ProtectionModule.VALUES).map(ProtectionModule::id).toList()));
            return;
        }
        final Rates rate = rates().get(module.ordinal());
        final long[] totals = ProtectionStats.counters(module).copy();
        withMemory(sender, (final long @Nullable [] memory) -> {
            final long mem = memory == null ? 0L : memory[module.ordinal()];
            final StringBuilder out = new StringBuilder();
            out.append(HEAD).append("<bold>").append(module.id()).append("</bold></").append(HEAD.substring(1)).append(MUTED).append(' ').append(module.description());
            out.append('\n').append(line(rate, mem));
            out.append('\n').append(MUTED).append("since reset: ").append(VALUE).append(time(totals[ProtectionStats.F_REGION_NANOS] + totals[ProtectionStats.F_WORKER_NANOS] + totals[ProtectionStats.F_OTHER_NANOS]))
                .append(MUTED).append(" CPU in ").append(VALUE).append(totals[ProtectionStats.F_CALLS]).append(MUTED).append(" calls, ")
                .append(VALUE).append(totals[ProtectionStats.F_UNITS]).append(MUTED).append(" processed, ")
                .append(VALUE).append(totals[ProtectionStats.F_WITHHELD]).append(MUTED).append(" withheld, ")
                .append(VALUE).append(bytes(totals[ProtectionStats.F_ALLOC])).append(MUTED).append(" allocated");
            out.append('\n').append(MUTED).append("region thread ").append(VALUE).append(time(totals[ProtectionStats.F_REGION_NANOS]))
                .append(MUTED).append(", anticheat workers ").append(VALUE).append(time(totals[ProtectionStats.F_WORKER_NANOS]))
                .append(MUTED).append(", other threads ").append(VALUE).append(time(totals[ProtectionStats.F_OTHER_NANOS]));
            if (module.isSampled()) {
                out.append('\n').append("<dark_gray>Timed on 1 call in ").append(ProtectionStats.SAMPLE_RATE).append(", counts and times are scaled estimates");
            }
            out.append('\n').append("<dark_gray>Network bytes are not measured; withheld counts packets, receivers or blocks kept from clients.");
            send(sender, out.toString());
        });
    }

    /**
     * Runs the reply once the memory estimate is done, reporting failures instead of losing them in the future.
     */
    private static void withMemory(final CommandSender sender, final java.util.function.Consumer<long @Nullable []> reply) {
        estimateMemory().thenAccept(reply).exceptionally((final Throwable thrown) -> {
            LOGGER.error("/canvas acstats failed", thrown);
            send(sender, "<red>/canvas acstats failed: " + MM.escapeTags(String.valueOf(thrown)) + ", see the console");
            return null;
        });
    }

    /**
     * Estimates the retained memory of every module, summed over all online players, on each player's region thread.
     */
    private static CompletableFuture<long @Nullable []> estimateMemory() {
        final List<ServerPlayer> players = new ArrayList<>(MinecraftServer.getServer().getPlayerList().getPlayers());
        final long[] totals = new long[ProtectionModule.VALUES.length];
        final CompletableFuture<long @Nullable []> ret = new CompletableFuture<>();
        if (players.isEmpty()) {
            ret.complete(totals);
            return ret;
        }
        final AtomicInteger pending = new AtomicInteger(players.size());
        final Runnable done = () -> {
            if (pending.decrementAndGet() == 0) {
                synchronized (totals) {
                    ret.complete(totals.clone());
                }
            }
        };
        for (final ServerPlayer player : players) {
            final boolean scheduled = player.getBukkitEntity().taskScheduler.schedule((final Entity entity) -> {
                try {
                    final long[] estimate = ((ServerPlayer) entity).canvas$visibility.estimateRetainedBytes();
                    synchronized (totals) {
                        for (int i = 0; i < totals.length; ++i) {
                            // a negative value marks an estimate that was cut short, keep the mark
                            final long sum = Math.abs(totals[i]) + Math.abs(estimate[i]);
                            totals[i] = totals[i] < 0L || estimate[i] < 0L ? -sum : sum;
                        }
                    }
                } catch (final RuntimeException ignored) {
                    // the estimate is best effort
                } finally {
                    done.run();
                }
            }, (final Entity entity) -> done.run(), 1L);
            if (!scheduled) {
                done.run();
            }
        }
        return ret.completeOnTimeout(null, 3L, TimeUnit.SECONDS);
    }

    static String fmt(final double value, final int decimals) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return "-";
        }
        return String.format(Locale.ROOT, "%." + decimals + "f", value);
    }

    static String time(final long nanos) {
        if (nanos < 1_000L) {
            return nanos + "ns";
        }
        if (nanos < 1_000_000L) {
            return fmt(nanos / 1.0E3, 1) + "µs";
        }
        if (nanos < 1_000_000_000L) {
            return fmt(nanos / 1.0E6, 2) + "ms";
        }
        return fmt(nanos / 1.0E9, 2) + "s";
    }

    static String bytes(final double bytes) {
        if (bytes < 1024.0) {
            return fmt(bytes, 0) + " B";
        }
        if (bytes < 1024.0 * 1024.0) {
            return fmt(bytes / 1024.0, 1) + " KiB";
        }
        if (bytes < 1024.0 * 1024.0 * 1024.0) {
            return fmt(bytes / 1024.0 / 1024.0, 1) + " MiB";
        }
        return fmt(bytes / 1024.0 / 1024.0 / 1024.0, 2) + " GiB";
    }
}
