package io.canvasmc.canvas;

import ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom;
import io.canvasmc.canvas.anticheat.stats.ProtectionStats;
import io.canvasmc.canvas.commands.CanvasCommands;
import io.canvasmc.canvas.configuration.ConfigurationProvider;
import io.canvasmc.canvas.configuration.Part;
import io.canvasmc.canvas.configuration.Resolver;
import io.canvasmc.canvas.configuration.Style;
import io.canvasmc.canvas.configuration.Undocumented;
import io.canvasmc.canvas.configuration.Validator;
import io.canvasmc.canvas.simd.SIMDDetection;
import io.canvasmc.canvas.subcommands.AcStatsSubCommand;
import io.canvasmc.canvas.subcommands.MobCapsSubCommand;
import io.canvasmc.canvas.subcommands.RegionBarSubCommand;
import io.canvasmc.canvas.subcommands.RegionTickSubCommand;
import io.canvasmc.canvas.subcommands.ReloadSubCommand;
import io.canvasmc.canvas.subcommands.SetMaxPlayersSubCommand;
import io.canvasmc.canvas.subcommands.WorldDistanceSubCommand;
import io.canvasmc.canvas.threadedregions.scheduler.AffinitySchedulerThreadPool;
import io.canvasmc.canvas.util.FasterRandomSource;
import io.canvasmc.canvas.util.LockedReference;
import io.canvasmc.canvas.util.TimeSpan;
import io.canvasmc.canvas.util.Util;
import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.threadedregions.RegionizedServer;
import io.papermc.paper.threadedregions.TickRegions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.random.RandomGeneratorFactory;
import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.BrandPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.RandomSupport;
import org.apache.commons.lang3.mutable.MutableInt;
import org.jetbrains.annotations.UnknownNullability;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@SuppressWarnings({"FieldMayBeFinal", "unused"})
@NullMarked
public class GlobalConfiguration extends Part {

    private static final Path CONFIG_PATH = Path.of("config/canvas-server.yml").toAbsolutePath().normalize();
    private static final String BROADCAST_PERMISSION = "canvas.broadcasting.receiver";

    protected static final int CHAR_LIM = 90;

    public static final Logger LOGGER = LoggerFactory.getLogger("CanvasMC");
    public static final LockedReference<TimeSpan> AUTOSAVE_SPAN = new LockedReference<>(null);

    public static final int INFO = 0;
    public static final int WARN = 1;
    public static final int ERROR = 2;

    @UnknownNullability("nonnull after reload is called")
    private static GlobalConfiguration INSTANCE;
    private static ClientV2.BuildStatus BUILD_STATUS = ClientV2.BuildStatus.UNKNOWN;
    private static boolean ENABLE_FASTER_RANDOM = true;

    static {
        // if we surround this in try-catch and do any logging we
        // actually just drown any error in log4j errors too
        reload();
    }

    public static void init() {
        // no-op, just for static load from reload()
    }

    public static void reload() {
        LOGGER.info("Loading Canvas server configuration");
        ConfigurationProvider.buildSolidConfiguration(
            CONFIG_PATH,
            GlobalConfiguration::new,
            CHAR_LIM,
            new Resolver<>() {
                @Override
                public void onDiffAdd(final String fullyQualifiedName) {
                    LOGGER.info("Added new server-wide configuration option: \"{}\"", fullyQualifiedName);
                }

                @Override
                public void onDiffRemove(final String fullyQualifiedName) {
                    LOGGER.warn("Server-wide configuration option \"{}\" no longer exists and is now removed.", fullyQualifiedName);
                }

                @Override
                public void onFinishLoad(final GlobalConfiguration instance) {

                    postLoad(instance);

                    CompletableFuture.supplyAsync(() -> {
                        final ServerBuildInfo buildInfo = ServerBuildInfo.buildInfo();
                        final int buildNum = buildInfo.buildNumber().orElse(-1);

                        ClientV2.BuildStatus buildStatus = ClientV2.BuildStatus.UNKNOWN;
                        if (buildNum == -1) {
                            buildStatus = ClientV2.BuildStatus.LOCAL;
                        }
                        else {
                            try {
                                buildStatus = Util.CANVAS_CLIENT.getBuild(buildNum).buildStatus();
                            } catch (final Throwable ignored) {
                            }
                        }

                        return buildStatus;
                    }).thenAccept(buildStatus -> RegionizedServer.getInstance().addTask(() -> {
                        BUILD_STATUS = buildStatus;
                        switch (buildStatus) {
                            case UNKNOWN -> broadcast("Running unknown build channel, proceed with caution", WARN);
                            case EXPERIMENTAL ->
                                broadcast("Running a beta build, there may be bugs, proceed with caution!", WARN);
                            case LOCAL ->
                                broadcast("You are running a development version of Canvas, which may not be production-ready, be very careful!", WARN);
                        }
                    }));
                }
            },
            Style.create()
                .literal("Global Configuration for CanvasMC").endLine()
                .blank()
                .wordWrap(
                    "This is the server-wide configuration file provided by CanvasMC. This config holds options",
                    "that are set across the entire server, and cannot be overridden per-world. You are free to modify,",
                    "add, or remove comments as you please."
                ).endLine()
                .blank()
                .wordWrap(
                    "You may refresh this configuration at runtime using the \"/canvas reload\" command, however",
                    "it is not recommended to do this during production, as this can cause issues like unexpected crashes",
                    "or unintended behavior."
                ).endLine()
                .blank()
                .wordWrap(
                    "All defaults for the options provided in this configuration are configured for upstream",
                    "compatibility over performance. You must do some manual configuration to get some of the performance",
                    "benefits Canvas provides."
                ).endLine()
                .blank()
                .wordWrap(
                    "If you have questions about certain configuration options please reach out in our discord. As a",
                    "general rule, if you don't know what a certain option does, DO NOT TOUCH IT."
                ).endLine()
                .literal("https://canvasmc.io/discord")
                .compile(60)
        );
    }

