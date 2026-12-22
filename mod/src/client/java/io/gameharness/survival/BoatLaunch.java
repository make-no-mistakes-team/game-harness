package io.gameharness.survival;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Find a dry stance looking out onto the requested stretch of water.
 * The sighting buys a look. Only BoatCrossing can approve a lane or use. */
final class BoatLaunch {
    record View(BlockPos stand, int level, double bearing, double score) {}
    private final List<BlockPos> tried = new ArrayList<>();
    private TaskRunner.Task owner;
    private View view;
    private int since;
    private Pathfinder.Plan route;

    void begin(TaskRunner.Task task) {
        if (owner == task) return;
        owner = task;
        tried.clear();
        route = null;
        view = null;
    }

    static View view(BlockPos feet, double course, ShoreExit.Probe probe) {
        View best = null;
        for (int i = 0; i <= 4; i++) {
            double angle = course + (i % 2 == 0 ? 1 : -1) * ((i + 1) / 2) * Math.PI / 8;
            double dx = Math.cos(angle), dz = Math.sin(angle);
            int level = feet.getY(), samples = 0, far = 0;
            for (int d = 1; d <= 11; d++) {
                if (d > 4 && samples == 0) break;
                var p = feet.add((int) Math.round(dx * d), level - feet.getY(), (int) Math.round(dz * d));
                if (samples == 0) for (int down = 0; down < 2; down++) {
                    if (probe.at(p) == ShoreExit.Cell.WATER || probe.at(p) == ShoreExit.Cell.SOLID) break;
                    p = p.down();
                }
                if (probe.at(p) == ShoreExit.Cell.WATER) {
                    if (probe.at(p.up()) == ShoreExit.Cell.SOLID || probe.at(p.up(2)) == ShoreExit.Cell.SOLID) break;
                    level = p.getY();
                    samples++;
                    far = d;
                } else if (samples > 0 && probe.at(p) == ShoreExit.Cell.SOLID) break;
            }
            if (samples == 0) continue;
            double score = far + samples + 18 * Math.cos(course - angle) - 2 * Math.abs(feet.getY() - level - 1);
            if (best == null || best.score() < score) best = new View(feet, level, angle, score);
        }
        return best;
    }

    Pathfinder.Plan approach(Perception sight, BlockPos feet, double course,
                             ShoreExit.Probe probe, Predicate<BlockPos> permitted) {
        if (tried.size() >= 3) return null;
        var cells = new HashMap<BlockPos, ShoreExit.Cell>();
        ShoreExit.Probe observed = p -> cells.computeIfAbsent(p.toImmutable(), probe::at);
        var walks = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, 14, Set.of(),
            (from, to) -> permitted.test(to) && ShoreExit.dry(to, observed)
                && !PortalWorksite.exposedDrop(sight, from, to));
        View best = null;
        double score = Double.NEGATIVE_INFINITY;
        for (var entry : walks.entrySet()) {
            var p = entry.getKey();
            if (tried.stream().anyMatch(old -> old.getSquaredDistance(p) < 9)) continue;
            var candidate = view(p, course, observed);
            if (candidate == null) continue;
            double merit = candidate.score() - entry.getValue().distance() * 1.4
                + .65 * TerrainPassage.gain(feet, p, course);
            if (merit + 36 <= score) continue;
            // Seeing the centre of a lane from the lip does not mean the
            // hull fits there. A step along the same lip can change that.
            var launch = BoatCrossing.launch(Vec3d.ofBottomCenter(p), course, true, observed);
            if (launch != null) merit += 36 - 10 * Math.abs(launch.bearing() - course);
            if (merit > score) {
                score = merit;
                best = candidate;
            }
        }
        if (best == null) return null;
        view = best;
        tried.add(view.stand());
        since = -1;
        route = PortalWorksite.path(walks, view.stand());
        return route;
    }

    boolean owns(Pathfinder.Plan plan) { return route != null && route == plan; }
    void interrupted() { route = null; view = null; }

    boolean inspect(Vec3d pos, int tick, Perception sight, Motor motor) {
        if (view == null) return false;
        route = null;
        if (since < 0) since = tick;
        if (tick - since >= 18 || !view.stand().equals(BlockPos.ofFloored(pos))) {
            view = null;
            return false;
        }
        double bearing = view.bearing();
        var focus = new Vec3d(pos.x + 4 * Math.cos(bearing), view.level() + 1, pos.z + 4 * Math.sin(bearing));
        motor.lookAtPoint(focus, Motor.LookMode.NORMAL);
        ShoreExit.inspectBand(pos, view.level(), bearing, 1 + 3 * ((tick - since) % 4), sight);
        return true;
    }
}
