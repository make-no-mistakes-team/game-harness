package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;

/** A distant sighting earns a closer look, never an estimate of supply.
 *  One instance lives with each dimension's witnessed terrain. */
final class SurfaceLava {
    static final class Sighting {
        final BlockPos pos;
        BlockPos witness;
        int seen;
        String retired;

        Sighting(BlockPos pos, BlockPos observer, int tick) {
            this.pos = pos.toImmutable();
            witness = observer.toImmutable();
            seen = tick;
        }

        String status() { return retired == null ? "unverified" : retired; }
    }

    private final List<Sighting> sightings = new ArrayList<>();
    private Sighting active;
    private Pathfinder.Plan plan;
    private BlockPos junction;
    private final List<BlockPos> tried = new ArrayList<>();
    private int spent, looked, turning, stalled, failures;
    private double bestGap;
    private boolean returning;

    void seen(BlockPos observer, BlockPos pos, int tick) {
        double range = Math.hypot(pos.getX() - observer.getX(), pos.getZ() - observer.getZ());
        for (var prior : sightings) {
            if (prior.pos.getSquaredDistance(pos) > 8 * 8) continue;
            if (prior.pos.equals(pos)) {
                prior.seen = tick;
                prior.witness = observer.toImmutable();
            }
            if (nearby(observer, pos)) prior.retired = "seen close up";
            return;
        }
        if (range <= 32 || Math.abs(observer.getY() - pos.getY()) > 32) return;
        if (sightings.size() >= 16) sightings.removeFirst();
        sightings.add(new Sighting(pos, observer, tick));
    }

    boolean remembers(BlockPos pos) {
        for (var sample : sightings) if (sample.pos.equals(pos)) return true;
        return false;
    }

    void remove(BlockPos pos) {
        sightings.removeIf(s -> s.pos.equals(pos));
    }

    Sighting nearest(BlockPos feet, int tick, boolean available) {
        Sighting best = null;
        double cost = Double.POSITIVE_INFINITY;
        for (var s : sightings) {
            int age = tick - s.seen;
            double range = gap(feet, s.pos);
            if (age > 3600 || available && (s.retired != null || range > 96
                    || Math.abs(feet.getY() - s.pos.getY()) > 32)) continue;
            double score = range + age / 60.0 + (s.retired == null ? 0 : 256);
            if (score < cost) {
                cost = score;
                best = s;
            }
        }
        return best;
    }

    void interrupt() {
        active = null;
        plan = null;
        junction = null;
        tried.clear();
        returning = false;
        spent = looked = turning = stalled = failures = 0;
    }

    boolean active() { return active != null; }
    Pathfinder.Plan plan() { return plan; }
    boolean returning() { return returning; }
    BlockPos focus() { return active.pos; }
    int phase() { return looked; }

    private static double gap(BlockPos from, BlockPos to) {
        return Math.sqrt(from.getSquaredDistance(to));
    }

    private static boolean nearby(BlockPos from, BlockPos to) {
        return gap(from, to) <= 14 && Math.abs(from.getY() - to.getY()) <= 4;
    }

    void redirect(BlockPos feet, double bearing) {
        if (active == null) return;
        double toward = Math.atan2(active.pos.getZ() - feet.getZ(), active.pos.getX() - feet.getX());
        if (Math.cos(bearing - toward) < 0) retire("survey redirected");
    }

    boolean onLeg(BlockPos feet) {
        return plan != null && (feet.equals(plan.bestNode())
            || plan.steps().stream().anyMatch(step -> feet.equals(step.from())));
    }

    boolean begin(TaskRunner.Task task, BlockPos feet, int tick, boolean surface) {
        if (!TaskPolicy.lavaSurvey(task)) return false;
        if (active == null) {
            if (!surface) return false;
            active = nearest(feet, tick, true);
            if (active == null) return false;
            bestGap = gap(feet, active.pos);
        }
        if (!sightings.contains(active) || active.retired != null || tick - active.seen > 3600
                || gap(feet, active.pos) > 110) {
            interrupt();
            return false;
        }
        return true;
    }

