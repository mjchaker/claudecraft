package dev.claudecraft.duel;

import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;

/** One fight: its state and tick-by-tick progress. Main thread only, except where noted. */
final class Duel {

    enum Result { PLAYER_WON, BOT_WON, FORFEIT, DRAW }

    private static final int COUNTDOWN_TICKS = 60;
    /** How far the player may go from where the duel began before it counts as leaving. */
    private static final double LEASH = 40;

    final LivingEntity player;
    final LivingEntity body;
    final Difficulty difficulty;
    private final DuelManager manager;
    private final Fighter fighter;
    private final Location origin;
    private final int timeLimitTicks;
    private final double healthBefore;
    private final int foodBefore;
    private final float saturationBefore;
    private volatile Tactic tactic = Tactic.CIRCLE;
    private int ticks;
    int botHits;
    int playerHits;

    Duel(DuelManager manager, LivingEntity player, LivingEntity body, Difficulty difficulty, int timeLimitSeconds) {
        this.manager = manager;
        this.player = player;
        this.body = body;
        this.difficulty = difficulty;
        this.fighter = new Fighter(body, player, difficulty);
        this.origin = player.getLocation();
        this.timeLimitTicks = COUNTDOWN_TICKS + timeLimitSeconds * 20;
        this.healthBefore = player.getHealth();
        this.foodBefore = player instanceof Player p ? p.getFoodLevel() : 0;
        this.saturationBefore = player instanceof Player p ? p.getSaturation() : 0;
    }

    void tick() {
        if (!body.isValid()) {
            manager.finish(Result.DRAW, "The duel is off: my body disappeared.");
            return;
        }
        if (!player.isValid() || player.getWorld() != body.getWorld()
                || player.getLocation().distanceSquared(origin) > LEASH * LEASH) {
            manager.finish(Result.FORFEIT, null);
            return;
        }
        if (ticks < COUNTDOWN_TICKS) {
            if (ticks % 20 == 0) {
                manager.title(this, String.valueOf(3 - ticks / 20));
            }
            ticks++;
            return;
        }
        if (ticks == COUNTDOWN_TICKS) {
            manager.title(this, "Fight!");
        }
        if (++ticks > timeLimitTicks) {
            manager.finish(Result.DRAW, null);
            return;
        }
        if (fighter.tick(tactic)) {
            botHits++;
        }
    }

    boolean started() {
        return ticks > COUNTDOWN_TICKS;
    }

    int fightSeconds() {
        return Math.max(0, ticks - COUNTDOWN_TICKS) / 20;
    }

    void botWasHit() {
        playerHits++;
        fighter.wasHit();
    }

    /** Safe from any thread. */
    void setTactic(Tactic next) {
        tactic = next;
    }

    Tactic tactic() {
        return tactic;
    }

    /** Puts the player back as they were before the duel, unless they really died. */
    void restorePlayer() {
        if (player.isDead()) {
            return;
        }
        var max = player.getAttribute(Attribute.MAX_HEALTH);
        player.setHealth(Math.min(healthBefore, max == null ? 20 : max.getValue()));
        player.setFireTicks(0);
        if (player instanceof Player p) {
            p.setFoodLevel(foodBefore);
            p.setSaturation(saturationBefore);
        }
    }

    /** What Claude is told about the fight. */
    String describe() {
        return String.format(java.util.Locale.ROOT,
                "Difficulty: %s. Fight time: %ds. Your health: %.0f of %.0f. Opponent's health: %.0f. "
                        + "Hits you landed: %d. Hits you took: %d. Distance: %.1f blocks. Your current tactic: %s.",
                difficulty.label(), fightSeconds(), body.getHealth(), difficulty.health, player.getHealth(), botHits, playerHits,
                player.getWorld() == body.getWorld() ? player.getLocation().distance(body.getLocation()) : 0, tactic);
    }
}
