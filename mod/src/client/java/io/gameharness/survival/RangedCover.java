package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A firing line can outlive sight of the shooter. Only the bearing is needed
 * to put a block between the player and the next volley. */
final class RangedCover {
    private final Map<BlockPos, Integer> attempts = new HashMap<>();
    private BlockPos stance;
    private int lastContact;

    void reset() {
        stance = null;
        attempts.clear();
    }

    /** Another volley is not a new placement face. Keep failed panels out
     * of both placement paths until we move or the encounter ends. */
    void observe(BlockPos feet, int tick, boolean contact) {
        if (!feet.equals(stance) || tick - lastContact > 90) {
            attempts.clear();
            stance = feet;
        }
        if (contact) lastContact = tick;
    }

    boolean available(BlockPos target, int tick) {
        return tick - attempts.getOrDefault(target, tick) < 24;
    }

    boolean allow(BlockPos target, int tick) {
        attempts.putIfAbsent(target, tick);
        return available(target, tick);
    }

    /** A player at the edge of a slot can get behind the jamb or the lip
     * without a complete block of runway. Sample actual shield-walking keys,
     * including the part of a stride before the first block boundary. */
    static Approach screenedStep(Vec3d pos, float yaw, List<ThreatInfo> threats, CellProbe probe,
                                 Predicate<BlockPos> wall, RetreatCourse course) {
        if (threats.size() != 1) return null;
        var shooter = threats.getFirst();
        if (shooter.occluded() || !shooter.firingLine() || shooter.dist() <= 3.2
                || shooter.kind() != ThreatKind.SKELETON && shooter.kind() != ThreatKind.BLAZE) return null;
        var feet = BlockPos.ofFloored(pos);
        int x = feet.getX(), y = feet.getY(), z = feet.getZ();
        if (dryStep(probe, x, y, z, x, z) != y || ShieldRetreat.screened(pos, shooter, wall)) return null;
        Approach best = null;
        double score = Double.NEGATIVE_INFINITY;
        double gap = Math.hypot(pos.x - shooter.x(), pos.z - shooter.z());
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(yaw + 45 * i);
            double dx = -Math.sin(angle), dz = Math.cos(angle);
            if (course.blocked(dx, dz)) continue;
            for (double d = .25; d <= 1.25; d += .25) {
                Vec3d next = pos.add(dx * d, 0, dz * d);
                int bx = (int) Math.floor(next.x), bz = (int) Math.floor(next.z);
                if (Math.abs(bx - x) > 1 || Math.abs(bz - z) > 1 || dryStep(probe, x, y, z, bx, bz) != y) break;
                double gain = Math.hypot(next.x - shooter.x(), next.z - shooter.z()) - gap;
                if (gain < -.15) break;
                if (!ShieldRetreat.screened(next, shooter, wall)) continue;
                if (gain * .3 - d > score) {
                    score = gain * .3 - d;
                    best = new Approach(dx, dz, false, false);
                }
                break;
            }
        }
        return best;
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
