package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import net.minecraft.util.math.BlockPos;

/** One physical obstruction survives changes of destination, order and plan.
 * Only actual failed travel counts. Moving away starts verification, never an instant reset. */
final class RouteRecovery {
    /** A staircase can be stuck while every local step and every cut succeeds.
     * Keep the deepest supported tread through detours and changes of order. */
    static final class Descent {
        private static final int MAX_ENTRANCES = 3;
        private static final int ENTRANCE_SPACING = 6;
        private record Edge(BlockPos from, BlockPos to) {}
        private final Set<Edge> vetoes = new HashSet<>();
        private final Deque<BlockPos> starts = new ArrayDeque<>();
        private final Deque<BlockPos> blocked = new ArrayDeque<>();
        private BlockPos deepest, previous, exitFloor;
        private int target, ticks, entered, failures, last = -1, plannedAt;
        private boolean bypass, refused;
        private Pathfinder.Plan plan;

        void observe(BlockPos feet, int threshold, boolean grounded, int tick) {
            if (tick == last) return;
            if (deepest != null && (tick - last > 2400 || feet.getSquaredDistance(deepest) > 24 * 24)) clear();
            last = tick;
            target = threshold;
            if (grounded && (deepest == null || feet.getY() < deepest.getY())) {
                BlockPos prior = previous;
                clear();
                deepest = feet.toImmutable();
                starts.add(deepest);
                // Keep the walk out intact when abandoning a blocked face.
                if (prior != null && prior.getY() == feet.getY() + 1
                        && prior.getSquaredDistance(feet) == 2) exitFloor = prior.down();
            }
            if (grounded) previous = feet.toImmutable();
            if (!descending()) return;
            if (refused && grounded && freshEntrance(feet)) {
                starts.add(feet.toImmutable());
                entered = ticks;
                // Keep the bypass and the original depth requirement. Lateral
                // travel earns a new approach, never credit for digging down.
                failures = 0;
                vetoes.clear();
                refused = false;
                plan = null;
            }
            ticks++;
            if (ticks - entered >= 360) bypass = true;
            if (ticks - entered >= 900) refuse();
        }

        private boolean freshEntrance(BlockPos feet) {
            if (starts.size() >= MAX_ENTRANCES || feet.getY() > deepest.getY() + 3) return false;
            for (var start : starts) if (near(start, feet)) return false;
            for (var failure : blocked) if (near(failure, feet)) return false;
            return true;
        }

        /** The approach can compare possible landings without spending one.
         * Only observe() can accept a new grounded start. */
        boolean permitsStart(BlockPos feet, int threshold, int tick) {
            return !refused || deepest == null || threshold >= deepest.getY()
                || feet.getY() < deepest.getY() || tick - last > 2400
                || feet.getSquaredDistance(deepest) > 24 * 24 || freshEntrance(feet);
        }

        private static boolean near(BlockPos a, BlockPos b) {
            int dx = a.getX() - b.getX(), dz = a.getZ() - b.getZ();
            return dx * dx + dz * dz < ENTRANCE_SPACING * ENTRANCE_SPACING;
        }

        private void refuse() {
            if (!refused) blocked.add(previous);
            refused = true;
        }

        boolean preservesExit(Pathfinder.Step step) {
            if (exitFloor != null && step.toBreak().contains(exitFloor)) return false;
            return !starts.contains(step.to()) && !blocked.contains(step.to());
        }

        BlockPos entrance() {
            return starts.getLast();
        }

        private void clear() {
            deepest = previous = exitFloor = null;
            starts.clear();
            blocked.clear();
            vetoes.clear();
            ticks = entered = failures = 0;
            bypass = refused = false;
            plan = null;
        }

        void failed(boolean noRoute) {
            if (!descending()) return;
            // The executor can disprove a predicted first step before any
            // movement. RouteMemory already excludes that edge on the replan.
            // Count those separately from losing a route after starting it.
            if (!noRoute && plan != null && !plan.isEmpty() && plannedAt == last) {
                var step = plan.steps().getFirst();
                if (!vetoes.add(new Edge(step.from(), step.to()))) failures++;
            } else failures++;
            bypass = true;
            plan = null;
            if (noRoute || failures >= 4 || vetoes.size() >= 12) refuse();
        }

