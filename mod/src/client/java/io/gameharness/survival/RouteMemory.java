package io.gameharness.survival;

import java.util.ArrayDeque;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Physical approach failures belong to the local terrain, not to a route or model goal. */
final class RouteMemory {
    private record Failure(BlockPos from, BlockPos to, int tick) {}
    private final ArrayDeque<Failure> failures = new ArrayDeque<>();
    private Vec3d local, area;
    private int localTicks, areaTicks;
    private int lastTick = -1;

    void reset() {
        failures.clear();
        lastTick = -1;
        worked();
    }

    void worked() {
        local = area = null;
        localTicks = areaTicks = 0;
    }

    /** Sample once per active travel tick. Aiming, changing waypoints and airborne bobbing aren't progress. */
    boolean stalled(Vec3d pos, boolean grounded, int tick) {
        if (tick == lastTick) return false;
        expire(tick);
        if (tick - lastTick > 60) worked();
        lastTick = tick;
        if (RouteExecutor.hasMadeRealRouteProgress(local, pos, grounded, false)) {
            local = pos;
            localTicks = 0;
        }
        if (area == null || outsideArea(area, pos, grounded)) {
            area = pos;
            areaTicks = 0;
        }
        localTicks++;
        areaTicks++;
        if (localTicks < 32 && areaTicks < 90) return false;
        worked();
        return true;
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
        if (failures.size() == 12) failures.removeFirst();
        failures.addLast(new Failure(step.from(), step.to(), tick));
        return repeated;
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