    private void retire(String why) {
        active.retired = why;
        interrupt();
    }

    // Even an interrupted walking leg has to start again from current footing.
    void displaced() {
        plan = null;
        looked = turning = 0;
    }

    boolean look(boolean aligned) {
        if (plan != null || returning || looked >= 12) return false;
        if (aligned) looked++;
        else if (++turning > 36) looked = 12;
        return true;
    }

    boolean advance(Perception sight, BlockPos feet, Predicate<BlockPos> allowed) {
        if (plan != null) return true;
        if (nearby(feet, active.pos)) {
            retire("checked from nearby ground");
            return false;
        }
        var walks = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, 12);
        double initial = gap(feet, active.pos);
        BlockPos best = null;
        double score = Double.NEGATIVE_INFINITY;
        if (!returning && spent < 820 && failures < 3 && stalled < 2) {
            for (var e : walks.entrySet()) {
                var pos = e.getKey();
                if (pos.equals(feet) || !allowed.test(pos)) continue;
                double gain = initial - gap(pos, active.pos);
                // Combat can displace the player a few steps behind foliage.
                // Recover a lost sight line only if the original tread is still reachable.
                boolean recoverView = pos.equals(active.witness) && feet.getSquaredDistance(pos) <= 16;
                if (!recoverView && gain < 1 && (gain < -1 || pos.getSquaredDistance(feet) < 9)) continue;
                if (tried.stream().anyMatch(old -> old.getSquaredDistance(pos) <= 4)) continue;
                double value = gain * 3 - e.getValue().distance() * .65;
                if (value <= score || !safe(sight, PortalWorksite.path(walks, pos))) continue;
                score = value;
                best = pos;
            }
        }
        // Don't commit a drop or walk off the last known shelf. At a dead
        // end, retrace the last leg only if that return is still witnessed.
        if (best == null) {
            if (junction == null || junction.equals(feet) || !walks.containsKey(junction)
                    || !allowed.test(junction) || !safe(sight, PortalWorksite.path(walks, junction))) {
                retire("no further safe approach");
                return false;
            }
            returning = true;
            best = junction;
        } else {
            junction = feet.toImmutable();
            tried.add(junction);
        }
        plan = PortalWorksite.path(walks, best);
        return true;
    }

    static boolean safe(Perception sight, Pathfinder.Plan path) {
        if (path.isEmpty() || !path.complete() || !LavaSearch.safeRoute(sight, path)
                || !LavaSearch.safeColumn(sight, path.steps().getFirst().from())) return false;
        for (var step : path.steps()) {
            var a = step.from();
            var b = step.to();
            if (!LavaSurvey.tread(sight, a) || !LavaSurvey.tread(sight, b)
                    || !step.toPlace().isEmpty() || !step.toBreak().isEmpty()
                    || Math.abs(a.getY() - b.getY()) > 1) return false;
            if (a.getY() != b.getY() && !Pathfinder.dry(sight.getObserved(
                    (a.getY() < b.getY() ? a : b).up(2)))) return false;
        }
        return true;
    }

    boolean charge(boolean grounded) {
        if (++spent <= 1000 || !grounded) return true;
        retire("inspection budget spent");
        return false;
    }

    void settled(BlockPos feet, RouteExecutor.Status result) {
        if (result == RouteExecutor.Status.RUNNING) return;
        if (returning) {
            retire(result == RouteExecutor.Status.COMPLETE ? "approach ended at a ledge" : "return obstructed");
            return;
        }
        if (result != RouteExecutor.Status.COMPLETE) {
            tried.add(plan.bestNode());
            failures++;
        }
        double remaining = gap(feet, active.pos);
        if (remaining <= bestGap - 1) {
            bestGap = remaining;
            stalled = 0;
        } else stalled++;
        displaced();
    }
}
