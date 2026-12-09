package io.canvasmc.canvas.subcommands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.canvasmc.canvas.anticheat.stats.ProtectionModule;
import io.canvasmc.canvas.anticheat.stats.StatsReport;
import io.canvasmc.canvas.commands.CanvasCommands;
import io.canvasmc.canvas.commands.SubCommand;
import io.canvasmc.canvas.slowplugins.SlowPluginReport;
import io.canvasmc.canvas.util.StringSuggestionProvider;
import java.util.Arrays;
import java.util.function.Consumer;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import org.bukkit.command.CommandSender;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

/**
 * {@code /canvas acstats}: resource usage of the built-in protections, and of plugins on region threads. Registered
 * under several names, all checking the permission {@code canvas.command.acstats}.
 */
public class AcStatsSubCommand implements SubCommand {

    public static final String PERMISSION_NAME = "acstats";
    private static final String[] MODULE_IDS = Arrays.stream(ProtectionModule.VALUES).map(ProtectionModule::id).toArray(String[]::new);

    private final String name;
    private final boolean pluginsOnly;

    public AcStatsSubCommand() {
        this(PERMISSION_NAME, false);
    }

    public AcStatsSubCommand(final String name, final boolean pluginsOnly) {
        this.name = name;
        this.pluginsOnly = pluginsOnly;
    }

    /**
     * @return the command and its aliases
     */
    public static SubCommand[] all() {
        return new SubCommand[] {
            new AcStatsSubCommand(),
            new AcStatsSubCommand("acperf", false),
            new AcStatsSubCommand("acusage", false),
            new AcStatsSubCommand("protectstats", false),
            new AcStatsSubCommand("slowplugins", true)
        };
    }

    @Override
    public String getDescription() {
        if (this.pluginsOnly) {
            return "Plugins using the most region thread time, same as /canvas acstats plugins";
        }
        return PERMISSION_NAME.equals(this.name)
            ? "CPU, memory and allocations of every built-in protection (reset, detail, top, players, window, on, off, plugins)"
            : "Alias of /canvas acstats";
    }

    @Override
    public String getName() {
        return this.name;
    }

    @Override
    public LiteralArgumentBuilder<CommandSourceStack> construct(final LiteralArgumentBuilder<CommandSourceStack> base, final CommandBuildContext buildContext) {
        base.requires(CanvasCommands.permission(PERMISSION_NAME));
        if (this.pluginsOnly) {
            return base
                .executes(ctx -> reply(ctx, SlowPluginReport::plugins))
                .then(literal("reset").executes(ctx -> reply(ctx, SlowPluginReport::reset)))
                .then(literal("on").executes(ctx -> reply(ctx, sender -> SlowPluginReport.toggle(sender, true))))
                .then(literal("off").executes(ctx -> reply(ctx, sender -> SlowPluginReport.toggle(sender, false))));
        }
        return base
            .executes(ctx -> reply(ctx, StatsReport::summary))
            .then(literal("reset").executes(ctx -> reply(ctx, StatsReport::reset)))
            .then(literal("top").executes(ctx -> reply(ctx, StatsReport::top)))
            .then(literal("players").executes(ctx -> reply(ctx, StatsReport::players)))
            .then(literal("on").executes(ctx -> reply(ctx, sender -> StatsReport.toggle(sender, true))))
            .then(literal("off").executes(ctx -> reply(ctx, sender -> StatsReport.toggle(sender, false))))
            .then(literal("window")
                .executes(ctx -> reply(ctx, StatsReport::showWindow))
                .then(argument("seconds", IntegerArgumentType.integer(1, 600))
                    .executes(ctx -> {
                        final int seconds = IntegerArgumentType.getInteger(ctx, "seconds");
                        return reply(ctx, sender -> StatsReport.setWindow(sender, seconds));
                    })))
            .then(literal("detail")
                .then(argument("module", StringArgumentType.word())
                    .suggests(new StringSuggestionProvider(MODULE_IDS))
                    .executes(ctx -> {
                        final String module = StringArgumentType.getString(ctx, "module");
                        return reply(ctx, sender -> StatsReport.detail(sender, module));
                    })))
            .then(literal("plugins")
                .executes(ctx -> reply(ctx, SlowPluginReport::plugins))
                .then(literal("reset").executes(ctx -> reply(ctx, SlowPluginReport::reset)))
                .then(literal("on").executes(ctx -> reply(ctx, sender -> SlowPluginReport.toggle(sender, true))))
                .then(literal("off").executes(ctx -> reply(ctx, sender -> SlowPluginReport.toggle(sender, false)))));
    }

    private static int reply(final CommandContext<CommandSourceStack> ctx, final Consumer<CommandSender> action) {
        // the reports only read counters (LongAdders) and schedule region work themselves, so any thread is fine
        action.accept(ctx.getSource().getBukkitSender());
        return Command.SINGLE_SUCCESS;
    }
}
