package dev.claudecraft.duel;

import dev.claudecraft.ClaudeCraftPlugin;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Runs duels between a player and the bot, one at a time. The bot fights with a body of its own,
 * so a duel does not disturb the builder. The plugin does the fighting; Claude only picks tactics
 * and talks, because a reply takes far longer than a swing. The blow that would kill either side
 * ends the duel instead, so nobody dies or drops items to the bot. Main thread only.
 */
public final class DuelManager implements Listener {

    private final ClaudeCraftPlugin plugin;
    private final DuelCoach coach;
    private final Map<UUID, Long> lastDuel = new HashMap<>();
    private Duel duel;
    private BukkitTask ticker;
    private boolean coachBusy;
    private int coachCalls;
    private int sinceCoach;
    /** Claude's latest lines, across duels, so it does not repeat itself. */
    private final Deque<String> recentLines = new ArrayDeque<>();

    public DuelManager(ClaudeCraftPlugin plugin) {
        this.plugin = plugin;
        this.coach = new DuelCoach(plugin);
    }

    // ------------------------------------------------------------------
    // Start and stop
    // ------------------------------------------------------------------

    /** Starts a duel at the player's own request. Returns an error message, or null on success. */
    public String challenge(Player player, String level) {
        Difficulty difficulty = Difficulty.parse(level);
        if (difficulty == null) {
            return "Pick a level: easy, normal or hard.";
        }
        if (!plugin.getConfig().getBoolean("duel.enabled", true)) {
            return "Duels are turned off on this server.";
        }
        if (duel != null) {
            return "I'm already in a duel. Try again when it's over.";
        }
        if (player.getGameMode() != GameMode.SURVIVAL && player.getGameMode() != GameMode.ADVENTURE) {
            return "Switch to survival mode first, or my hits won't count.";
        }
        if (player.getWorld().getDifficulty() == org.bukkit.Difficulty.PEACEFUL) {
            return "This world is set to peaceful, so my hits won't count.";
        }
        long wait = lastDuel.getOrDefault(player.getUniqueId(), 0L)
                + plugin.getConfig().getInt("duel.cooldown-seconds", 15) * 1000L - System.currentTimeMillis();
        if (wait > 0) {
            return "Catch your breath. You can duel again in " + (wait + 999) / 1000 + "s.";
        }
        return start(player, difficulty);
    }

    String start(LivingEntity player, Difficulty difficulty) {
        Location spot = findSpot(player.getLocation());
        if (spot == null) {
            return "There isn't enough open ground here for a duel.";
        }
        LivingEntity body = spawnBody(spot, difficulty);
        duel = new Duel(this, player, body, difficulty,
                Math.max(30, plugin.getConfig().getInt("duel.time-limit-seconds", 180)));
        coachBusy = false;
        coachCalls = 0;
        sinceCoach = 0;
        plugin.bots().broadcast(player.getName() + " challenged me to a duel on " + difficulty.label() + "!");
        consultCoach("The duel is about to begin.");
        ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        return null;
    }

    /** Ends the player's duel as a forfeit. Returns an error message, or null on success. */
    public String forfeit(Player player) {
        if (duel == null || duel.player != player) {
            return "You're not in a duel.";
        }
        finish(Duel.Result.FORFEIT, null);
        return null;
    }

    public void shutdown() {
        if (duel != null) {
            cleanUp();
        }
    }

    private void tick() {
        Duel current = duel;
        if (current == null) {
            return;
        }
        current.tick();
        int every = Math.max(3, plugin.getConfig().getInt("duel.tactics-seconds", 4)) * 20;
        if (duel == current && current.started() && ++sinceCoach >= every) {
            consultCoach("The fight is on.");
        }
    }

