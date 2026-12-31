package dev.claudecraft.bot;

import dev.claudecraft.ClaudeCraftPlugin;
import dev.claudecraft.util.ChatText;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Owns the bot entity, the currently running agent task, and the undo journal
 * of the last finished task.
 */
public final class BotManager {

    private final ClaudeCraftPlugin plugin;
    private final BlockEditor editor;
    private UUID botId;
    private volatile BotAgent agent;
    private volatile List<BlockEditor.Change> lastJournal = List.of();
    private boolean undoRunning;

    public BotManager(ClaudeCraftPlugin plugin) {
        this.plugin = plugin;
        this.editor = new BlockEditor(plugin);
    }

    // ------------------------------------------------------------------
    // Entity lifecycle (main thread only)
    // ------------------------------------------------------------------

    public LivingEntity getBot() {
        if (botId == null) {
            return null;
        }
        Entity e = Bukkit.getEntity(botId);
        return (e instanceof LivingEntity living && living.isValid()) ? living : null;
    }

    public String spawn(Player near) {
        if (getBot() != null) {
            return "The bot is already spawned. Use /bot despawn first.";
        }
        EntityType type;
        try {
            type = EntityType.valueOf(plugin.getConfig().getString("bot.entity-type", "VILLAGER")
                    .trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            type = EntityType.VILLAGER;
        }
        Vector facing = near.getLocation().getDirection().setY(0);
        if (facing.lengthSquared() < 0.01) {
            facing = new Vector(1, 0, 0);
        }
        Location loc = near.getLocation().clone().add(facing.normalize().multiply(2.0));
        loc.setY(near.getLocation().getY());
        Entity entity = near.getWorld().spawnEntity(loc, type);
        if (!(entity instanceof LivingEntity living)) {
            entity.remove();
            return "Configured bot.entity-type is not a living entity.";
        }
        living.setCustomName(botDisplayName());
        living.setCustomNameVisible(true);
        living.setInvulnerable(true);
        living.setSilent(true);
        living.setPersistent(true);
        living.setCollidable(false);
        living.setGravity(false);
        if (living instanceof Mob mob) {
            mob.setAI(false);
            mob.setRemoveWhenFarAway(false);
        }
        botId = living.getUniqueId();
        broadcast("Reporting for duty! Give me a task with /bot task <description>.");
        return null;
    }

    public String despawn() {
        stopTask();
        LivingEntity bot = getBot();
        if (bot == null) {
            botId = null;
            return "No bot is spawned.";
        }
        bot.remove();
        botId = null;
        return null;
    }

    // ------------------------------------------------------------------
    // Tasks
    // ------------------------------------------------------------------

    public String startTask(CommandSender requester, String task) {
        if (getBot() == null) {
            return "Spawn the bot first with /bot spawn.";
        }
        if (agent != null) {
            return "The bot is already working on a task. Use /bot stop first.";
        }
        if (undoRunning) {
            return "The bot is still reverting its last task; try again in a moment.";
        }
        String requesterInfo = requester.getName();
        if (requester instanceof Player p) {
            Location l = p.getLocation();
            requesterInfo += " (standing at x=" + l.getBlockX() + " y=" + l.getBlockY() + " z=" + l.getBlockZ() + ")";
        }
        BotTools tools = new BotTools(plugin, this, editor);
        agent = new BotAgent(plugin, plugin.llm(), this, tools, task, requesterInfo, () -> {
            if (undoEnabled()) {
                lastJournal = tools.journal();
            }
            agent = null;
        });
        plugin.executor().submit(agent);
        return null;
    }

    public String stopTask() {
        BotAgent running = agent;
        if (running == null) {
            return "The bot is not working on anything.";
        }
        running.cancel();
        return null;
    }

    /** Reverts every block the last finished task changed, newest change first. Main thread only. */
    public String undoLastTask() {
        if (!undoEnabled()) {
            return "Undo is disabled in the config (bot.undo).";
        }
        if (agent != null) {
            return "The bot is still working; use /bot stop first, then undo when it has finished.";
        }
        if (undoRunning) {
            return "An undo is already in progress.";
        }
        List<BlockEditor.Change> journal = lastJournal;
        if (journal.isEmpty()) {
            return "Nothing to undo.";
        }
        World world = Bukkit.getWorld(journal.get(0).world());
        if (world == null) {
            lastJournal = List.of();
            return "The world the last task built in is no longer loaded.";
        }
        List<BlockEditor.Edit> edits = new ArrayList<>(journal.size());
        for (int i = journal.size() - 1; i >= 0; i--) {
            BlockEditor.Change c = journal.get(i);
            edits.add(new BlockEditor.Edit(c.x(), c.y(), c.z(), c.before()));
        }
        lastJournal = List.of();
        undoRunning = true;
        LivingEntity bot = getBot();
        Location soundAt = bot == null ? null : bot.getLocation();
        editor.apply(world, edits, blocksPerTick(), null, false, soundAt, Sound.BLOCK_STONE_BREAK)
                .whenComplete((count, error) -> {
                    undoRunning = false;
                    if (error != null) {
                        plugin.getLogger().warning("Undo failed: " + error);
                        broadcast("I couldn't finish reverting my last task.");
                    } else {
                        broadcast("Reverted " + count + " blocks from my last task.");
                    }
                });
        return null;
    }

    public String status() {
        LivingEntity bot = getBot();
        if (bot == null) {
            return "Bot: not spawned.";
        }
        Location l = bot.getLocation();
        String pos = "x=" + l.getBlockX() + " y=" + l.getBlockY() + " z=" + l.getBlockZ();
        BotAgent running = agent;
        if (running != null) {
            return "Bot: spawned at " + pos + ", working on: " + running.task()
                    + " (step " + running.iteration() + "/" + running.maxIterations()
                    + ", " + running.elapsedSeconds() + "s elapsed)";
        }
        String undo = lastJournal.isEmpty() ? "" : " " + lastJournal.size() + " block changes can be undone.";
        return "Bot: spawned at " + pos + ", idle." + undo;
    }

    public void shutdown() {
        BotAgent running = agent;
        if (running != null) {
            running.cancel();
        }
        LivingEntity bot = getBot();
        if (bot != null) {
            bot.remove();
        }
        botId = null;
    }

    // ------------------------------------------------------------------
    // Chat + config helpers
    // ------------------------------------------------------------------

    public void botSay(String message) {
        broadcast(message);
    }

    /** Thread-safe broadcast with the bot's chat prefix. */
    public void broadcast(String message) {
        String text = ChatText.plain(message);
        if (text.isEmpty()) {
            return;
        }
        String prefix = ChatColor.GOLD + "<" + botName() + "> " + ChatColor.RESET;
        Runnable send = () -> text.lines().forEach(line -> Bukkit.broadcastMessage(prefix + line.trim()));
        if (Bukkit.isPrimaryThread()) {
            send.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, send);
        }
    }

    public String botName() {
        return plugin.getConfig().getString("bot.name", "Claude");
    }

    private String botDisplayName() {
        return ChatColor.GOLD + botName() + ChatColor.YELLOW + " (AI)";
    }

    public int maxBuildRadius() {
        return plugin.getConfig().getInt("bot.max-build-radius", 48);
    }

    public int maxBlocksPerTask() {
        return plugin.getConfig().getInt("bot.max-blocks-per-task", 5000);
    }

    public boolean allowBreaking() {
        return plugin.getConfig().getBoolean("bot.allow-breaking", true);
    }

    public int blocksPerTick() {
        return Math.max(1, plugin.getConfig().getInt("bot.blocks-per-tick", 100));
    }

    public int observeRadius() {
        return plugin.getConfig().getInt("bot.observe-radius", 10);
    }

    public boolean undoEnabled() {
        return plugin.getConfig().getBoolean("bot.undo", true);
    }
}
