package io.gameharness.survival;

import java.util.ArrayDeque;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** Physical approach failures belong to the local terrain, not to a route or model goal. */
final class RouteMemory {
    private record Failure(BlockPos from, BlockPos to, int tick) {}
    private final ArrayDeque<Failure> failures = new ArrayDeque<>();
    private Vec3d local, area;
    private int localTicks, areaTicks;
    private int lastTick = -1;
    private Pathfinder.Step turn;
    private float turnError;
    private int turnTicks;

    void reset() {
        failures.clear();
        lastTick = -1;
        worked();
    }

    void worked() {
        local = area = null;
        localTicks = areaTicks = turnTicks = 0;
        turn = null;
    }

    /** Sample once per active travel tick. Aiming, changing waypoints and airborne bobbing aren't progress. */
    boolean stalled(Vec3d pos, boolean grounded, int tick) {
        return stalled(pos, grounded, tick, null, 0);
    }

    boolean stalled(Vec3d pos, boolean grounded, int tick, Pathfinder.Step alignment, float yaw) {
        if (tick == lastTick) return false;
        expire(tick);
        if (tick - lastTick > 60) worked();
        lastTick = tick;
        if (RouteExecutor.hasMadeRealRouteProgress(local, pos, grounded, false)) {
            local = pos;
            localTicks = turnTicks = 0;
            turn = null;
        }
        if (area == null || outsideArea(area, pos, grounded)) {
            area = pos;
            areaTicks = 0;
        }
        // A guarded release must wait for the real camera turn. Charge
        // motion toward one fixed bearing separately, at most once per
        // local budget. Unchanged yaw and repeated replans still time out.
        if (alignment != null) {
            float error = Math.abs(MathHelper.wrapDegrees(yaw - RouteExecutor.landingYaw(alignment)));
            if (turn == null) {
                turn = alignment;
                turnError = error;
            } else if (alignment.equals(turn)) {
                if (turnError > 4 && turnError - error >= .25f && turnTicks < 24) turnTicks++;
                // A changed view may require a new turn, but it does not
                // replenish the remaining allowance at this stance.
                turnError = error;
            }
        }
        localTicks++;
        areaTicks++;
        if (localTicks < 32 + turnTicks && areaTicks < 90) return false;
        worked();
        return true;
    }

    int alignmentTicks(Pathfinder.Step step) {
        return step.equals(turn) ? turnTicks : 0;
    }

    private static boolean outsideArea(Vec3d from, Vec3d to, boolean grounded) {
        double dx = from.x - to.x, dz = from.z - to.z;
        return dx * dx + dz * dz >= 16 || grounded && Math.abs(from.y - to.y) >= 2;
    }

    /** First impact: replan around this edge. Repeated nearby failure: abandon the approach. */
    boolean block(Pathfinder.Step step, int tick) {
        expire(tick);
        boolean repeated = false;
        for (Failure f : failures) {
            if (f.from.getSquaredDistance(step.from()) <= 4) {
                repeated = true;
                break;
            }
        }
        remember(step.from(), step.to(), tick);
        return repeated;
    }

    void remember(BlockPos from, BlockPos to, int tick) {
        if (failures.size() == 12) failures.removeFirst();
        failures.addLast(new Failure(from, to, tick));
    }

    void expire(int tick) {
        while (!failures.isEmpty() && tick - failures.getFirst().tick >= 160) failures.removeFirst();
    }

    boolean blocks(Pathfinder.Step step) {
        if (failures.isEmpty()) return false;
        for (Failure f : failures) {
            BlockPos from = step.from(), to = step.to();
            if (!f.from.equals(from)) continue;
            if (f.to.equals(to)) return true;
            // A diagonal sweeps both shoulders. A fresh collision on either
            // cardinal approach overrides the planner's older clearance sample.
            if (f.to.getY() == from.getY() && Math.abs(to.getX() - from.getX()) == 1
                    && Math.abs(to.getZ() - from.getZ()) == 1
                    && (f.to.getX() == to.getX() && f.to.getZ() == from.getZ()
                        || f.to.getX() == from.getX() && f.to.getZ() == to.getZ())) return true;
        }
        return false;
    }
}