        private boolean descending() { return deepest != null && target < deepest.getY(); }
        boolean bypass() { return descending() && bypass; }
        boolean refused() { return descending() && refused; }
        boolean recent(int tick) { return bypass() && tick - last <= (refused ? 80 : 1); }
        boolean alert() { return bypass() && (refused || failures >= 2 || ticks >= 360); }
        int elapsed() { return ticks; }
        BlockPos tip() { return deepest; }
        int lowerGoal() { return Math.max(target, deepest.getY() - 2); }
        void follow(Pathfinder.Plan selected) {
            plan = selected;
            plannedAt = last;
        }
        boolean owns(Pathfinder.Plan current) { return current != null && current == plan; }

        JsonObject json() {
            JsonObject info = new JsonObject();
            info.addProperty("deepestTread", deepest.toShortString());
            info.addProperty("targetY", target);
            info.addProperty("failedApproaches", failures);
            info.addProperty("rejectedFirstSteps", vetoes.size());
            info.addProperty("entrance", entrance().toShortString());
            info.addProperty("entrancesTried", starts.size());
            info.addProperty("ticksWithoutLowerTread", ticks);
            info.addProperty("nextAction", nextAction());
            return info;
        }

        String nextAction() {
            if (!refused) return "Testing a different staircase. Confirm a lower grounded tread before returning to this area.";
            if (starts.size() >= MAX_ENTRANCES) return "Leave this patch after exhausting the alternate starts.";
            return "Try dry ground at least " + ENTRANCE_SPACING + " blocks sideways or leave this patch.";
        }
    }

    private static final int WINDOW = 1200;
    private static final int VERIFY = 120;
    private final Deque<Integer> failures = new ArrayDeque<>();
    private BlockPos anchor, stationary, other;
    private int confinedSince;
    private int since, lastFailure = -1, resumed, outsideSamples, eligibleTicks, attempts, relapses;
    private int now, failureCount;
    private String lastKind = "", obstacle = "";
    private boolean open, paused, outside, escalated, productive;
    private int revision;

    int revision() { return revision; }
    boolean tracked() { return open; }
    boolean active() { return open && !paused && !outside && resumed == 0; }
    boolean localRetry() { return active() && attempts == 0 && !escalated; }
    int duration() { return Math.max(0, now - since) / 20; }
    BlockPos anchor() { return anchor; }

    private boolean nearby(BlockPos feet) {
        return anchor != null && anchor.getSquaredDistance(feet) <= 16
            && Math.abs(anchor.getY() - feet.getY()) < 3;
    }

    private void clear() {
        anchor = stationary = other = null;
        failures.clear();
        failureCount = eligibleTicks = attempts = relapses = resumed = outsideSamples = 0;
        open = paused = outside = escalated = productive = false;
        obstacle = "";
    }

    void failure(BlockPos feet, TaskRunner.TaskKind kind, int tick) {
        if (tick <= lastFailure) return;
        now = lastFailure = tick;
        if (!nearby(feet) || resumed > 0 && tick - resumed > WINDOW) clear();
        lastKind = kind.name().toLowerCase(Locale.ROOT);
        if (stationary == null) stationary = feet.toImmutable();
        paused = outside = false;
        if (!open) {
            while (!failures.isEmpty() && tick - failures.getFirst() > WINDOW) failures.removeFirst();
            if (failures.isEmpty()) {
                anchor = feet.toImmutable();
                confinedSince = tick;
                eligibleTicks = 0;
            }
            failures.addLast(tick);
            if (failures.size() == 3) raise(failures.getFirst());
        } else {
            failureCount++;
            if (resumed > 0) {
                resumed = 0;
                relapses++;
                escalated = true;
                revision++;
            } else if (tick != raisedAt) escalate();
        }
    }

    private int raisedAt;

