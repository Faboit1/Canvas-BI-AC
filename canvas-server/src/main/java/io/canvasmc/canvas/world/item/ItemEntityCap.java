package io.canvasmc.canvas.world.item;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import io.canvasmc.canvas.GlobalConfiguration;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.util.Comparator;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import org.bukkit.craftbukkit.event.CraftEventFactory;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Enforces {@link GlobalConfiguration.ItemEntities#maxItemEntitiesPerChunk}.
 * <p>
 * Checks are driven by the item entities themselves: the first item of a chunk that ticks once the check interval of
 * the chunk is over checks the whole chunk. Item entities tick on the region thread owning their chunk, so the chunk,
 * its items and the per chunk state in {@link LevelChunk} are only ever touched by the thread owning them.
 * <p>
 * An overflowing chunk is handled deterministically: items are ordered by entity id for merging and by age (oldest
 * first, then entity id) for removal, so the same chunk contents always lead to the same result.
 */
public final class ItemEntityCap {

    private static final Logger LOGGER = LoggerFactory.getLogger("CanvasItemCap");
    private static final long WARN_INTERVAL_NANOS = 60_000_000_000L;
    /** most pairs of items the merge pass of one check compares, so a check of a huge chunk stays cheap */
    private static final int MAX_MERGE_PAIRS = 8192;
    private static final int INFINITE_PICKUP_DELAY = 32767;
    private static final int INFINITE_LIFETIME = -32768;

    private static final Comparator<ItemEntity> BY_ID = Comparator.comparingInt(ItemEntity::getId);
    private static final Comparator<ItemEntity> OLDEST_FIRST = Comparator.comparingInt((ItemEntity item) -> item.age).reversed().thenComparingInt(ItemEntity::getId);

    private ItemEntityCap() {
    }

    /**
     * Called every tick of an item entity on the server while the limit is set.
     */
    public static void check(final ItemEntity trigger, final int cap) {
        final ServerLevel level = (ServerLevel) trigger.level();
        final int chunkX = trigger.chunkPosition().x();
        final int chunkZ = trigger.chunkPosition().z();
        final LevelChunk chunk = level.getChunkIfLoaded(chunkX, chunkZ);
        if (chunk == null) {
            return;
        }
        final GlobalConfiguration.ItemEntities config = GlobalConfiguration.getInstance().itemEntities;
        final long now = level.getRedstoneGameTime();
        final long next = chunk.canvas$itemCapNextCheck;
        // the second condition recovers from the game time of the region jumping back
        if (now < next && next - now <= config.capCheckIntervalTicks) {
            return;
        }
        chunk.canvas$itemCapNextCheck = now + config.capCheckIntervalTicks;

        final List<ItemEntity> items = itemsIn(level, chunkX, chunkZ);
        final int total = items.size();
        if (total <= cap) {
            return;
        }

        // first merge what can be merged, like the items would on their own given enough time
        final int merged = mergePass(items);
        int alive = 0;
        int protectedItems = 0;
        final List<ItemEntity> removable = new ObjectArrayList<>();
        for (final ItemEntity item : items) {
            if (item.isRemoved()) {
                continue;
            }
            ++alive;
            if (isProtected(item, config.protectPlayerDropsTicks)) {
                ++protectedItems;
            } else {
                removable.add(item);
            }
        }

        int removed = 0;
        if (alive > cap) {
            removable.sort(OLDEST_FIRST);
            for (int i = 0, len = removable.size(); i < len && alive > cap; ++i) {
                final ItemEntity item = removable.get(i);
                // plugins that keep items alive (by cancelling despawns) keep them here too
                if (CraftEventFactory.callItemDespawnEvent(item).isCancelled() || item.isRemoved()) {
                    continue;
                }
                item.discard(EntityRemoveEvent.Cause.DESPAWN);
                --alive;
                ++removed;
            }
        }

        final long nanos = System.nanoTime();
        if (!chunk.canvas$itemCapWarned || nanos - chunk.canvas$itemCapLastWarn >= WARN_INTERVAL_NANOS) {
            chunk.canvas$itemCapWarned = true;
            chunk.canvas$itemCapLastWarn = nanos;
            LOGGER.warn(
                "Chunk [{}, {}] (blocks {} {}) in {} had {} item entities, over max-item-entities-per-chunk {}: merged {}, removed {} oldest, {} left ({} protected)",
                chunkX, chunkZ, (chunkX << 4) + 8, (chunkZ << 4) + 8, level.getWorld().getName(), total, cap, merged, removed, alive,
                protectedItems
            );
        }
    }

    private static List<ItemEntity> itemsIn(final ServerLevel level, final int chunkX, final int chunkZ) {
        final List<ItemEntity> ret = new ObjectArrayList<>();
        // only the slices of this chunk, a box would make the lookup visit the neighbouring chunks too
        final ChunkEntitySlices slices = ((ChunkSystemLevel) level).moonrise$getEntityLookup().getChunk(chunkX, chunkZ);
        if (slices == null) {
            return ret;
        }
        final AABB box = new AABB(
            chunkX << 4, level.getMinY() - 64, chunkZ << 4,
            (chunkX << 4) + 16, level.getMaxY() + 64, (chunkZ << 4) + 16
        );
        slices.getEntities(ItemEntity.class, null, box, ret, (final ItemEntity item) -> item.isAlive());
        return ret;
    }

    /**
     * Merges items of the same kind within the merge radius, with the same checks and events as a merge attempt of
     * the items themselves.
     *
     * @return how many items were merged away
     */
    private static int mergePass(final List<ItemEntity> items) {
        final Reference2ObjectOpenHashMap<Item, List<ItemEntity>> byKind = new Reference2ObjectOpenHashMap<>();
        for (final ItemEntity item : items) {
            if (item.canvas$isMergable()) {
                byKind.computeIfAbsent(item.getItem().getItem(), (final Item ignored) -> new ObjectArrayList<>()).add(item);
            }
        }
        int pairs = 0;
        int merged = 0;
        for (final List<ItemEntity> kind : byKind.values()) {
            if (kind.size() < 2) {
                continue;
            }
            kind.sort(BY_ID);
            for (int i = 0, len = kind.size(); i < len; ++i) {
                final ItemEntity item = kind.get(i);
                if (!item.canvas$isMergable()) {
                    continue;
                }
                final double radius = item.level().spigotConfig.itemMerge;
                final AABB reach = item.getBoundingBox().inflate(radius, item.level().paperConfig().entities.behavior.onlyMergeItemsHorizontally ? 0 : radius - 0.5D, radius);
                for (int j = i + 1; j < len; ++j) {
                    if (++pairs > MAX_MERGE_PAIRS) {
                        return merged;
                    }
                    final ItemEntity other = kind.get(j);
                    if (other.isRemoved() || !reach.intersects(other.getBoundingBox())) {
                        continue;
                    }
                    item.canvas$tryMergeChecked(other);
                    if (other.isRemoved() || item.isRemoved()) {
                        ++merged;
                    }
                    if (!item.canvas$isMergable()) {
                        break;
                    }
                }
            }
        }
        return merged;
    }

    /**
     * Items the limit never removes: anything a player or plugin could care about.
     */
    public static boolean isProtected(final ItemEntity item, final int protectPlayerDropsTicks) {
        if (item.hasCustomName() || item.age == INFINITE_LIFETIME || item.pickupDelay == INFINITE_PICKUP_DELAY || item.target != null) {
            return true;
        }
        if (item.thrower != null && item.age < protectPlayerDropsTicks) {
            return true;
        }
        final ItemStack stack = item.getItem();
        // custom names, enchantments, damage, contents, lore... everything a plain stack of the item doesn't have
        return !stack.getComponentsPatch().isEmpty() || stack.isEnchanted();
    }
}
