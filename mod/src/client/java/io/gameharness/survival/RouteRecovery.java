package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import net.minecraft.util.math.BlockPos;

/** One physical obstruction survives changes of destination, order and plan.
 * Only actual failed travel counts. Moving away starts verification, never an instant reset. */
final class RouteRecovery {
    /** A staircase can be stuck while every local step and every cut succeeds.
     * Keep the deepest supported tread through detours and changes of order. */
    static final class Descent {
        private BlockPos deepest;
        private int target, ticks, failures, last = -1;
        private boolean bypass, refused;
        private Pathfinder.Plan plan;

        void observe(BlockPos feet, int threshold, boolean grounded, int tick) {
            if (tick == last) return;
            if (deepest != null && (tick - last > 2400 || feet.getSquaredDistance(deepest) > 24 * 24)) clear();
            last = tick;
            target = threshold;
            if (grounded && (deepest == null || feet.getY() < deepest.getY())) {
                clear();
                deepest = feet.toImmutable();
            }
            if (!descending()) return;
            ticks++;
            if (ticks >= 360) bypass = true;
            if (ticks >= 900) refused = true;
        }

        private void clear() {
            deepest = null;
            ticks = failures = 0;
            bypass = refused = false;
            plan = null;
        }

        void failed(boolean noRoute) {
            if (!descending()) return;
            failures++;
            bypass = true;
            plan = null;
            if (noRoute || failures >= 4) refused = true;
        }

        private boolean descending() { return deepest != null && target < deepest.getY(); }
        boolean bypass() { return descending() && bypass; }
        boolean refused() { return descending() && refused; }
        boolean recent(int tick) { return bypass() && tick - last <= (refused ? 80 : 1); }
        boolean alert() { return bypass() && (refused || failures >= 2 || ticks >= 360); }
        int elapsed() { return ticks; }
        BlockPos tip() { return deepest; }
        int lowerGoal() { return Math.max(target, deepest.getY() - 2); }
        void follow(Pathfinder.Plan selected) { plan = selected; }
        boolean owns(Pathfinder.Plan current) { return current != null && current == plan; }

        JsonObject json() {
            JsonObject info = new JsonObject();
            info.addProperty("deepestTread", deepest.toShortString());
            info.addProperty("targetY", target);
            info.addProperty("failedApproaches", failures);
            info.addProperty("ticksWithoutLowerTread", ticks);
            info.addProperty("nextAction", refused
                ? "No safe lower route here. Try a different entrance or leave this patch."
                : "Testing a different staircase. Confirm a lower grounded tread before returning to this area.");
            return info;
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