    private static void postLoad(final GlobalConfiguration configuration) {
        INSTANCE = configuration;

        // validate the configuration so users don't end up doing a stupid
        Validator.validateObject(configuration);

        if (TickRegions.hasStarted()) {

            // if this is a reload, we may have things that need to be taken into effect now
            // for example, 1.8 combat delay configs may be updated, so we conduct updates

            final MinecraftServer server = MinecraftServer.getServer();
            final PlayerList playerList = server.getPlayerList();

            for (final ServerPlayer player : playerList.getPlayers()) {
                // update all info with player, covers 1.8 combat config and branding
                player.getBukkitEntity().taskScheduler.scheduleOrExecute((ServerPlayer entityPlayer) -> {
                    playerList.sendAllPlayerInfo(entityPlayer);
                    entityPlayer.connection.send(new ClientboundCustomPayloadPacket(new BrandPayload(server.getServerModName())));
                });
            }

            server.rebuildServerStatus();
        }
        else {

            // this is only for startup-specific things, and should not contain post actions
            // that should be run on reload too. anything for reload and startup should be below

            try {
                RandomGeneratorFactory.of("Xoroshiro128PlusPlus");
            } catch (final Throwable ignored) {
                broadcast("Canvas' faster random impl is not supported by your VM, falling back to legacy random", WARN);
                ENABLE_FASTER_RANDOM = false;
            }

            // SIMD actions
            try {
                SIMDDetection.isEnabled = SIMDDetection.canEnable(LOGGER);
            } catch (final Throwable thrown) {
                LOGGER.warn("Couldn't enable SIMD", thrown);
            }

            if (SIMDDetection.isEnabled) {
                LOGGER.info("SIMD operations detected as functional. Will replace some operations with faster versions.");
            }
            else {
                LOGGER.warn("SIMD operations are available for your server, but are not configured!");
                LOGGER.warn("To enable additional optimizations, add \"--add-modules=jdk.incubator.vector\" to your startup flags, BEFORE the \"-jar\".");
                LOGGER.warn("If you have already added this flag, then SIMD operations are not supported on your JVM or CPU.");
                LOGGER.warn("Debug: Java: {}, test run: {}", System.getProperty("java.version"), SIMDDetection.testRun);
            }

            final Path logsDirectoryPath = Path.of("logs");

            // start log cleaner, only at startup
            if (configuration.logs.enableLogCleaner && Files.exists(logsDirectoryPath)) {
                final MutableInt amountRemoved = new MutableInt(0);

                Util.removeDirectoryContentsIf(logsDirectoryPath.toFile(), (path) -> {
                    try {
                        final Instant lastModified = Files.getLastModifiedTime(path).toInstant();
                        // accept large units because servers may specify units larger than days
                        final TimeSpan loggerTimeSpan = TimeSpan.parse(configuration.logs.cleanerTimeSpan).acceptLargeUnits();
                        if (lastModified.isBefore(loggerTimeSpan.inPast()) && !path.getFileName().toString().equalsIgnoreCase("latest.log")) {
                            // the time the log file was modified is before the
                            // thresh, meaning it is older than the thresh set
                            amountRemoved.increment();
                            return true;
                        }
                    } catch (final IOException ioe) {
                        broadcast("Unable to determine if file " + path.getFileName() + " should be removed because: " + ioe.getMessage(), ERROR);
                    }
                    return false;
                });

                if (amountRemoved.intValue() > 0) {
                    broadcast("Log cleaner removed " + amountRemoved.intValue() + " old log files", INFO);
                }
            }

            // register our commands to the Canvas command tree
            CanvasCommands.register(
                SetMaxPlayersSubCommand.class,
                RegionBarSubCommand.class,
                WorldDistanceSubCommand.class,
                ReloadSubCommand.class,
                MobCapsSubCommand.class,
                RegionTickSubCommand.class // TODO - merge this into regiondata command
                // RegionDataCommand.class // TODO - regiondata command
            );
            CanvasCommands.register(AcStatsSubCommand.all());

            broadcast("Registered all Canvas commands", INFO);
        }

        ProtectionStats.setEnabled(configuration.anticheat.stats.enabled);
        io.canvasmc.canvas.slowplugins.SlowPluginDetector.configure(configuration.slowPluginDetector);

        // we do not want to allow larger unit values, nobody should autosave in units larger than
        // days, like who tf would use time units like "1 week"??
        AUTOSAVE_SPAN.swapValue((_) -> TimeSpan.parse(configuration.autosave.autosaveFrequency).verifyIsntLargeUnit());

        broadcast("Server will autosave enabled selection every " + configuration.autosave.autosaveFrequency, INFO);
        broadcast("Using " + configuration.regionScheduler.defaultTickRate + " as default tick rate", INFO);
    }

