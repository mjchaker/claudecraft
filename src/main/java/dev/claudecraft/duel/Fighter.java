package dev.claudecraft.duel;

import org.bukkit.Difficulty;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.LivingEntity;
import org.bukkit.util.Vector;

import java.util.concurrent.ThreadLocalRandom;

/** Moves the bot's body and swings its weapon, one server tick at a time. Main thread only. */
final class Fighter {

    /** Ticks after being hit during which knockback carries the bot instead of its own steps. */
    private static final int STAGGER_TICKS = 7;
    private static final int MAX_DROP = 3;

    private final LivingEntity body;
    private final LivingEntity opponent;
    private final dev.claudecraft.duel.Difficulty skill;
    private int swingCooldown = 10;
    private int stagger;
    private int retreat;
    private int strafeTicks;
    private int strafeSide = 1;
    private boolean pendingCrit;

    Fighter(LivingEntity body, LivingEntity opponent, dev.claudecraft.duel.Difficulty skill) {
        this.body = body;
        this.opponent = opponent;
        this.skill = skill;
    }

    void wasHit() {
        stagger = STAGGER_TICKS;
    }

    /** Returns true if the bot landed a hit this tick. */
    boolean tick(Tactic tactic) {
        Location self = body.getLocation(), other = opponent.getLocation();
        Vector gap = other.toVector().subtract(self.toVector());
        double height = gap.getY();
        gap.setY(0);
        double distance = gap.length();
        Vector ahead = distance < 1e-3 ? new Vector(1, 0, 0) : gap.clone().multiply(1 / distance);

        face(self, other);
        if (stagger > 0) {
            stagger--;
        } else {
            move(tactic, self, ahead, distance);
        }
        return swing(tactic, distance, height);
    }

    private void face(Location self, Location other) {
        Vector look = opponent.getEyeLocation().toVector().subtract(body.getEyeLocation().toVector());
        if (look.lengthSquared() > 1e-6) {
            self.setDirection(look);
            body.setRotation(self.getYaw(), self.getPitch());
        }
    }

    private void move(Tactic tactic, Location self, Vector ahead, double distance) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (strafeTicks-- <= 0) {
            strafeTicks = 15 + random.nextInt(30);
            strafeSide = random.nextBoolean() ? 1 : -1;
        }
        double wanted = retreat > 0 ? 5.0 : tactic.distance;
        if (retreat > 0) {
            retreat--;
        }
        double forward = Math.clamp((distance - wanted) * 1.5, -0.8, 1.0);
        double sideways = distance < wanted + 2 ? tactic.strafe * strafeSide : 0;
        Vector step = ahead.clone().multiply(forward)
                .add(new Vector(-ahead.getZ(), 0, ahead.getX()).multiply(sideways));
        if (step.lengthSquared() > 1) {
            step.normalize();
        }
        step.multiply(skill.speed * tactic.pace);

        if (step.lengthSquared() > 1e-4 && !safe(self, step)) {
            strafeSide = -strafeSide;
            strafeTicks = 20;
            step.zero();
        }
        Vector velocity = body.getVelocity();
        boolean grounded = body.isOnGround();
        double up = velocity.getY();
        if (grounded && step.lengthSquared() > 1e-4 && blocked(self, step)) {
            up = 0.42;
        } else if (body.isInWater()) {
            up = 0.12;
        }
        // Steer less in the air, as a player does.
        double grip = grounded ? 1.0 : 0.3;
        body.setVelocity(new Vector(
                velocity.getX() + (step.getX() - velocity.getX()) * grip, up,
                velocity.getZ() + (step.getZ() - velocity.getZ()) * grip));
    }

    private boolean swing(Tactic tactic, double distance, double height) {
        if (swingCooldown > 0) {
            swingCooldown--;
        }
        boolean inReach = distance <= skill.reach && Math.abs(height) <= 2.0;
        if (swingCooldown > 0 || stagger > STAGGER_TICKS / 2 || !inReach || !body.hasLineOfSight(opponent)) {
            return false;
        }
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (!pendingCrit && body.isOnGround() && random.nextInt(100) < skill.critPercent) {
            pendingCrit = true;
            body.setVelocity(body.getVelocity().setY(0.42));
            swingCooldown = 8; // strike on the way down
            return false;
        }
        boolean crit = pendingCrit && !body.isOnGround() && body.getVelocity().getY() < 0;
        pendingCrit = false;
        swingCooldown = skill.swingTicks + random.nextInt(5);
        body.swingMainHand();
        if (tactic == Tactic.HIT_AND_RUN) {
            retreat = 16;
        }
        if (random.nextDouble() > skill.accuracy) {
            return false;
        }
        opponent.damage(forWorld(opponent.getWorld(), skill.damage * (crit ? 1.5 : 1.0)), body);
        return true;
    }

    /** Undoes the world difficulty's scaling, so the duel level alone decides how hard hits are. */
    private static double forWorld(World world, double damage) {
        if (world.getDifficulty() == Difficulty.EASY) {
            return damage <= 2 ? damage : (damage - 1) * 2;
        }
        return world.getDifficulty() == Difficulty.HARD ? damage / 1.5 : damage;
    }

    private boolean blocked(Location self, Vector step) {
        var hit = self.getWorld().rayTraceBlocks(self.clone().add(0, 0.3, 0), step.clone().normalize(), 0.9,
                FluidCollisionMode.NEVER, true);
        return hit != null;
    }

    /** False if the step leads over a long drop or into something that burns. */
    private boolean safe(Location self, Vector step) {
        Block feet = self.clone().add(step.clone().normalize().multiply(0.8)).getBlock();
        for (int down = -1; down <= MAX_DROP; down++) {
            Block b = feet.getRelative(0, -down, 0);
            Material m = b.getType();
            if (m == Material.LAVA || m == Material.FIRE || m == Material.SOUL_FIRE || m == Material.MAGMA_BLOCK
                    || m == Material.CAMPFIRE || m == Material.SOUL_CAMPFIRE) {
                return false;
            }
            if (down >= 0 && (!b.isPassable() || m == Material.WATER)) {
                return true;
            }
        }
        return false;
    }
}
