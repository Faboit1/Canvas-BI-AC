package io.canvasmc.canvas.world.item;

import io.canvasmc.canvas.GlobalConfiguration;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Enforces {@link GlobalConfiguration.ItemEntities#maxMergeChecksPerRegionTick}.
 * <p>
 * One counter per tick thread, reset whenever the thread ticks another region or another tick of it, so no state is
 * shared between threads. A search that starts within the budget runs to its end, which bounds the overshoot to one
 * search per region tick. An attempt that is skipped is made again at the item's next merge interval; which items
 * come first depends on the tick they are on, and items that found nothing stop searching when cheaper-merging is on.
 */
public final class ItemMergeBudget {

    private static final Logger LOGGER = LoggerFactory.getLogger("CanvasItemMerge");
    private static final long WARN_INTERVAL_NANOS = 60_000_000_000L;
    private static final ThreadLocal<ItemMergeBudget> CURRENT = ThreadLocal.withInitial(ItemMergeBudget::new);
    private static volatile long lastWarn = System.nanoTime() - WARN_INTERVAL_NANOS;

    private @Nullable Object region;
    private long tick;
    private int checks;
    private boolean warned;

    private ItemMergeBudget() {
    }

    /**
     * The budget of the region tick the item is being ticked in.
     */
    public static ItemMergeBudget current(final ItemEntity item) {
        final ItemMergeBudget budget = CURRENT.get();
        final Level level = item.level();
        final Object region = level.getCurrentWorldData();
        final long tick = level.getRedstoneGameTime();
        if (budget.region != region || budget.tick != tick) {
            budget.region = region;
            budget.tick = tick;
            budget.checks = 0;
            budget.warned = false;
        }
        return budget;
    }

    public void count() {
        ++this.checks;
    }

    /**
     * Whether the region of the item has no merge checks left in this tick.
     */
    public static boolean exhausted(final ItemEntity item) {
        final int max = GlobalConfiguration.getInstance().itemEntities.maxMergeChecksPerRegionTick;
        if (max <= 0) {
            return false;
        }
        final ItemMergeBudget budget = current(item);
        if (budget.checks < max) {
            return false;
        }
        if (!budget.warned) {
            budget.warned = true;
            final long now = System.nanoTime();
            if (now - lastWarn >= WARN_INTERVAL_NANOS) {
                lastWarn = now;
                LOGGER.warn(
                    "A region used up max-merge-checks-per-region-tick ({}) at blocks {} {} {} in {}, there is a large item pile",
                    max, item.getBlockX(), item.getBlockY(), item.getBlockZ(), item.level().getWorld().getName()
                );
            }
        }
        return true;
    }
}