    void finish(Duel.Result result, String message) {
        Duel ended = duel;
        if (ended == null) {
            return;
        }
        String name = ended.player.getName();
        String text = message != null ? message : switch (result) {
            case PLAYER_WON -> name + " beat me on " + ended.difficulty.label() + " in "
                    + ended.fightSeconds() + " seconds. Well fought!";
            case BOT_WON -> "I beat " + name + " on " + ended.difficulty.label() + " in "
                    + ended.fightSeconds() + " seconds. Good game!";
            case FORFEIT -> name + " left the duel, so I win this one.";
            case DRAW -> "Time's up! " + name + " and I call it a draw.";
        };
        cleanUp();
        title(ended, switch (result) {
            case PLAYER_WON -> ChatColor.GREEN + "You win!";
            case BOT_WON, FORFEIT -> ChatColor.RED + "You lose";
            case DRAW -> "Draw";
        });
        plugin.bots().broadcast(text);
    }

    private void cleanUp() {
        Duel ended = duel;
        duel = null;
        if (ticker != null) {
            ticker.cancel();
            ticker = null;
        }
        lastDuel.put(ended.player.getUniqueId(), System.currentTimeMillis());
        ended.body.remove();
        ended.restorePlayer();
    }

    boolean active() {
        return duel != null;
    }

    void title(Duel d, String text) {
        if (d.player instanceof Player p) {
            p.sendTitle(text, "", 0, 18, 6);
        }
    }

    // ------------------------------------------------------------------
    // The bot's body
    // ------------------------------------------------------------------

    /** Open, solid ground a few blocks from the player, straight ahead if possible. */
    private static Location findSpot(Location from) {
        Vector ahead = from.getDirection().setY(0);
        ahead = ahead.lengthSquared() < 0.01 ? new Vector(1, 0, 0) : ahead.normalize();
        for (double distance = 6; distance >= 3; distance--) {
            for (int turn = 0; turn < 8; turn++) {
                Vector way = ahead.clone().rotateAroundY(Math.PI / 4 * turn).multiply(distance);
                Block feet = from.clone().add(way).getBlock();
                for (int dy : new int[] {0, 1, -1, 2, -2}) {
                    Block b = feet.getRelative(0, dy, 0);
                    if (clear(b) && clear(b.getRelative(0, 1, 0)) && b.getRelative(0, -1, 0).getType().isSolid()) {
                        Location spot = b.getLocation().add(0.5, 0, 0.5);
                        return spot.setDirection(from.toVector().subtract(spot.toVector()));
                    }
                }
            }
        }
        return null;
    }

    private static boolean clear(Block b) {
        return b.isPassable() && !b.isLiquid() && b.getType() != Material.FIRE && b.getType() != Material.SOUL_FIRE;
    }

    private LivingEntity spawnBody(Location spot, Difficulty difficulty) {
        LivingEntity body = (LivingEntity) spot.getWorld().spawnEntity(spot, EntityType.MANNEQUIN);
        body.setCustomName(ChatColor.GOLD + plugin.bots().botName());
        body.setCustomNameVisible(true);
        body.setPersistent(false);
        body.setCanPickupItems(false);
        if (body instanceof Mannequin mannequin) {
            mannequin.setImmovable(false);
            hideDescription(mannequin);
        }
        var maxHealth = body.getAttribute(Attribute.MAX_HEALTH);
        if (maxHealth != null) {
            maxHealth.setBaseValue(difficulty.health);
            body.setHealth(difficulty.health);
        }
        EntityEquipment gear = body.getEquipment();
        if (gear != null) {
            gear.setItemInMainHand(new ItemStack(difficulty.weapon));
            if (difficulty.armour != null) {
                gear.setHelmet(armour(difficulty, "HELMET"));
                gear.setChestplate(armour(difficulty, "CHESTPLATE"));
                gear.setLeggings(armour(difficulty, "LEGGINGS"));
                gear.setBoots(armour(difficulty, "BOOTS"));
            }
        }
        return body;
    }

    /**
     * Hides the "NPC" label under the name. Spigot and Paper have different methods for this (on
     * Paper a null description hides it), so neither can be called directly.
     */
    private void hideDescription(Mannequin mannequin) {
        try {
            for (var method : Mannequin.class.getMethods()) {
                if (method.getName().equals("setHideDescription")) {
                    method.invoke(mannequin, true);
                    return;
                }
            }
            for (var method : Mannequin.class.getMethods()) {
                if (method.getName().equals("setDescription")) {
                    method.invoke(mannequin, (Object) null);
                    return;
                }
            }
        } catch (ReflectiveOperationException e) {
            plugin.getLogger().fine("Could not hide the duel body's description: " + e);
        }
    }

