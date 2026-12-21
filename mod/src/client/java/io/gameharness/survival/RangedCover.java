package io.gameharness.survival;

import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A firing line can outlive sight of the shooter. Only the bearing is needed
 * to put a block between the player and the next volley. */
final class RangedCover {
    private BlockPos attempt;
    private int started;

    void reset() { attempt = null; }

    /** Give each new face time to acquire. Don't spend the budget of a new
     * stance or of the upper panel trying to place the lower one. */
    boolean allow(BlockPos target, int tick) {
        if (!target.equals(attempt) || tick - started >= 60) {
            attempt = target;
            started = tick;
        }
        return tick - started < 24;
    }

    static BlockPos wall(BlockPos feet, Vec3d source) {
        double dx = source.x - (feet.getX() + .5);
        double dz = source.z - (feet.getZ() + .5);
        Direction side = Math.abs(dx) >= Math.abs(dz)
            ? (dx >= 0 ? Direction.EAST : Direction.WEST)
            : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
        return feet.offset(side);
    }

    /** With no placement face over a drop, back into a single dry recess.
     * The old tread can then anchor a wall. Never dig down or into the shot. */
    static BlockPos recess(BlockPos feet, Vec3d source, CombatPlanner.CellProbe probe) {
        BlockPos front = wall(feet, source);
        BlockPos back = feet.add(feet.subtract(front));
        if (probe.probe(feet.getX(), feet.getY() - 1, feet.getZ()) != CombatPlanner.CellKind.SOLID
                || probe.probe(back.getX(), back.getY() - 1, back.getZ()) != CombatPlanner.CellKind.SOLID) return null;
        var low = probe.probe(back.getX(), back.getY(), back.getZ());
        var high = probe.probe(back.getX(), back.getY() + 1, back.getZ());
        if (low != CombatPlanner.CellKind.PASSABLE && low != CombatPlanner.CellKind.SOLID) return null;
        if (high == CombatPlanner.CellKind.SOLID) return back.up();
        return high == CombatPlanner.CellKind.PASSABLE && low == CombatPlanner.CellKind.SOLID ? back : null;
    }

    /** On a cliff the floor may be absent over water. A neighboring visible
     * wall can support the head panel directly. Then it can support the sill. */
    static BlockPos next(BlockPos wall, int height, Predicate<BlockPos> solid,
                         Predicate<BlockPos> placeable, Predicate<BlockPos> dry) {
        for (int i = 0; i < height; i++) {
            BlockPos pos = wall.up(i);
            if (!solid.test(pos) && placeable.test(pos)) return pos;
        }
        if (!solid.test(wall) && dry.test(wall.down()) && placeable.test(wall.down())) return wall.down();
        return null;
    }
}