    private void raise(int start) {
        open = true;
        raisedAt = now;
        since = start;
        failureCount = failures.size();
        eligibleTicks = 0;
        revision++;
    }

    /** Count eligible travel on one or two repeatedly visited treads, even when
     * replacing the foreground work prevents a single uninterrupted abandonment. */
    void travel(BlockPos feet, boolean eligible, TaskRunner.Task task, int tick) {
        now = tick;
        if (resumed != 0) return;
        if (open) outside = !nearby(feet);
        if (!eligible || outside || task == null && anchor == null) return;
        if (!open && anchor != null && (!nearby(feet) || tick - confinedSince > WINDOW)) clear();
        if (anchor == null) {
            anchor = feet.toImmutable();
            confinedSince = tick;
        }
        if (stationary == null || !feet.equals(stationary) && !feet.equals(other)
                && (other != null || feet.getSquaredDistance(stationary) > 3)) {
            stationary = feet.toImmutable();
            other = null;
            eligibleTicks = 0;
            if (!open && failures.isEmpty()) {
                anchor = stationary;
                confinedSince = tick;
            }
        } else if (!feet.equals(stationary)) other = feet.toImmutable();
        eligibleTicks++;
        if (!open) {
            if (task != null) lastKind = task.kind().name().toLowerCase(Locale.ROOT);
            int budget = failures.isEmpty() ? 3 * VERIFY : 2 * VERIFY;
            if (eligibleTicks >= budget && tick - confinedSince <= WINDOW) raise(confinedSince);
        } else if (eligibleTicks >= VERIFY) escalate();
    }

    boolean visited(BlockPos tread) {
        return tread.equals(stationary) || tread.equals(other);
    }

    private void escalate() {
        if (!escalated) revision++;
        escalated = true;
    }

    void attempt() {
        if (!active()) return;
        if (attempts++ == 0) eligibleTicks = 0;
    }

    void refused(String reason) {
        if (!open || resumed != 0) return;
        obstacle = reason;
        escalate();
    }

    void pause() { paused = true; }

    void sample(BlockPos feet, boolean grounded, boolean wait, boolean progress, int tick) {
        now = tick;
        paused = wait;
        if (anchor == null) return;
        if (!open) {
            if (progress || grounded && !nearby(feet) || tick - confinedSince > WINDOW) clear();
            return;
        }
        if (resumed > 0) {
            if (tick - resumed > WINDOW) clear();
            return;
        }
        outside = !nearby(feet);
        if (!outside || !grounded) {
            outsideSamples = 0;
            productive = false;
            if (progress) eligibleTicks = 0;
            return;
        }
        // Confirm stable ground AND resumed work or continued travel. A jump, a single
        // new tread, or an inventory change back in the trap cannot settle the incident.
        productive |= progress || anchor.getSquaredDistance(feet) >= 64;
        if (++outsideSamples >= 2 && productive) resumed = tick;
    }

    String diagnosis() {
        if (relapses > 0) return "returned_to_blocked_approach";
        return escalated ? "escape_failed" : "repeated_stationary_approaches";
    }

    JsonObject json() {
        JsonObject detail = new JsonObject();
        detail.addProperty("anchor", anchor.toShortString());
        detail.addProperty("lastTask", lastKind);
        if (failureCount > 0) detail.addProperty("lastFailureTick", lastFailure);
        detail.addProperty("failedApproaches", failureCount);
        detail.addProperty("phase", resumed > 0 ? "recovered" : outside ? "verifying_exit"
            : paused ? "paused" : escalated ? "blocked" : "recovering");
        detail.addProperty("localAttempts", attempts);
        detail.addProperty("relapses", relapses);
        detail.addProperty("confinedTravelTicks", eligibleTicks);
        if (!obstacle.isEmpty()) detail.addProperty("obstacle", obstacle);
        if (active()) detail.addProperty("nextAction", escalated
            ? "Retire this approach. Choose a different witnessed exit or report the missing maneuver or gear."
            : "Inspect a new exit. Verify stable footing outside this obstruction and resume useful travel or work.");
        return detail;
    }
}
