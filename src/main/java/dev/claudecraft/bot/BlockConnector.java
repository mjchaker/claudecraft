package dev.claudecraft.bot;

import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockSupport;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.MultipleFacing;
import org.bukkit.block.data.type.Gate;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.block.data.type.Wall;
import org.bukkit.util.BoundingBox;

import java.util.Collection;

/**
 * Works out how a fence, pane, wall, gate or stair should join its neighbours.
 *
 * <p>The bot writes blocks with physics off (so sand does not fall and torches do not pop
 * mid-build), which also skips the shape updates a player's placement would trigger. This
 * applies the same joining rules without any other side effects. Main thread only.
 */
final class BlockConnector {

    private static final BlockFace[] SIDES = {BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST};

    private static final double EPSILON = 1e-6;

    private BlockConnector() {}

    /** The joined version of the block's state, or null if it is already right or never joins. */
    static BlockData connected(World world, int x, int y, int z) {
        if (y < world.getMinHeight() || y >= world.getMaxHeight()) {
            return null;
        }
        Block block = world.getBlockAt(x, y, z);
        Material type = block.getType();
        if (type.isAir()) {
            return null;
        }
        BlockData before = block.getBlockData();
        BlockData data = before.clone();
        if (data instanceof Stairs stairs) {
            stairs.setShape(stairShape(block, stairs));
        } else if (data instanceof Wall wall) {
            joinWall(block, wall);
        } else if (data instanceof Gate gate) {
            BlockFace side = clockwise(gate.getFacing());
            gate.setInWall(block.getRelative(side).getBlockData() instanceof Wall
                    || block.getRelative(side.getOppositeFace()).getBlockData() instanceof Wall);
        } else if (data instanceof MultipleFacing facing && (isFence(type) || isPane(type))) {
            for (BlockFace side : SIDES) {
                facing.setFace(side, joins(type, block.getRelative(side), side));
            }
        } else {
            return null;
        }
        return data.equals(before) ? null : data;
    }

    private static boolean isFence(Material m) {
        return m.name().endsWith("_FENCE");
    }

    private static boolean isPane(Material m) {
        return m.name().endsWith("GLASS_PANE") || m.name().endsWith("_BARS");
    }

    /** Whether a fence, pane or wall of type {@code self} joins {@code other}, which lies towards {@code side}. */
    private static boolean joins(Material self, Block other, BlockFace side) {
        Material m = other.getType();
        if (m.isAir()) {
            return false;
        }
        BlockData data = other.getBlockData();
        if (isFence(self)) {
            if (isFence(m)) {
                return (self == Material.NETHER_BRICK_FENCE) == (m == Material.NETHER_BRICK_FENCE);
            }
        } else if (isPane(m) || data instanceof Wall) {
            return true;
        }
        if (data instanceof Gate gate && !isPane(self)) {
            return gate.getFacing().getModX() == 0 ? side.getModX() != 0 : side.getModZ() != 0;
        }
        return !neverJoins(m) && data.isFaceSturdy(side.getOppositeFace(), BlockSupport.FULL);
    }

    /** Full blocks that the game deliberately leaves unjoined. */
    private static boolean neverJoins(Material m) {
        String n = m.name();
        return n.endsWith("_LEAVES") || n.endsWith("SHULKER_BOX") || m == Material.BARRIER
                || m == Material.PUMPKIN || m == Material.CARVED_PUMPKIN
                || m == Material.JACK_O_LANTERN || m == Material.MELON;
    }

    private static void joinWall(Block block, Wall wall) {
        Block above = block.getRelative(BlockFace.UP);
        for (BlockFace side : SIDES) {
            Wall.Height height = Wall.Height.NONE;
            if (joins(block.getType(), block.getRelative(side), side)) {
                height = coversTop(above, side) ? Wall.Height.TALL : Wall.Height.LOW;
            }
            wall.setHeight(side, height);
        }
        wall.setUp(hasPost(wall, above));
    }

