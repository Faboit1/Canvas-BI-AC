package io.canvasmc.canvas.anticheat.stats;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The built-in protections whose resource usage {@link ProtectionStats} measures.
 */
public enum ProtectionModule {

    ANTI_XRAY("anti-xray", "Ray traced anti-xray: hides blocks the player can't see (RayTraceAntiXray)", false, null),
    ORE_OBFUSCATION("ore-obfuscation", "Paper engine obfuscation of the blocks in chunk packets, on Paper's anti-xray executor (ChunkPacketBlockControllerAntiXray)", false, null),
    ANTI_ESP("anti-esp", "Hides entities the player can't see: ray traced checks and the tracker check (EntityVisibility)", false, null),
    ENTITY_TRACKER_CHECK("tracker-check", "Per entity and player visibility check of the entity tracker, anti-ESP, anti-freecam and invisible players (PlayerVisibility#canSee)", true, null),
    ANTI_FREECAM("anti-freecam", "Masks chunk sections and blocks the player can't see from where they are (FreecamGuard)", false, null),
    STORAGE_HIDING("storage-hiding", "Hides chests and other storage the player can't see (StorageGuard)", false, null),
    ANTI_BUD("anti-bud", "Hides amethyst bud growth from far away players (AntiBud)", false, null),
    BLOCK_DISGUISES("block-disguises", "Rewrites disguised blocks and their light in chunk and light packets (BlockDisguises)", false, null),
    INVISIBLE_PLAYERS("invisible-players", "Hides invisible players and their equipment (InvisiblePlayers)", false, null),
    UNDERGROUND_VIEW_DISTANCE("underground-view-distance", "Lowers the chunk send distance of players underground (UndergroundViewDistance)", false, null),
    HEALTH_OBFUSCATION("health-obfuscation", "Hides the exact health of other players in entity data packets (HealthObfuscation)", true, null),
    PACKET_FILTERS("packet-filters", "Filters block, section, light, block event and level event packets per receiver (VisibilityFilters)", false, null),
    CHUNK_PACKETS("chunk-packets", "Builds the personal chunk packets of protected players, masking included (PlayerVisibility#createChunkPacket)", false, null),
    EXPLOIT_PROTECTION("exploit-protection", "Click and bundle selection budgets and desynced menu checks (PacketGuard)", false, null);

    public static final ProtectionModule[] VALUES = values();

    private final String id;
    private final String description;
    private final boolean sampled;
    private final @Nullable String partOf;

    ProtectionModule(final String id, final String description, final boolean sampled, final @Nullable String partOf) {
        this.id = id;
        this.description = description;
        this.sampled = sampled;
        this.partOf = partOf;
    }

    public String id() {
        return this.id;
    }

    public String description() {
        return this.description;
    }

    /**
     * @return whether only every {@link ProtectionStats#SAMPLE_RATE}th call is timed
     */
    public boolean isSampled() {
        return this.sampled;
    }

    /**
     * @return the module whose measurement already includes this one's, so it must not be added to totals
     */
    public @Nullable String partOf() {
        return this.partOf;
    }

    public static @Nullable ProtectionModule byId(final String id) {
        final String lower = id.toLowerCase(Locale.ROOT);
        for (final ProtectionModule module : VALUES) {
            if (module.id.equals(lower) || module.name().toLowerCase(Locale.ROOT).equals(lower)) {
                return module;
            }
        }
        return null;
    }
}
