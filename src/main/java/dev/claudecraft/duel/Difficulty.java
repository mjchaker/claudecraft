package dev.claudecraft.duel;

import org.bukkit.Material;

import java.util.Locale;

/** How well the bot fights. Speeds are blocks per tick, reach is blocks, damage is half-hearts. */
enum Difficulty {
    EASY(30, 0.17, 2.6, 26, 3.0, 0.60, 0, Material.WOODEN_SWORD, null),
    NORMAL(40, 0.23, 2.9, 17, 5.0, 0.80, 25, Material.IRON_SWORD, "CHAINMAIL"),
    HARD(40, 0.28, 3.0, 12, 7.0, 0.95, 50, Material.DIAMOND_SWORD, "IRON");

    /** The bot's health. More than a player's, so a fight lasts long enough to change tactics. */
    final double health;
    /** Walking speed when pressing forward. */
    final double speed;
    final double reach;
    /** Ticks between swings. */
    final int swingTicks;
    /** Damage before the player's armour. */
    final double damage;
    /** Chance that a swing in range lands. */
    final double accuracy;
    /** Percent chance to jump into a swing for a critical hit. */
    final int critPercent;
    final Material weapon;
    /** Armour set prefix, or null for none. */
    final String armour;

    Difficulty(double health, double speed, double reach, int swingTicks, double damage, double accuracy, int critPercent,
               Material weapon, String armour) {
        this.health = health;
        this.speed = speed;
        this.reach = reach;
        this.swingTicks = swingTicks;
        this.damage = damage;
        this.accuracy = accuracy;
        this.critPercent = critPercent;
        this.weapon = weapon;
        this.armour = armour;
    }

    String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    static Difficulty parse(String s) {
        for (Difficulty d : values()) {
            if (d.label().equalsIgnoreCase(s)) {
                return d;
            }
        }
        return null;
    }
}