    private static ItemStack armour(Difficulty d, String piece) {
        return new ItemStack(Material.valueOf(d.armour + "_" + piece));
    }

    // ------------------------------------------------------------------
    // Claude's part
    // ------------------------------------------------------------------

    private void consultCoach(String moment) {
        sinceCoach = 0;
        Duel current = duel;
        if (coachBusy || !plugin.getConfig().getBoolean("duel.claude-tactics", true)) {
            if (!coachBusy) {
                current.setTactic(randomTactic());
            }
            return;
        }
        if (coachCalls >= Math.max(0, plugin.getConfig().getInt("duel.max-calls", 20))) {
            current.setTactic(randomTactic());
            return;
        }
        coachBusy = true;
        coachCalls++;
        String opponent = current.player.getName(), situation = moment + " " + current.describe()
                + (recentLines.isEmpty() ? "" : " Lines you already used, so say something different: "
                        + String.join(" | ", recentLines));
        plugin.executor().submit(() -> {
            DuelCoach.Advice advice = null;
            try {
                advice = coach.ask(opponent, situation);
            } catch (Throwable e) {
                if (plugin.isEnabled()) {
                    plugin.getLogger().warning("Duel tactics request failed: " + e);
                }
            }
            DuelCoach.Advice answer = advice;
            if (plugin.isEnabled()) {
                Bukkit.getScheduler().runTask(plugin, () -> apply(current, answer));
            }
        });
    }

    private void apply(Duel asked, DuelCoach.Advice advice) {
        if (duel != asked) {
            return; // that duel is over
        }
        coachBusy = false;
        asked.setTactic(advice == null || advice.tactic() == null ? randomTactic() : advice.tactic());
        if (advice != null && advice.line() != null) {
            recentLines.addLast(advice.line());
            if (recentLines.size() > 8) {
                recentLines.removeFirst();
            }
            plugin.bots().broadcast(advice.line());
        }
    }

    private static Tactic randomTactic() {
        return Tactic.values()[ThreadLocalRandom.current().nextInt(Tactic.values().length)];
    }

    // ------------------------------------------------------------------
    // Rules
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (duel == null) {
            return;
        }
        Entity hurt = event.getEntity();
        Entity by = event instanceof EntityDamageByEntityEvent e ? attacker(e.getDamager()) : null;
        if (hurt == duel.body) {
            if (!duel.started() || (by != null && by != duel.player)) {
                event.setCancelled(true); // outsiders can't join in
            }
        } else if (hurt == duel.player && by == duel.body && !duel.started()) {
            event.setCancelled(true);
        }
    }

    /** Runs last, when armour, shields and other plugins have settled the final damage. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSettledDamage(EntityDamageEvent event) {
        if (duel == null) {
            return;
        }
        Entity hurt = event.getEntity();
        Entity by = event instanceof EntityDamageByEntityEvent e ? attacker(e.getDamager()) : null;
        if (hurt == duel.body) {
            if (by == duel.player) {
                duel.botWasHit();
            }
            if (event.getFinalDamage() >= duel.body.getHealth()) {
                event.setCancelled(true);
                finish(Duel.Result.PLAYER_WON, null);
            }
        } else if (hurt == duel.player && by == duel.body && event.getFinalDamage() >= duel.player.getHealth()) {
            event.setCancelled(true);
            finish(Duel.Result.BOT_WON, null);
        }
    }

    private static Entity attacker(Entity damager) {
        return damager instanceof Projectile p && p.getShooter() instanceof Entity shooter ? shooter : damager;
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        if (duel != null && event.getEntity() == duel.player) {
            finish(Duel.Result.FORFEIT, event.getEntity().getName() + " died to something else, so the duel is over.");
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        if (duel != null && event.getPlayer() == duel.player) {
            finish(Duel.Result.FORFEIT, null);
        }
    }
}