    public static GlobalConfiguration getInstance() {
        return INSTANCE;
    }

    public static ClientV2.BuildStatus getBuildStatus() {
        return BUILD_STATUS;
    }

    public static RandomSource createFastRandom() {
        return ENABLE_FASTER_RANDOM ? new FasterRandomSource(RandomSupport.generateUniqueSeed()) : new SimpleThreadUnsafeRandom(RandomSupport.generateUniqueSeed());
    }

    public static void broadcast(final String msg, final int severity) {
        if (TickRegions.hasStarted()) {
            final MutableComponent literal = Component.literal(msg);

            switch (severity) {
                case WARN -> literal.withStyle(ChatFormatting.YELLOW);
                case ERROR -> literal.withStyle(ChatFormatting.RED);
            }

            // players might be in the server, try and send msg to people with perms

            for (final ServerPlayer entityPlayer : MinecraftServer.getServer().getPlayerList().getPlayers()) {
                if (entityPlayer.getBukkitEntity().hasPermission(BROADCAST_PERMISSION)) {
                    entityPlayer.sendSystemMessage(literal);
                }
            }
        }

        // send to console
        switch (severity) {
            case INFO -> LOGGER.info(msg);
            case WARN -> LOGGER.warn(msg);
            case ERROR -> LOGGER.error(msg);
        }
    }

    /**
     * Saves the existing configuration from memory to disk
     */
    public void save() {
        save(CONFIG_PATH);
    }

    public RegionScheduler regionScheduler = new RegionScheduler();
    public static class RegionScheduler extends Part {

        {
            option("affinityScheduler")
                .docs(
                    "Configurations for the AFFINITY scheduler provided by Canvas. For these options to take effect,",
                    "change the \"threaded-regions.scheduler\" option in \"paper-global.yml\" to \"AFFINITY\""
                );
        }

        public AffinityScheduler affinityScheduler = new AffinityScheduler();
        public static class AffinityScheduler extends Part {

            {
                option("stealThresholdMillis")
                    .docs(
                        Style.wrap(
                            "The maximum amount of time, in milliseconds, a thread will delay the execution of a scheduled task",
                            "before allowing other threads to steal it for execution."
                        )
                        .blank()
                        .literal("Note: A smaller value reduces task deadline delays but increases potential task stealing between threads")
                    ).greaterThanOrEqualTo(0.0F);

                option("runTasksBufferMillis")
                    .docs(
                        Style.wrap(
                            "Buffer time (in milliseconds) before tick deadline to stop executing intermediate tasks.",
                            "Ensures runTick() can start on time, at the deadline."
                        )
                        .blank()
                        .literal("Default: 0.1ms, Higher is safer, lower means more work is done")
                    ).greaterThanOrEqualTo(0.0F);

                option("tickRegionAffinity")
                    .docs("Thread affinity for the AFFINITY scheduler provided by Canvas. By using this, you could pin the threads of region scheduler to cpu cores")
                    .greaterThanOrEqualTo(0.0F);
                option("enableAffinitySchedulerCpuAffinity").docs("Enables pinning threads of the AFFINITY region scheduler to cpu cores");
            }

            public long stealThresholdMillis = AffinitySchedulerThreadPool.DEFAULT_STEAL_THRESH_MILLIS;
            public double runTasksBufferMillis = AffinitySchedulerThreadPool.DEFAULT_RUN_TASKS_BUFFER_MILLIS;

            public int[] tickRegionAffinity = new int[0];
            public boolean enableAffinitySchedulerCpuAffinity = false;
        }

