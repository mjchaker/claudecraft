package dev.claudecraft.bot;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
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

    private record Pos(int x, int y, int z) {}

    /** Joining only reads neighbours and rarely writes, so it can cover more blocks per tick than placing. */
    private static final int JOINS_PER_TICK = 1000;

    private final Plugin plugin;

    BlockEditor(Plugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Applies {@code edits} in order at {@code perTick} blocks per tick. Blocks whose
     * state already matches are skipped and not counted. Returns the number of blocks
     * actually changed.
     *
     * <p>If {@code unsupported} is given, fences, panes, walls, gates and stairs in and next to
     * the batch are then joined to their neighbours. Those touch-ups are journaled but not
     * counted. Blocks there that the game would drop at the next update, such as a ladder
     * without a wall behind it, are added to {@code unsupported}.
     *
     * @param journal  receives one {@link Change} per changed block; may be null
     * @param soundAt  where to play the placement sound each tick; may be null
     */
    CompletableFuture<Integer> apply(World world, List<Edit> edits, int perTick,
                                     List<Change> journal, List<Block> unsupported,
                                     Location soundAt, Sound sound) {
        CompletableFuture<Integer> done = new CompletableFuture<>();
        if (edits.isEmpty()) {
            done.complete(0);
            return done;
        }
        int batch = Math.max(1, perTick);
        Iterator<Edit> it = edits.iterator();
        int[] changed = {0};
        String worldName = world.getName();
        Set<Pos> touched = unsupported != null ? new HashSet<>() : null;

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
                if (touched != null) {
                    addWithNeighbours(touched, e);
                }
                changed[0]++;
                n++;
            }
            if (n > 0 && soundAt != null && sound != null) {
                world.playSound(soundAt, sound, 0.6f, 1f);
            }
            if (!it.hasNext()) {
                task.cancel();
                if (touched == null || touched.isEmpty()) {
                    done.complete(changed[0]);
                } else {
                    join(world, touched, journal, unsupported, () -> done.complete(changed[0]));
                }
            }
        }, 0L, 1L);
        return done;
    }

    private static void addWithNeighbours(Set<Pos> set, Edit e) {
        set.add(new Pos(e.x(), e.y(), e.z()));
        set.add(new Pos(e.x() + 1, e.y(), e.z()));
        set.add(new Pos(e.x() - 1, e.y(), e.z()));
        set.add(new Pos(e.x(), e.y(), e.z() + 1));
        set.add(new Pos(e.x(), e.y(), e.z() - 1));
        set.add(new Pos(e.x(), e.y() - 1, e.z()));
        set.add(new Pos(e.x(), e.y() + 1, e.z()));
    }

    /** Top-down, because the shape of a wall depends on the wall above it. */
    private void join(World world, Set<Pos> touched, List<Change> journal, List<Block> unsupported,
                      Runnable whenDone) {
        List<Pos> ordered = new ArrayList<>(touched);
        ordered.sort(Comparator.comparingInt(Pos::y).reversed());
        Iterator<Pos> it = ordered.iterator();
        String worldName = world.getName();
        Bukkit.getScheduler().runTaskTimer(plugin, task -> {
            for (int n = 0; it.hasNext() && n < JOINS_PER_TICK; n++) {
                Pos p = it.next();
                if (p.y() < world.getMinHeight() || p.y() >= world.getMaxHeight()) {
                    continue;
                }
                Block block = world.getBlockAt(p.x(), p.y(), p.z());
                if (!block.getType().isAir() && !block.getBlockData().isSupported(block)) {
                    unsupported.add(block);
                }
                BlockData joined = BlockConnector.connected(world, p.x(), p.y(), p.z());
                if (joined == null) {
                    continue;
                }
                if (journal != null) {
                    journal.add(new Change(worldName, p.x(), p.y(), p.z(), block.getBlockData()));
                }
                block.setBlockData(joined, false);
            }
            if (!it.hasNext()) {
                task.cancel();
                whenDone.run();
            }
        }, 1L, 1L);
    }
}
