package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Short surface legs when a moving teammate is closer than the opposite bank, or no bank is visible yet. */
final class TeammateSwim {
    private BlockPos waypoint;
    private double best;
    private int lastGain, retryAt;

    static boolean recent(ChatPlan plan, int tick) {
        return plan != null && !plan.done() && !plan.failed() && plan.lastSeen != null
            && plan.step().social() && !plan.step().kind().equals("drop")
            && tick >= plan.seenTick && tick - plan.seenTick <= 160;
    }

    // A water jump briefly loses fluid contact before the player settles back onto the same surface.
    static boolean afloat(BlockPos feet, boolean wet, boolean grounded, ShoreExit.Probe probe) {
        return wet || !grounded && ShoreExit.breathable(ShoreExit.surface(feet, probe), probe);
    }

    static boolean besideSwimmer(Vec3d pos, Vec3d speaker, ShoreExit.Probe probe) {
        if (Math.hypot(speaker.x - pos.x, speaker.z - pos.z) > 3 || Math.abs(speaker.y - pos.y) > 3) return false;
        BlockPos at = BlockPos.ofFloored(speaker);
        // Wait at the surface for a bobbing swimmer. A dry speaker should lead us onto the bank instead.
        return !ShoreExit.dry(at, probe) && ShoreExit.breathable(ShoreExit.surface(at, probe), probe);
    }

    /** Follow the surface, never the depth of a submerged player. Check the shoulders as well as the center. */
    static BlockPos leg(Vec3d pos, BlockPos feet, Vec3d speaker, ShoreExit.Probe probe) {
        double dx = speaker.x - pos.x, dz = speaker.z - pos.z;
        double gap = Math.hypot(dx, dz);
        if (gap <= 3) return null;
        dx /= gap;
        dz /= gap;
        BlockPos surface = ShoreExit.surface(feet, probe);
        boolean wet = ShoreExit.breathable(surface, probe);
        if (!wet && !ShoreExit.dry(feet, probe)) return null;
        int level = wet ? surface.getY() : feet.getY();
        double stride = 1 / Math.max(Math.abs(dx), Math.abs(dz));
        BlockPos last = null;
        for (int i = 1; i * stride < Math.min(8, gap) + 1; i++) {
            BlockPos p = BlockPos.ofFloored(pos.x + dx * stride * i, level, pos.z + dz * stride * i);
            if (!wet) {
                if (i <= 3 && ShoreExit.dry(p, probe)) continue;
                for (int j = 0; j < 2 && probe.at(p) == ShoreExit.Cell.OPEN; j++) p = p.down();
                if (feet.getY() - p.getY() == 2 && probe.at(p.up(3)) != ShoreExit.Cell.OPEN) break;
                level = p.getY();
                wet = true;
            }
            if (!ShoreExit.breathable(p, probe)) break;
            double x = p.getX() + .5 - pos.x, z = p.getZ() + .5 - pos.z;
            if (dx * x + dz * z > gap || x * x + z * z > 64) break;
            if (ShoreExit.clearLane(pos, Vec3d.ofBottomCenter(p), level, .3, false, probe)) last = p;
        }
        return last;
    }

    /** A changing bearing is not progress. Give shore recovery control after a stalled leg. */
    BlockPos next(Vec3d pos, Vec3d speaker, int tick, ShoreExit.Probe probe) {
        if (tick < retryAt) return null;
        if (waypoint != null) {
            double x = waypoint.getX() + .5 - pos.x, z = waypoint.getZ() + .5 - pos.z;
            double distance = Math.hypot(x, z);
            if (distance < .8 || distance > 8 || x * (speaker.x - pos.x) + z * (speaker.z - pos.z) < distance * distance
                    || !ShoreExit.breathable(waypoint, probe)
                    || !ShoreExit.clearLane(pos, Vec3d.ofBottomCenter(waypoint), waypoint.getY(), .3, false, probe)) {
                waypoint = null;
            } else if (distance + .25 < best) {
                best = distance;
                lastGain = tick;
            } else if (tick - lastGain >= 36) {
                retryAt = tick + 60;
                waypoint = null;
                return null;
            }
        }
        if (waypoint == null) {
            waypoint = leg(pos, BlockPos.ofFloored(pos), speaker, probe);
            if (waypoint != null) best = Math.hypot(waypoint.getX() + .5 - pos.x, waypoint.getZ() + .5 - pos.z);
            lastGain = tick;
        }
        return waypoint;
    }
}