        {
            option("overloadedLogMillis")
                .docs(
                    "Amount of time between the end and next start of a region tick where the server will log a",
                    "warning that the scheduler is overloaded. Can help catch if you need to allocate more threads",
                    "or help identify deadline missing issues"
                ).greaterThan(0.0F);

            option("defaultTickRate")
                .docs(
                    "The default tick rate for the scheduler. Vanilla is 20, the game will run faster or slower depending on how you adjust this value.",
                    "Note this should really only be used for debugging purposes and for custom environments that require this change"
                ).greaterThan(0.0F);

            option("guardSeverity")
                .docs(
                    Style.wrap(
                        "Canvas introduces extra tick thread checks to help catch plugin issues. This determines how aggressive the new guards are"
                    ).defineEnum(GuardSeverity.class, (severity) -> switch (severity) {
                        case LOG -> "Just logs a warning in console, but continues the operation";
                        case THROW -> "Throws an exception, can crash the server. Good for ensuring correctness";
                        case SILENT -> "Doesn't say anything or do anything";
                    })
                );
        }

        public long overloadedLogMillis = 5_000L;
        public float defaultTickRate = 20.0F;
        public GuardSeverity guardSeverity = GuardSeverity.THROW;

        public enum GuardSeverity {
            SILENT,
            LOG,
            THROW
        }

        {
            option("preventExcessiveVelocityMoveOutOfRegion").docs(
                "This option prevents the attempted movement of entities with excessive velocity from exceeding the region bounds",
                "by setting the velocity of the entity to 0 if it attempts to move outside of the region. Note this option does",
                "not take collisions into account, and it will calculate this from the raw velocity, which is a much stricter way",
                "to govern this safe guard. By disabling this, if the entity is still attempting to move out of region after applying",
                "collisions, a warning will show in console and the entity will instead be teleported to prevent the server from crashing."
            );
        }

        public boolean preventExcessiveVelocityMoveOutOfRegion = false;
    }

    public ChunkSystem chunkSystem = new ChunkSystem();
    public static class ChunkSystem extends Part {

        {
            option("fluidPostProcessingAlgorithm")
                .docs(
                    Style.wrap(
                        "The worldgen processes creates a lot of unnecessary fluid post-processing tasks,",
                        "which can overload the server and cause stuttering when generating new chunks.",
                        "Depending on the algorithm chosen, this can help reduce stutter and improve performance",
                        "when generating chunks"
                    ).defineEnum(FluidPostProcessingMode.class, (mode) -> switch (mode) {
                        case VANILLA -> "Normal post processing algorithm, everything is processed";
                        case DISABLED -> "Disables fluid post processing entirely";
                        case FILTERED -> "C2MEs algorithm to filter unnecessary post processing tasks";
                    })
                );
        }

        public FluidPostProcessingMode fluidPostProcessingAlgorithm = FluidPostProcessingMode.VANILLA;

        public enum FluidPostProcessingMode {
            VANILLA,
            DISABLED,
            FILTERED
        }

        {
            option("optimizeTreasureMapLocating")
                .docs(
                    "Treasure map locating is a very expensive operation, leading to most production servers",
                    "disabling it. This option tries to optimize the treasure map initial search to make this",
                    "less expensive on item creation"
                );
        }

        public boolean optimizeTreasureMapLocating = false;
    }

    // TODO - check these on minecraft updates
    public UpstreamFixes vanillaFixes = new UpstreamFixes();
    public static class UpstreamFixes extends Part {

        {
            stream((fieldName, option) -> {
                if (fieldName.startsWith("mc")
                    && fieldName.substring(2).chars().allMatch(Character::isDigit)) {
                    // this is a specific minecraft fix
                    option.docs(
                        Style.create()
                            .literal("https://bugs.mojang.com/browse/MC/issues/MC-" + fieldName.substring(2))
                    );
                }
            });

            option("mc261810").docs("Fixes low firework propulsion in the void");
            option("mc298464").docs("Fixes a memory leak related to Hoglin removal due to CHANGED_DIMENSION");
            option("mc223153").docs("Fixes blocks of raw copper using stone sounds instead of copper sounds");
            option("mc200418").docs("Fixes cured baby zombies staying as jockey variants");
            // NOTE: Marked as fixed but isn't; look at affected versions instead
            option("mc94054").docs("Fixes cave spiders and spiders with the small scale attribute spinning around when walking");
            option("mc245394").docs("Fixes raid horn blare sounds being controlled by the Friendly Creatures sound slider");
            option("mc227337").docs("Fixes explosion sounds and particles not being produced when a shulker bullet hits an entity");
            option("mc221257").docs("Fixes shulker bullets not producing bubble particles when moving through water");
            option("mc206922").docs("Fixes item drops by entities that were killed by lightning instantly disappearing");
            option("mc155509").docs("Fixes dying puffed pufferfishes still stinging players");
            option("mc132878").docs("Fixes armor stands destroyed by explosions/lava/fire not producing particles");
            option("mc121706").docs("Fixes skeletons and illusioners not looking up/down at their target while strafing");
            option("mc119754").docs("Fixes elytra firework boosts continuing while in spectator mode");
            option("mc100991").docs("Fixes killing entities with a fishing rod not counting as a kill");
            option("mc30391").docs("Fixes chickens, blazes and withers emitting particles during landing despite falling slowly");
            option("mc183990").docs("Fixes group AI of some mobs breaking when their target dies");
            option("mc136249").docs("Fixes wearing enchanted boots with depth strider decreasing the strength of the riptide enchantment");
        }

