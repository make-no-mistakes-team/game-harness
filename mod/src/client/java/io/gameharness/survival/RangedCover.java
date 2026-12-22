package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A firing line can outlive sight of the shooter. Only the bearing is needed
 * to put a block between the player and the next volley. */
final class RangedCover {
    private final Map<BlockPos, Integer> attempts = new HashMap<>();
    private BlockPos stance;
    private int lastContact;
    private BlockPos paidWall;
    private int paidAt;

    void reset() {
        stance = paidWall = null;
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

    /** A pinned timer can outlive the firing pose. Do not open the pack
     * for a wall that the placement controller would refuse to build. */
    static boolean needsBlocks(List<ThreatInfo> threats, boolean shield, boolean trapped) {
        var shooter = firingThreat(threats);
        return shooter != null && shooter.dist() >= 3.2
            && (shooter.kind() != ThreatKind.BLAZE || !shield || trapped);
    }

    /** A recent occlusion can justify taking a bite before a long retreat
     * only behind a real corner. Require a solid screen across both
     * shoulders and a safe stance, even when the last shot is over. */
    static boolean protectedMeal(Vec3d pos, List<ThreatInfo> hazards, CellProbe probe,
                                 Predicate<BlockPos> wall) {
        var feet = groundedFeet(pos, probe);
        if (Math.abs(pos.y - feet.getY()) > .2
                || dryStep(probe, feet.getX(), feet.getY(), feet.getZ(), feet.getX(), feet.getZ()) != feet.getY()
                || !clearBody(probe, pos, feet.getY())) return false;
        boolean screened = false;
        for (var t : hazards) {
            if (t.blastRisk() || t.tridentRisk() || t.dist() <= 5) return false;
            if (!t.firingLine()) {
                if (t.dist() <= 11) return false;
                continue;
            }
            if (!t.occluded() || t.memoryAgeTicks() < 3 || t.memoryAgeTicks() > 24) return false;
            double x = t.x() - pos.x, z = t.z() - pos.z;
            double scale = .32 / Math.max(.01, Math.hypot(x, z));
            if (!ShieldRetreat.screened(pos, t, wall)
                    || !ShieldRetreat.screened(pos.add(-z * scale, 0, x * scale), t, wall)
                    || !ShieldRetreat.screened(pos.add(z * scale, 0, -x * scale), t, wall)) return false;
            screened = true;
        }
        return screened;
    }

    static boolean material(ItemStack stack) {
        return !stack.isEmpty() && Motor.isNonFlammableScaffoldItem(stack.getItem()) && Motor.isShelterBlock(stack);
    }

    /** Finish a working column. A sidestep or a different member of the
     * same volley must not buy another disconnected row of toe blocks. */
    boolean canBuild(BlockPos wall, int tick) {
        return paidWall == null || paidWall.equals(wall) || paidWall.getSquaredDistance(wall) > 16 || tick - paidAt >= 120;
    }

    void placed(BlockPos wall, int tick) {
        paidWall = wall;
        paidAt = tick;
    }

    static boolean screens(Vec3d pos, ThreatInfo shooter, BlockPos wall, int height, int carried,
                           Predicate<BlockPos> solid, Predicate<BlockPos> clear) {
        int needed = 0;
        for (int i = 0; i < height; i++) {
            BlockPos panel = wall.up(i);
            if (!solid.test(panel) && (!clear.test(panel) || ++needed > carried)) return false;
        }
        return needed > 0 && !ShieldRetreat.screened(pos, shooter, solid)
            && ShieldRetreat.screened(pos, shooter, p -> solid.test(p)
                || p.getX() == wall.getX() && p.getZ() == wall.getZ()
                    && p.getY() >= wall.getY() && p.getY() < wall.getY() + height);
    }

    boolean available(BlockPos target, int tick) {
        return tick - attempts.getOrDefault(target, tick) < 24;
    }

    boolean allow(BlockPos target, int tick) {
        attempts.putIfAbsent(target, tick);
        return available(target, tick);
    }

    /** On a shallow recessed tread the player's feet can still floor to
     * the support cell. Require observed support and clear body space. */
    static BlockPos groundedFeet(Vec3d pos, CellProbe probe) {
        var feet = BlockPos.ofFloored(pos);
        int x = feet.getX(), y = feet.getY(), z = feet.getZ();
        return pos.y - y >= .75 && probe.probe(x, y, z) == CellKind.SOLID
            && probe.probe(x, y + 1, z) == CellKind.PASSABLE && probe.probe(x, y + 2, z) == CellKind.PASSABLE
            ? feet.up() : feet;
    }

    /** A player at the edge of a slot can get behind the jamb or the lip
     * without a complete block of runway. Sample actual shield-walking keys,
     * including the part of a stride before the first block boundary. */
    static Approach screenedStep(Vec3d pos, float yaw, List<ThreatInfo> threats, CellProbe probe,
                                 Predicate<BlockPos> wall, RetreatCourse course) {
        int exposed = 0;
        for (var t : threats) {
            if (t.occluded() && t.dist() > 5 && !t.tridentRisk()) continue;
            if (t.occluded() || !t.firingLine() || t.dist() <= 3.2 || t.tridentRisk()) return null;
            if (!ShieldRetreat.screened(pos, t, wall)) exposed++;
        }
        if (exposed == 0) return null;
        var feet = groundedFeet(pos, probe);
        int x = feet.getX(), y = feet.getY(), z = feet.getZ();
        if (pos.y - y >= .75 || dryStep(probe, x, y, z, x, z) != y) return null;
        Approach best = null;
        double score = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(yaw + 45 * i);
            double dx = -Math.sin(angle), dz = Math.cos(angle);
            if (course.blocked(dx, dz)) continue;
            int lastX = x, lastZ = z;
            for (double d = .25; d <= 2.5; d += .25) {
                Vec3d next = pos.add(dx * d, 0, dz * d);
                int bx = (int) Math.floor(next.x), bz = (int) Math.floor(next.z);
                if (dryStep(probe, lastX, y, lastZ, bx, bz) != y || !clearBody(probe, next, y)) break;
                lastX = bx;
                lastZ = bz;
                int remaining = 0;
                double gain = Double.POSITIVE_INFINITY;
                double nearest = Double.POSITIVE_INFINITY;
                for (var t : threats) {
                    double gap = Math.hypot(next.x - t.x(), next.z - t.z());
                    nearest = Math.min(nearest, gap);
                    gain = Math.min(gain, gap - Math.hypot(pos.x - t.x(), pos.z - t.z()));
                    if (!t.occluded() && !ShieldRetreat.screened(next, t, wall)) remaining++;
                }
                // Crossing an oblique doorway can briefly shorten the gap.
                // Only pay that cost when the jamb screens the entire volley.
                if (remaining > exposed || gain < -.85 || gain < -.15 && nearest < 4) break;
                if (gain < -.15 && remaining > 0) continue;
                if (remaining >= exposed) continue;
                double quality = (exposed - remaining) * 4 + gain * .3 - d;
                if (quality > score) {
                    score = quality;
                    best = new Approach(dx, dz, false, false);
                }
                if (remaining == 0) break;
            }
        }
        return best;
    }

    /** Check the swept body beside a fire or a protruding wall, not just
     * the block under the center of the next tread. */
    static boolean clearBody(CellProbe probe, Vec3d pos, int y) {
        for (int x = (int) Math.floor(pos.x - .299); x <= (int) Math.floor(pos.x + .299); x++) {
            for (int z = (int) Math.floor(pos.z - .299); z <= (int) Math.floor(pos.z + .299); z++) {
                if (probe.probe(x, y, z) != CellKind.PASSABLE || probe.probe(x, y + 1, z) != CellKind.PASSABLE
                        || probe.probe(x, y - 1, z) == CellKind.HAZARD) return false;
            }
        }
        return true;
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
