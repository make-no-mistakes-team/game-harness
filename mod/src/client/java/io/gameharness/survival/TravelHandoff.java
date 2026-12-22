package io.gameharness.survival;

import io.gameharness.survival.CombatPlanner.ThreatInfo;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Facts at the current handoff. A positive assessment permits an attempt,
 * never an assumption that unseen intervening ground can be traversed. */
record TravelHandoff(BlockPos feet, String blocked, boolean incoming, List<ThreatInfo> threats, boolean settling) {
    TravelHandoff(BlockPos feet, String blocked, boolean incoming, List<ThreatInfo> threats) {
        this(feet, blocked, incoming, threats, false);
    }

    /** While the player still has work, estimate eligibility at the next
     * boundary. A jump or an open screen delays a launch. It doesn't remove
     * a funded fallback. All live hazards and target checks still apply. */
    TravelHandoff forecast(boolean idle) {
        return !idle && settling ? new TravelHandoff(feet, blocked, incoming, threats) : this;
    }

    String refusal(Task next, Perception sight, RouteExecutor route) {
        return refusal(next, sight, route, null);
    }

    String refusal(Task next, Perception sight, RouteExecutor route, BlockPos landing) {
        if (settling) return "finishing another action";
        if (!blocked.isEmpty()) return blocked;
        if (incoming) return "incoming projectile";
        boolean travel = next.kind() == TaskKind.EXPLORE || next.kind() == TaskKind.NAVIGATE
            || next.kind() == TaskKind.EXPLORE_CAVE;
        if (!threats.isEmpty() && (!travel || !Outlook.safeToLook(threats, false)))
            return "threat near departure";
        BlockPos point = next.pos();
        if (point == null) return "";
        Vec3d start = Vec3d.ofBottomCenter(feet);
        Vec3d course = Vec3d.ofBottomCenter(point).subtract(start);
        Vec3d step = start.add(course.normalize().multiply(Math.min(4, course.length())));
        for (var threat : threats) {
            var enemy = new Vec3d(threat.x(), threat.y(), threat.z());
            int margin = threat.kind().isRanged() ? 32 : 24;
            if (enemy.distanceTo(step) <= margin || next.kind() == TaskKind.NAVIGATE
                    && (enemy.distanceTo(Vec3d.ofBottomCenter(point)) <= margin
                        || landing != null && enemy.distanceTo(Vec3d.ofBottomCenter(landing)) <= margin))
                return "threat controls approach";
        }
        if (next.kind() != TaskKind.NAVIGATE) return "";
        if (TaskRunner.atWaypoint(route, feet, point, Math.max(1.5, next.count()), true))
            return "already at waypoint";
        var seen = sight.getObserved(point);
        if (seen == null && landing == null) return "waypoint not observed";
        var stand = landing != null ? landing : Perception.isSolidSupport(seen) ? point.up() : point;
        if (!LavaSurvey.tread(sight, stand) || !LavaSearch.safeColumn(sight, stand))
            return "no observed safe footing at waypoint";
        return "";
    }
}