        public boolean mc261810 = false;
        public boolean mc298464 = false;
        public boolean mc223153 = false;
        public boolean mc200418 = false;
        public boolean mc94054 = false;
        public boolean mc245394 = false;
        public boolean mc227337 = false;
        public boolean mc221257 = false;
        public boolean mc206922 = false;
        public boolean mc155509 = false;
        public boolean mc132878 = false;
        public boolean mc121706 = false;
        public boolean mc119754 = false;
        public boolean mc100991 = false;
        public boolean mc30391 = false;
        public boolean mc183990 = false;
        public boolean mc136249 = false;
    }

    public Networking networking = new Networking();
    public static class Networking extends Part {

        {
            option("filterVelocityPacket")
                .docs(
                    "The ClientboundSetEntityMotionPacket, also known as the entity velocity packet, can often",
                    "consume major amounts of network usage, often being up to 60% on large production servers",
                    "This option filters the unnecessary packets sent, while still maintaining Vanilla visual effects"
                );
            option("filterMovePackets").docs("Filters useless move packets that don't need to be sent");

            option("alternativePlayerListTick").docs("Splits players into buckets to be spread evenly across the playerlist tick");
            option("playerInfoSendInterval")
                .docs(
                    "If alternative playerlist tick is enabled, this is the interval in ticks for how often",
                    "each bucket will be ticked"
                ).greaterThan(0.0F);
            option("purpurAlternativeKeepalive")
                .docs(
                    Style.create()
                        .wordWrap(
                            "Uses a different approach to keepalive ping timeouts.",
                            "Enabling this sends a keepalive packet once per second to a player, and only kicks for timeout if none of them were responded to in 30 seconds.",
                            "Responding to any of them in any order will keep the player connected.")
                        .blank()
                        .wordWrap("AKA, it won't kick your players because one packet gets dropped somewhere along the lines"));

            option("flushLocationWhileKnockback")
                .docs("Derived from Leaf, this synchronizes the player immediately when knocked back");
        }

        public boolean filterVelocityPacket = false;
        public boolean filterMovePackets = false;
        public boolean alternativePlayerListTick = false;
        public int playerInfoSendInterval = 600;
        public boolean purpurAlternativeKeepalive = false;

        // Originally from Leaf: https://github.com/Winds-Studio/Leaf/blob/58a4a9cb7994474e63ba49205cd21e89f8dacc9a/leaf-server/minecraft-patches/features/0216-Flush-location-while-knockback.patch
        // License described in Leaf-Flush-location-while-knockback.patch
        public boolean flushLocationWhileKnockback = false;
    }

    {
        option("serverModName").docs("The server mod name displayed in server listings and client info").word();

        option("displayWorldLoadScreenForCrossRegionTransfers")
            .docs(
                "Folia's portaling rewrite makes the world loading screen not display on the client properly, and",
                "instead shows an empty void. With this enabled, Canvas will display the proper world loading screen"
            );
        option("cacheMinecraft2BukkitEntityTypeConversion").docs("Whether to cache expensive CraftEntityType#minecraftToBukkit call");
        option("tileEntitySnapshotCreation").docs("Enables creation of tile entity snapshots on retrieving blockstates");
    }

    public String serverModName = ServerBuildInfo.buildInfo().brandName();

    public boolean displayWorldLoadScreenForCrossRegionTransfers = true;

    public boolean cacheMinecraft2BukkitEntityTypeConversion = false;
    public boolean tileEntitySnapshotCreation = false;

    {
        option("anticheat")
            .docs(
                "Server-wide settings for Canvas' native visibility anticheat. The per-world options (ray traced",
                "anti-xray, anti-ESP, anti-freecam and the underground view distance) live in canvas-worlds.yml"
            );
    }

    public Anticheat anticheat = new Anticheat();
    public static class Anticheat extends Part {

        {
            option("workerThreads")
                .docs(
                    "Amount of threads used for the asynchronous visibility computations (ray tracing and occlusion",
                    "culling), split between a pool for anti-ESP and anti-freecam and one for the anti-xray passes, each",
                    "with at least one thread. Use -1 to pick a value based on the amount of available cores. Takes effect",
                    "on restart"
                ).greaterThanOrEqualTo(-1.0F);
        }

        public int workerThreads = -1;

