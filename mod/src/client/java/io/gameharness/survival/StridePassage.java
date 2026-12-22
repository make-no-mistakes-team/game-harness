package io.gameharness.survival;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** Swept footprint for walking without a planned step. A heading can
 * clear a corner while vanilla still clips the outside shoulder. */
final class StridePassage {
    private StridePassage() {}

    enum Clearance { OPEN, RISE, UNKNOWN, BLOCKED }

    // Vanilla's collision solver lets the player slide flush along a wall.
    private static final double HALF = .30 - 1e-5;

    /** Intersect the centre line with the column expanded by the body.
     * Sampling only the start or end would miss oblique corner contacts. */
    private static boolean intersects(Vec3d pos, double dx, double dz, int x, int z) {
        double left = x - HALF - pos.x, right = x + 1 + HALF - pos.x;
        double near = z - HALF - pos.z, far = z + 1 + HALF - pos.z;
        double first = 0, last = 1;
        if (Math.abs(dx) < 1e-8) {
            if (left > 0 || right < 0) return false;
        } else {
            first = Math.max(first, (dx > 0 ? left : right) / dx);
            last = Math.min(last, (dx > 0 ? right : left) / dx);
        }
        if (Math.abs(dz) < 1e-8) {
            if (near > 0 || far < 0) return false;
        } else {
            first = Math.max(first, (dz > 0 ? near : far) / dz);
            last = Math.min(last, (dz > 0 ? far : near) / dz);
        }
        return last > first;
    }

    /** Only classify observed obstructions. Ground, cliffs, hazards and
     * moving water are independently checked before committing the keys. */
    static Clearance check(Perception sight, Vec3d pos, double dx, double dz) {
        return check(sight, pos, dx, dz, false);
    }

    static boolean level(Perception sight, Vec3d pos, double dx, double dz) {
        return check(sight, pos, dx, dz, true) == Clearance.OPEN;
    }

    private static Clearance check(Perception sight, Vec3d pos, double dx, double dz, boolean requireFloor) {
        int y = FootingGuard.groundedCell(pos, sight::getObserved).getY();
        int x0 = (int) Math.floor(pos.x + Math.min(dx, 0) - HALF);
        int x1 = (int) Math.floor(pos.x + Math.max(dx, 0) + HALF);
        int z0 = (int) Math.floor(pos.z + Math.min(dz, 0) - HALF);
        int z1 = (int) Math.floor(pos.z + Math.max(dz, 0) + HALF);
        boolean step = false, missing = false, roof = false, unknownRoof = false;
        for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) {
            if (!intersects(pos, dx, dz, x, z)) continue;
            BlockState body = sight.getObserved(x, y, z), head = sight.getObserved(x, y + 1, z);
            if (requireFloor && (!Perception.isSolidSupport(sight.getObserved(x, y - 1, z))
                    || portal(body) || portal(head))) return Clearance.BLOCKED;
            if (head != null && !Pathfinder.dry(head)) return Clearance.BLOCKED;
            if (body != null && !Pathfinder.dry(body)) {
                if (!Perception.isSolidSupport(body)) return Clearance.BLOCKED;
                step = true;
            }
            if (body == null || head == null) missing = true;
            var above = sight.getObserved(x, y + 2, z);
            if (above == null) unknownRoof = true;
            else if (!Pathfinder.dry(above)) roof = true;
        }
        if (step && roof) return Clearance.BLOCKED;
        if (missing || step && unknownRoof) return Clearance.UNKNOWN;
        return step ? Clearance.RISE : Clearance.OPEN;
    }

    private static boolean portal(BlockState state) {
        return state != null && (state.isOf(Blocks.NETHER_PORTAL) || state.isOf(Blocks.END_PORTAL));
    }

    // A clear course need not produce clear keys. At a 20-degree yaw
    // offset the nearest diagonal can send a shoulder into a tree or fire.
    // Test the neighboring key chord on the other side of the course.
    // Do not choose a route around an actual wall or over an unseen lip.
    static Locomotion.Keys guide(Perception sight, Locomotion.Body body, float course,
                                 Locomotion.Keys keys, Vec3d direction) {
        var pos = body.pos();
        double x = body.velocity().x * 2.5, z = body.velocity().z * 2.5;
        if (check(sight, pos, x + .52 * direction.x, z + .52 * direction.z) != Clearance.BLOCKED)
            return keys;
        double angle = Math.toRadians(course);
        if (check(sight, pos, -.62 * Math.sin(angle), .62 * Math.cos(angle), true) != Clearance.OPEN)
            return keys;
        float actual = (float) Math.toDegrees(Math.atan2(-direction.x, direction.z));
        float error = MathHelper.wrapDegrees(course - actual);
        if (Math.abs(error) < 1) return keys;
        var alternate = Motor.walkKeys(actual + Math.copySign(45f, error), body.yaw());
        if (body.sprinting() && alternate.forward() <= 0) return keys;
        var candidate = new Locomotion.Keys(alternate.forward(), alternate.right(), false, keys.sprint(), keys.sneak());
        var d = candidate.direction(body.yaw());
        return check(sight, pos, x + .62 * d.x, z + .62 * d.z, true) == Clearance.OPEN ? candidate : keys;
    }

    /** A disappearing collision flag may mean the chosen detour is
     * working. Do not delete it to retry the same blind shortcut mid-jump. */
    static boolean directPursuit(Perception sight, Vec3d from, Vec3d to, boolean visible,
                                  boolean grounded, boolean collided, boolean detour) {
        if (!visible || !grounded || collided || detour || Math.abs(to.y - from.y) > 1.3) return false;
        double dx = to.x - from.x, dz = to.z - from.z;
        double scale = Math.min(1, 2.45 / Math.max(.01, Math.hypot(dx, dz)));
        return check(sight, from, dx * scale, dz * scale) == Clearance.OPEN;
    }
}