    /**
     * Whether the underside of {@code above} covers the arm of a wall towards {@code side}, or
     * its post if {@code side} is SELF. The arm strip includes the post. Samples points across it.
     */
    private static boolean coversTop(Block above, BlockFace side) {
        if (above.getType().isAir()) {
            return false;
        }
        double reach = side == BlockFace.SELF ? 1 / 16.0 : 0.5;
        Collection<BoundingBox> boxes = above.getCollisionShape().getBoundingBoxes();
        for (int i = 0; i <= 4; i++) {
            double along = -1 / 16.0 + (reach + 1 / 16.0) * i / 4;
            for (double across = -1 / 16.0; across <= 1 / 16.0; across += 1 / 16.0) {
                double x = 0.5 + (side.getModX() != 0 ? side.getModX() * along : across);
                double z = 0.5 + (side.getModX() != 0 ? across : side == BlockFace.SELF ? along : side.getModZ() * along);
                if (boxes.stream().noneMatch(b -> b.getMinY() < EPSILON
                        && x > b.getMinX() - EPSILON && x < b.getMaxX() + EPSILON
                        && z > b.getMinZ() - EPSILON && z < b.getMaxZ() + EPSILON)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean hasPost(Wall wall, Block above) {
        if (above.getBlockData() instanceof Wall aboveWall && aboveWall.isUp()) {
            return true;
        }
        Wall.Height n = wall.getHeight(BlockFace.NORTH), s = wall.getHeight(BlockFace.SOUTH);
        Wall.Height e = wall.getHeight(BlockFace.EAST), w = wall.getHeight(BlockFace.WEST);
        Wall.Height none = Wall.Height.NONE;
        boolean isolated = n == none && s == none && e == none && w == none;
        if (isolated || (n == none) != (s == none) || (e == none) != (w == none)) {
            return true;
        }
        if ((n == Wall.Height.TALL && s == Wall.Height.TALL) || (e == Wall.Height.TALL && w == Wall.Height.TALL)) {
            return false;
        }
        return Tag.WALL_POST_OVERRIDE.isTagged(above.getType()) || coversTop(above, BlockFace.SELF);
    }

    private static Stairs.Shape stairShape(Block block, Stairs self) {
        BlockFace facing = self.getFacing();
        if (block.getRelative(facing).getBlockData() instanceof Stairs front && front.getHalf() == self.getHalf()) {
            BlockFace f = front.getFacing();
            if (perpendicular(f, facing) && canTurn(block, self, f.getOppositeFace())) {
                return f == counterClockwise(facing) ? Stairs.Shape.OUTER_LEFT : Stairs.Shape.OUTER_RIGHT;
            }
        }
        if (block.getRelative(facing.getOppositeFace()).getBlockData() instanceof Stairs back
                && back.getHalf() == self.getHalf()) {
            BlockFace f = back.getFacing();
            if (perpendicular(f, facing) && canTurn(block, self, f)) {
                return f == counterClockwise(facing) ? Stairs.Shape.INNER_LEFT : Stairs.Shape.INNER_RIGHT;
            }
        }
        return Stairs.Shape.STRAIGHT;
    }

    /** A stair stays straight where it continues a run of matching stairs. */
    private static boolean canTurn(Block block, Stairs self, BlockFace side) {
        return !(block.getRelative(side).getBlockData() instanceof Stairs s
                && s.getFacing() == self.getFacing() && s.getHalf() == self.getHalf());
    }

    private static boolean perpendicular(BlockFace a, BlockFace b) {
        return (a.getModX() == 0) != (b.getModX() == 0);
    }

    private static BlockFace clockwise(BlockFace f) {
        return switch (f) {
            case NORTH -> BlockFace.EAST;
            case EAST -> BlockFace.SOUTH;
            case SOUTH -> BlockFace.WEST;
            default -> BlockFace.NORTH;
        };
    }

    private static BlockFace counterClockwise(BlockFace f) {
        return clockwise(f).getOppositeFace();
    }
}