        {
            option("stats")
                .docs(
                    "Measures how much CPU time, memory and allocations every built-in protection (anti-xray, anti-ESP,",
                    "anti-freecam, storage hiding and the others) uses, shown by /canvas acstats (also /acstats,",
                    "/acperf, /acusage and /protectstats, permission canvas.command.acstats, operators by default)"
                );
        }

        public Stats stats = new Stats();
        public static class Stats extends Part {

            {
                option("enabled")
                    .docs(
                        "Whether the measurements run from startup. They can also be turned on and off at runtime with",
                        "/canvas acstats on and /canvas acstats off. While off, every measured place costs a single branch"
                    );
                option("defaultWindowSeconds")
                    .docs("Seconds of recent history the rates in /canvas acstats are computed over, at most 600")
                    .between(1.0F, 600.0F);
            }

            public boolean enabled = false;
            public int defaultWindowSeconds = 60;
        }
    }

    {
        option("itemEntities")
            .docs(
                "Limits on the work huge piles of dropped items cause. Every item entity that isn't a full stack looks",
                "for other items to merge with every 2 ticks while it moves and every 40 ticks while it rests, so",
                "thousands of items in one place make region ticks take seconds"
            );
    }

    public ItemEntities itemEntities = new ItemEntities();
    public static class ItemEntities extends Part {

        {
            option("cheaperMerging")
                .docs(
                    "Bounds the work of item merging. Small piles merge exactly like without it: only items of the same",
                    "kind are looked at (no other item could merge anyway), and an item stops looking once it found",
                    "max-candidates items of its kind. An item that found nothing to merge with doesn't look again until",
                    "it moved to another block, its stack changed or recheck-ticks passed; items that arrive later still",
                    "find it, as they look for themselves"
                );
            option("maxItemEntitiesPerChunk")
                .docs(
                    "Most item entities a chunk may hold, 0 for no limit. A chunk with more is handled on the thread",
                    "owning it: items of the same kind within the merge radius are merged first, then the oldest items",
                    "are removed (with an ItemDespawnEvent plugins can cancel) until the limit is met. Items with a custom",
                    "name, enchantments or any other non-default data, items meant for a player, items that never",
                    "despawn and items dropped by a player within protect-player-drops-ticks are never removed. A",
                    "warning with the chunk coordinates is logged at most once a minute per chunk, so farms can be found"
                ).greaterThanOrEqualTo(0.0F);
            option("maxMergeChecksPerRegionTick")
                .docs(
                    "Most item pairs a region compares for merging in one tick, 0 for no limit. Once a region used them",
                    "up, its remaining items don't look for something to merge with until a later tick, so no pile can",
                    "stall a region with merging. Nothing is removed. Works with and without cheaper-merging"
                ).greaterThanOrEqualTo(0.0F);
            option("capCheckIntervalTicks").docs("Ticks between two checks of the same chunk against the limit").greaterThan(0.0F);
            option("protectPlayerDropsTicks")
                .docs("Items dropped by a player (or for a player, like death drops) are not removed by the limit until they are this many ticks old")
                .greaterThanOrEqualTo(0.0F);
        }

        public CheaperMerging cheaperMerging = new CheaperMerging();
        public static class CheaperMerging extends Part {

            {
                option("enabled").docs("Whether item merging is bounded");
                option("maxCandidates").docs("Most items of the same kind one item looks at per merge attempt").greaterThan(0.0F);
                option("recheckTicks").docs("Ticks after which an item that found nothing to merge with looks again even if nothing changed").greaterThan(0.0F);
            }

            public boolean enabled = false;
            public int maxCandidates = 32;
            public int recheckTicks = 100;
        }

        public int maxItemEntitiesPerChunk = 0;
        public int maxMergeChecksPerRegionTick = 0;
        public int capCheckIntervalTicks = 20;
        public int protectPlayerDropsTicks = 6000;
    }

    {
        option("slowPluginDetector")
            .docs(
                "Finds plugins that use a lot of region thread time. Plugin event handlers and tasks of the region,",
                "entity and global region schedulers are timed per plugin, and a sampler thread looks at the stack",
                "of calls that run longer than the threshold, to tell whether they wait for blocking I/O (files,",
                "sockets, databases, HTTP, sleeping or waiting on futures). Shown by /canvas acstats plugins and",
                "/canvas slowplugins. A warning per plugin is logged at most once a minute while it has calls over",
                "the threshold"
            );
    }

    public SlowPluginDetector slowPluginDetector = new SlowPluginDetector();
    public static class SlowPluginDetector extends Part {

        {
            option("enabled").docs("Whether plugin calls on region threads are timed. Can also be toggled with /canvas slowplugins on|off");
            option("thresholdMillis").docs("Single calls or region ticks longer than this many milliseconds count as slow").greaterThan(0.0F);
            option("sampleIntervalMillis")
                .docs("How often the sampler thread checks for calls running longer than the threshold, to sample their stack")
                .greaterThan(0.0F);
        }

