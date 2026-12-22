package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;

import java.util.List;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** One physical order owns the approach through landing. Contact is
 * rechecked separately, and a defense may interrupt any step. */
final class CombatCourse {
    private BlockPos origin, destination, refused;
    private int issued, lastInput, blockedUntil, quarry;
    private double best;
    private int progress;
    private int coolSince = -1, observed = -1;

    void reset() {
        origin = destination = refused = null;
        coolSince = observed = -1;
    }

    /** A turn that just revealed cold shooters cannot account for
     * projectiles already in the air. Observe a continuous lull first. */
    boolean lull(int tick, boolean hot) {
        if (hot) coolSince = -1;
        else if (coolSince < 0 || tick != observed + 1) coolSince = tick;
        observed = tick;
        return coolSince >= 0 && tick - coolSince >= 16;
    }

    /** A shallow valley or stair can have no level escape at all. The
     * previous step is still a return when the reverse is witnessed. */
    static boolean exit(BlockPos feet, BlockPos goal, CellProbe probe, Predicate<BlockPos> safe) {
        if (!safe.test(feet)) return false;
        int x = feet.getX(), y = feet.getY(), z = feet.getZ();
        for (var side : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            var other = feet.offset(side);
            if (other.getSquaredDistance(goal) < feet.getSquaredDistance(goal)) continue;
            int bx = other.getX(), bz = other.getZ();
            int by = dryStep(probe, x, y, z, bx, bz);
            if (by == Integer.MIN_VALUE || !safe.test(other.withY(by))) continue;
            if (by == y) return true;
            if (dryStep(probe, bx, by, bz, x, z) != y) continue;
            var end = other.offset(side).withY(by);
            if (safe.test(end) && dryStep(probe, bx, by, bz, end.getX(), end.getZ()) == by
                    && (by > y || safeLaunch(probe, bx, by, bz, x, z, 2 * x - bx, 2 * z - bz))) return true;
        }
        return false;
    }

    void advance(int tick, int id, Vec3d pos, Approach step, CellProbe probe) {
        var feet = RangedCover.groundedFeet(pos, probe);
        var next = BlockPos.ofFloored(pos.add(step.dx(), 0, step.dz()));
        int y = dryStep(probe, feet.getX(), feet.getY(), feet.getZ(), next.getX(), next.getZ());
        if (y == Integer.MIN_VALUE) return;
        next = next.withY(y);
        if (id != quarry || !next.equals(destination)) {
            quarry = id;
            origin = feet;
            destination = next;
            issued = progress = tick;
            best = distance(pos, next);
        }
        lastInput = tick;
    }

    private static double distance(Vec3d pos, BlockPos to) {
        return Math.hypot(pos.x - to.getX() - .5, pos.z - to.getZ() - .5);
    }

    boolean avoids(BlockPos next, int tick) {
        return tick < blockedUntil && next.equals(refused);
    }

    /** A grounded center crossing is not arrival. Finish the last few
     * centimetres before choosing a different exit from the new column. */
    Approach continueStep(int tick, int id, Vec3d pos, Vec3d velocity, boolean grounded,
                          CellProbe probe, Predicate<BlockPos> safe) {
        if (destination == null) return null;
        double gap = distance(pos, destination);
        var feet = RangedCover.groundedFeet(pos, probe);
        if (gap < best - .08) {
            best = gap;
            progress = tick;
        }
        if (quarry != id || !safe.test(destination) || tick - lastInput > 2 || tick - issued > 32
                || gap > 1.65 || grounded && !feet.equals(origin) && !feet.equals(destination)
                || grounded && gap <= .23 && feet.equals(destination)) {
            destination = null;
            return null;
        }
        if (tick - progress > 10) {
            refused = destination;
            blockedUntil = tick + 60;
            destination = null;
            return null;
        }
        if (grounded && !feet.equals(destination)) return null;
        lastInput = tick;
        var correction = Vec3d.ofBottomCenter(destination).subtract(pos).subtract(velocity.multiply(grounded ? 1 : 3));
        if (correction.horizontalLengthSquared() < .02) return new Approach(0, 0, false, false);
        return new Approach(correction.x, correction.z, false, false);
    }

    /** All live firing lines must fit inside the front half-plane with
     * margin for both a turn and one more step. No release on this path. */
    static boolean facesPack(Vec3d pos, float yaw, List<ThreatInfo> hazards) {
        double radians = Math.toRadians(yaw);
        for (var t : hazards) {
            if (t.occluded() || !t.firingLine()) continue;
            double x = t.x() - pos.x, z = t.z() - pos.z;
            if (-Math.sin(radians) * x + Math.cos(radians) * z <= .34 * Math.hypot(x, z)) return false;
        }
        return true;
    }

    static Vec3d guard(Vec3d pos, ThreatInfo focus, List<ThreatInfo> hazards, Vec3d flight) {
        return RetreatCourse.shieldAim(pos, focus,
            hazards.stream().filter(t -> t.firingLine() && !t.occluded()).toList(), flight);
    }
}
