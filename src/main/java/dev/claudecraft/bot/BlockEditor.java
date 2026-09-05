package dev.claudecraft.bot;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.plugin.Plugin;

import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Applies batches of block edits to the world a few blocks per tick, so a large
 * build never stalls the server for a whole batch, and records the previous
 * state of every block it changes so a task can be undone.
 *
 * <p>Main thread only: {@link #apply} must be called on the server thread; the
 * returned future is completed on the server thread when the batch finishes.
 */
final class BlockEditor {

    /** A single block write: absolute coordinates plus the full block state to set. */
    record Edit(int x, int y, int z, BlockData data) {}

    /** The state a block had before an edit, so the edit can be reverted. */
    record Change(String world, int x, int y, int z, BlockData before) {}

    private final Plugin plugin;

    BlockEditor(Plugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Applies {@code edits} in order at {@code perTick} blocks per tick. Blocks whose
     * state already matches are skipped and not counted. Returns the number of blocks
     * actually changed.
     *
     * @param journal  receives one {@link Change} per changed block; may be null
     * @param soundAt  where to play the placement sound each tick; may be null
     */
    CompletableFuture<Integer> apply(World world, List<Edit> edits, int perTick,
                                     List<Change> journal, Location soundAt, Sound sound) {
        CompletableFuture<Integer> done = new CompletableFuture<>();
        if (edits.isEmpty()) {
            done.complete(0);
            return done;
        }
        int batch = Math.max(1, perTick);
        Iterator<Edit> it = edits.iterator();
        int[] changed = {0};
        String worldName = world.getName();

        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            int n = 0;
            while (it.hasNext() && n < batch) {
                Edit e = it.next();
                Block block = world.getBlockAt(e.x(), e.y(), e.z());
                BlockData before = block.getBlockData();
                if (before.equals(e.data())) {
                    continue;
                }
                if (journal != null) {
                    journal.add(new Change(worldName, e.x(), e.y(), e.z(), before));
                }
                block.setBlockData(e.data(), false);
                changed[0]++;
                n++;
            }
            if (n > 0 && soundAt != null && sound != null) {
                world.playSound(soundAt, sound, 0.6f, 1f);
            }
            if (!it.hasNext()) {
                task.cancel();
                done.complete(changed[0]);
            }
        }, 0L, 1L);
        return done;
    }
}