        public boolean enabled = false;
        public double thresholdMillis = 50.0;
        public int sampleIntervalMillis = 10;
    }

    {
        option("exploitProtection")
            .docs(
                "Limits on packets that modified clients send in floods or out of order, to lag the server through",
                "plugin menus or to make plugin menus save outdated contents"
            );
    }

    public ExploitProtection exploitProtection = new ExploitProtection();
    public static class ExploitProtection extends Part {

        {
            option("containerClicks")
                .docs(
                    "Every player has a budget of inventory clicks, counted in clicks and in the time the server spends",
                    "handling them, plugins included. A burst can use up to the max values at once and every tick gives",
                    "back the per tick values. Clicks over the budget are dropped and the open menu is sent to the client",
                    "again, so nothing is lost. A vanilla client stays far below: moving all items of a kind with a shift",
                    "double-click sends at most 90 clicks at once"
                );
        }

        public ContainerClicks containerClicks = new ContainerClicks();
        public static class ContainerClicks extends Part {

            {
                option("enabled").docs("Whether inventory clicks are limited");
                option("maxBurst").docs("Clicks a player can send at once").greaterThan(0.0F);
                option("perTick").docs("Clicks given back every tick").greaterThan(0.0F);
                option("maxBurstMillis").docs("Milliseconds of server time the clicks of a player can use at once").greaterThan(0.0F);
                option("millisPerTick")
                    .docs(
                        "Milliseconds of server time given back every tick, so what the clicks of a player can use on",
                        "average. A single click counts for at most max-burst-millis"
                    ).greaterThan(0.0F);
                option("kickAfterDropped")
                    .docs("Dropped clicks and bundle selections within 5 seconds after which the player is kicked for spamming. 0 never kicks")
                    .greaterThanOrEqualTo(0.0F);
            }

            public boolean enabled = true;
            public int maxBurst = 256;
            public int perTick = 32;
            public double maxBurstMillis = 10.0;
            public double millisPerTick = 2.0;
            public int kickAfterDropped = 600;
        }

        {
            option("bundleSelections")
                .docs(
                    "Budget of bundle item selections (scrolling over a bundle in an inventory) per player. Selections over",
                    "the budget are dropped and the open menu is sent to the client again"
                );
        }

        public BundleSelections bundleSelections = new BundleSelections();
        public static class BundleSelections extends Part {

            {
                option("enabled").docs("Whether bundle item selections are limited");
                option("maxBurst").docs("Selections a player can send at once").greaterThan(0.0F);
                option("perTick").docs("Selections given back every tick").greaterThan(0.0F);
            }

            public boolean enabled = true;
            public int maxBurst = 16;
            public int perTick = 4;
        }

        {
            option("closeDesyncedMenus")
                .docs(
                    "A vanilla client tells the server when it closes a menu before it sends anything else. When a client",
                    "that already clicked in a menu sends a command, uses an item, interacts with a block or an entity,",
                    "starts breaking a block, drops an item or swaps hands while the server still has that menu open, it",
                    "closed the menu without telling the server. The server then closes the menu first, so plugins get",
                    "their close event and save it before the packet is handled"
                );
        }

        public boolean closeDesyncedMenus = true;
    }

    public EntityTracking entityTracking = new EntityTracking();
    public static class EntityTracking extends Part {

        {
            option("lazyTrackingRange")
                .docs(
                    "Blocks beyond the tracking range an entity a player already sees stays visible to them, so an",
                    "entity moving back and forth along the edge of the tracking range isn't removed and sent again",
                    "every few ticks. 0 turns this off"
                ).greaterThanOrEqualTo(0.0F);
            option("movementLod")
                .docs(
                    "Sends movement and head rotation of entities less often to players far from them, where it is",
                    "hard to see. Skipped movement is added up exactly and sent with the next update, or once the",
                    "interval is up, so no player is left with a wrong position"
                );
        }

        public int lazyTrackingRange = 4;

        public MovementLod movementLod = new MovementLod();
        public static class MovementLod extends Part {

            {
                option("enabled").docs("Whether far entities get fewer movement updates");
                option("startAtPlayers").docs("Only applies in regions with at least this many players").greaterThan(0.0F);
                option("fullRateDistance").docs("Players closer than this many blocks get every update").greaterThanOrEqualTo(0.0F);
                option("interval").docs("Ticks between updates for players beyond full-rate-distance").greaterThan(0.0F);
                option("farDistance").docs("Players beyond this many blocks get updates every far-interval ticks").greaterThanOrEqualTo(0.0F);
                option("farInterval").docs("Ticks between updates for players beyond far-distance").greaterThan(0.0F);
            }

            public boolean enabled = true;
            public int startAtPlayers = 40;
            // players are sent every 2 ticks and most mobs every 3, so slower intervals are what saves packets
            public double fullRateDistance = 16.0;
            public int interval = 4;
            public double farDistance = 48.0;
            public int farInterval = 8;

