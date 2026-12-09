package io.canvasmc.canvas.slowplugins;

import java.util.List;
import java.util.Locale;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.CommandSender;

/**
 * The output of {@code /canvas acstats plugins} and {@code /canvas slowplugins}.
 */
public final class SlowPluginReport {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final int SHOWN = 15;

    private SlowPluginReport() {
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
        SlowPluginDetector.setEnabled(on);
        send(sender, "<#a05af5>Slow plugin detector " + (on ? "<green>on</green>" : "<red>off</red>"));
    }

    public static void reset(final CommandSender sender) {
        SlowPluginDetector.reset();
        send(sender, "<#a05af5>Slow plugin detector reset");
    }

    public static void plugins(final CommandSender sender) {
        final double seconds = Math.max(0.001, (System.nanoTime() - SlowPluginDetector.since()) / 1.0E9);
        final double threshold = SlowPluginDetector.thresholdNanos() / 1.0E6;
        final long ticks = SlowPluginDetector.REGION_TICKS.sum();
        final StringBuilder out = new StringBuilder();
        out.append("<#a05af5><bold>Plugins on region threads</bold></#a05af5><gray> detector ")
            .append(SlowPluginDetector.isEnabled() ? "<green>on</green>" : "<red>off</red>")
            .append("<gray>, last <white>").append(fmt(seconds, 0)).append("s<gray>, threshold <white>").append(fmt(threshold, 1)).append(" ms")
            .append("\n<gray>region ticks <white>").append(ticks).append("<gray>, over threshold <white>").append(SlowPluginDetector.SLOW_REGION_TICKS.sum())
            .append("<gray>, region tick time <white>").append(fmt(SlowPluginDetector.REGION_TICK_NANOS.sum() / 1.0E6 / seconds, 1)).append(" ms/s");
        final List<SlowPluginDetector.PluginStats> sorted = SlowPluginDetector.sorted();
        int shown = 0;
        for (final SlowPluginDetector.PluginStats stats : sorted) {
            if (shown++ >= SHOWN) {
                break;
            }
            final long nanos = stats.nanos.sum();
            final long calls = stats.calls.sum();
            out.append("\n<gray>").append(shown).append(". <#d0a8fc>").append(MM.escapeTags(stats.plugin))
                .append(" <white>").append(fmt(nanos / 1.0E6 / seconds, 2)).append("<gray> ms/s, ")
                .append("<white>").append(fmt(calls / seconds, 0)).append("<gray> calls/s, worst <white>").append(fmt(stats.maxNanos.get() / 1.0E6, 1)).append(" ms");
            final String what = stats.maxWhat;
            if (what != null) {
                out.append("<gray> (").append(MM.escapeTags(what)).append(')');
            }
            final long slow = stats.slowCalls.sum();
            if (slow > 0L) {
                out.append("<gray>, <yellow>").append(slow).append(" over threshold");
            }
            final long tickSamples = stats.slowTickSamples.sum();
            if (tickSamples > 0L) {
                out.append("<gray>, <yellow>").append(tickSamples).append(" slow tick samples");
            }
            if (stats.blockingSamples.sum() > 0L) {
                final String frame = stats.lastBlockingFrame;
                out.append("<gray>, <red>BLOCKING I/O</red>");
                if (frame != null) {
                    out.append("<gray> (").append(MM.escapeTags(frame)).append(')');
                }
            }
        }
        if (sorted.isEmpty()) {
            out.append("\n<gray>Nothing measured yet").append(SlowPluginDetector.isEnabled() ? "" : ", turn it on with /canvas slowplugins on");
        }
        out.append("\n<dark_gray>Event handlers and region/entity/global scheduler tasks, own time without nested calls of other plugins. ")
            .append("Slow tick samples: region ticks over the threshold whose sampled stack was in the plugin's code.");
        send(sender, out.toString());
    }

    private static String fmt(final double value, final int decimals) {
        return String.format(Locale.ROOT, "%." + decimals + "f", value);
    }
}