            /**
             * @return ticks between updates for a player at the given squared horizontal distance, 1 for every update
             */
            public int intervalFor(final double distanceSquared) {
                if (distanceSquared < this.fullRateDistance * this.fullRateDistance) {
                    return 1;
                }
                return distanceSquared < this.farDistance * this.farDistance ? this.interval : Math.max(this.interval, this.farInterval);
            }
        }
    }

    public PurpurContainers purpurContainers = new PurpurContainers();
    public static class PurpurContainers extends Part {

        {
            option("barrelRows").docs("The amount of rows for the barrel block").between(1, 6);
            option("enderChestSixRows").docs("Whether to use 6 rows for the player ender chest, rather than the normal 3");
            option("enderChestPermissionRows")
                .docs(
                    Style.wrap("Whether to use a permission based system for defining the size of ender chests per player")
                        .literal("Valid permissions").endLine()
                        .literal(" - purpur.enderchest.rows.six").endLine()
                        .literal(" - purpur.enderchest.rows.five").endLine()
                        .literal(" - purpur.enderchest.rows.four").endLine()
                        .literal(" - purpur.enderchest.rows.three").endLine()
                        .literal(" - purpur.enderchest.rows.two").endLine()
                        .literal(" - purpur.enderchest.rows.one").endLine()
                );
            option("enderChestPersistHiddenRows").docs("Whether items should remain stored in slots, even if those slots become inaccessible through permissions");
        }

        public int barrelRows = 3;
        public boolean enderChestSixRows = false;
        public boolean enderChestPermissionRows = false;
        public boolean enderChestPersistHiddenRows = true;
    }

    @Undocumented("Doesn't require docs.")
    public boolean blacklistNonPlayerEntitiesFromEnteringNetherPortals = false;
    @Undocumented("Doesn't require docs.")
    public boolean blacklistNonPlayerEntitiesFromEnteringEndPortals = false;
    @Undocumented("Doesn't require docs.")
    public boolean blacklistNonPlayerEntitiesFromEnteringGatewayPortals = false;

    public Chat chat = new Chat();
    public static class Chat extends Part {

        {
            option("disableChatReporting").docs("Disables Minecraft chat signing to prevent player chat reporting");
            option("disableChatVerificationOrder").docs("Disables Minecraft chat verification ordering");
        }

        public boolean disableChatReporting = false;
        public boolean disableChatVerificationOrder = false;
    }

    public Logs logs = new Logs();

    public static class Logs extends Part {

        {
            option("enableLogCleaner").docs("Auto-removes old log files from the \"logs\" directory");
            option("cleanerTimeSpan").docs("The amount of the time since the log file was last edited until it will be deleted");
            option("logEnderPearlRewriteActions").docs("Logs when a pearl is saved or loaded from Canvas' pearl save rewrite");
        }

        private boolean enableLogCleaner = false;
        private String cleanerTimeSpan = "30d";
        public boolean logEnderPearlRewriteActions = true;
    }

    public EnchantCommand enchantCommand = new EnchantCommand();
    public static class EnchantCommand extends Part {

        {
            option("uncapMaxLevel").docs("Uncaps the max level, allowing you to enchant to any level, even beyond the max");
            option("allowEnchantsOnUnsupportedItems").docs("Allows setting enchants on items that normally do not support that enchantment");
            option("allowEnchantingWithIncompatibleEnchants").docs("Allows setting enchants on items with incompatible enchants. e.g. Protection & Blast Protection");
        }

        public boolean uncapMaxLevel = false;
        public boolean allowEnchantsOnUnsupportedItems = false;
        public boolean allowEnchantingWithIncompatibleEnchants = false;
    }

    {
        option("disableLocatorBarInAllWorlds").docs("Disables the locator bar globally, removing the need to disable it using gamerules per-world");
    }

    public boolean disableLocatorBarInAllWorlds = false;

    {
        option("autosave").docs(
            "Folia breaks a lot of autosave features. Canvas restores these,",
            "and this section allows more specific configuration of autosave functionalities"
        );
    }

    public Autosave autosave = new Autosave();

    @Undocumented("Doesn't require docs.")
    public static class Autosave extends Part {

        {
            option("autosaveFrequency").docs("The time frequency of how often to autosave the enabled selection. Default is 5 minutes to match upstream");
        }

        private String autosaveFrequency = "5m";

        public boolean autosaveScoreboards = true;
        public boolean autosaveStopwatches = true;
        public boolean autosavePearls = true;
        public boolean autosaveCustomBossEvents = true;
        public boolean autosaveTime = true;
        public boolean autosaveMaps = true;
        public boolean autosaveWeather = true;
        public boolean autosaveGamerules = true;
        public boolean autosavePlayers = true;
    }
}
