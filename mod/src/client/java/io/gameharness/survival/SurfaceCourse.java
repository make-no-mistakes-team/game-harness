package io.gameharness.survival;

import java.util.Arrays;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Physical travel memory. Reissuing an order neither erases a failure nor counts as progress. */
final class SurfaceCourse {
    record Snapshot(String phase, int bearingDegrees, int recentNetBlocks, int recentPathBlocks,
                    int loops, int bankFailures, int attempts, String reason) {}
    private record Bank(Vec3d pos, double bearing, int until) {}
    private record Tree(BlockPos pos, int until) {}
    private final Bank[] banks = new Bank[8];
    private final Tree[] trees = new Tree[8];
    private int bankFailures, retiredTrees;
    private BlockPos pursuit;
    private int pursuitTick;

    // Three-block chords filter out footsteps, head bumps and shore bobbing, while
    // retaining a whole out-and-back even when it crosses several local sectors.
    private final Vec3d[] trail = new Vec3d[48];
    private final int[] times = new int[trail.length];
    private int samples, loopStart, loops, alertUntil;
    private double path, net;
    private Vec3d pocket, start;
    private double bearing, best;
    private int attempts, stalled;
    private final double[] tried = new double[3];
    private boolean impasse, reported;
    private String reason = "";

    private BlockPos takeoff, landing;
    private double across;
    private int waterY;
    private int swimRetry, lastGain;
    private double swimDistance;

    void reset() {
        Arrays.fill(banks, null);
        Arrays.fill(trees, null);
        Arrays.fill(trail, null);
        pursuit = takeoff = landing = null;
        swimRetry = retiredTrees = bankFailures = samples = loopStart = loops = 0;
        path = net = 0;
        clearPocket();
    }

    private void clearPocket() {
        pocket = start = null;
        attempts = stalled = alertUntil = 0;
        impasse = reported = false;
        reason = "";
    }

    Snapshot snapshot() {
        String phase = impasse ? "blocked" : landing != null ? "crossing" : committed() ? "detour"
            : selecting() ? "seeking_exit" : "travel";
        return new Snapshot(phase, committed() ? Math.floorMod((int) Math.round(Math.toDegrees(bearing)), 360) : -1,
            (int) net, (int) path, loops, bankFailures, attempts, reason);
    }

    boolean committed() { return start != null; }
    boolean selecting() { return pocket != null && !committed() && !impasse; }
    boolean loopDetected(int tick) { return tick < alertUntil; }
    double bearingOr(double fallback) { return committed() ? bearing : fallback; }

    /** A local turn isn't a new strategic bearing. Drop an incompatible turn, not the failed approaches. */
    void orient(double requested) {
        if (committed() && Math.cos(bearing - requested) < .2) {
            start = null;
            attempts--; // The interrupted leg wasn't a failed trial.
            stalled = 0;
        }
    }

    void crossed() {
        clearPocket();
        loopStart = samples;
    }

    boolean blocked() { return impasse; }

    void tick(Vec3d pos, int tick) {
        if (pocket != null && distance(pocket, pos) >= 64) clearPocket();
        if (samples > 0) {
            int last = (samples - 1) % trail.length;
            double step = distance(trail[last], pos);
            if (tick - times[last] > 1200 || step > 16) samples = loopStart = 0;
            else if (step < 3) return;
        }
        path = net = 0;
        Vec3d previous = pos;
        double excursion = 0;
        for (int i = samples - 1; i >= Math.max(0, samples - trail.length + 1); i--) {
            int index = i % trail.length;
            if (tick - times[index] > 1200) break;
            Vec3d old = trail[index];
            path += distance(previous, old);
            net = distance(pos, old);
            excursion = Math.max(excursion, net);
            // Tight circuits around a ravine never reach the old 22-block excursion.
            // A short shuttle can cover just five blocks each way. Require a
            // much tighter return in that case, not a single ordinary sidestep.
            if (i >= loopStart && path >= 36 && (net <= 1.5 || net <= 7 && excursion >= 10)) {
                loops++;
                loopStart = samples;
                alertUntil = tick + 1200;
                redirect(pos, "returned to a recently explored pocket");
            }
            previous = old;
        }
        trail[samples % trail.length] = pos;
        times[samples++ % trail.length] = tick;
    }

    void failedBank(Vec3d pos, double failedBearing, int tick, String why) {
        if (excludesLaunch(pos, tick)) alertUntil = tick + 1200;
        banks[bankFailures++ % banks.length] = new Bank(pos, failedBearing, tick + 12000);
        redirect(pos, why);
    }

    boolean excludesLaunch(Vec3d pos, int tick) {
        for (Bank b : banks) {
            if (b != null && tick < b.until && distance(pos, b.pos) <= 18) return true;
        }
        return false;
    }

    boolean confined(Vec3d pos) {
        if (pocket != null && !reported) return false;
        redirect(pos, "no net movement out of the local area");
        return true;
    }

    private void redirect(Vec3d pos, String why) {
        if (impasse && !reported) return;
        if (reported) {
            impasse = reported = false;
            attempts = 0;
        }
        if (pocket == null) pocket = pos;
        reason = why;
        start = null;
        stalled = 0;
        if (attempts == tried.length) markBlocked();
    }

    void commit(Vec3d pos, double heading) {
        // The loop can be detected partway through a long return. Measure
        // escape from where the player actually turned, not that early alert.
        if (attempts == 0) pocket = pos;
        start = pos;
        // The inbound leg can overlap the start of a perfectly good escape.
        // Judge a new loop only from the ground covered since the turn.
        loopStart = samples;
        tried[attempts++] = bearing = heading;
        best = stalled = 0;
    }

    /** Count only actual exploration ticks, not time spent fighting, crafting or on other orders. */
    void advance(Vec3d pos) {
        if (selecting()) {
            if (++stalled >= 96) markBlocked();
        } else if (committed()) {
            double along = (pos.x - start.x) * Math.cos(bearing) + (pos.z - start.z) * Math.sin(bearing);
            if (along >= best + 3) {
                best = along;
                stalled = 0;
            } else if (++stalled >= 120) redirect(pos, "no forward progress around the obstruction");
        }
    }

    private void markBlocked() {
        impasse = true;
        reason = "no viable surface exit after " + attempts + " detours: " + reason;
    }

    boolean takeImpasse() {
        if (!impasse || reported) return false;
        reported = true;
        return true;
    }

    /** A local sidestep is fine. A U-turn back into a failed approach is not a sidestep. */
    boolean allows(Vec3d pos, double rad, int tick) {
        if (committed() && Math.cos(rad - bearing) < -0.05) return false;
        for (int i = 0; !reported && i < attempts - (committed() ? 1 : 0); i++) {
            if (Math.cos(rad - tried[i]) > 0.78) return false;
        }
        return allowsWater(pos, rad, tick);
    }

    boolean allowsWater(Vec3d pos, double rad, int tick) {
        for (Bank b : banks) {
            if (b == null || tick >= b.until) continue;
            double d = distance(pos, b.pos);
            if (d < 8 && Math.cos(rad - b.bearing) > 0.45) return false;
            if (d >= 3 && d < 28 && (b.pos.x - pos.x) * Math.cos(rad) + (b.pos.z - pos.z) * Math.sin(rad) > 0.55 * d) return false;
        }
        return true;
    }

    double outwardGain(Vec3d pos, BlockPos target) {
        if (pocket == null) return 0;
        double gain = Math.hypot(target.getX() + .5 - pocket.x, target.getZ() + .5 - pocket.z) - distance(pos, pocket);
        return Math.clamp(gain, -12, 12) * 2;
    }

    void failedPassage(Vec3d pos, double heading, int tick) {
        if (selecting()) commit(pos, heading);
        if (committed()) {
            alertUntil = tick + 600;
            redirect(pos, "blocked route to observed land");
        }
    }

    double headingScore(Vec3d pos, double rad) {
        if (committed()) return 96 * Math.cos(rad - bearing);
        if (!selecting()) return 0;
        double x = pos.x + 14 * Math.cos(rad), z = pos.z + 14 * Math.sin(rad);
        double nearest = 14;
        for (int i = samples - 1; i >= Math.max(0, samples - trail.length); i--) {
            Vec3d p = trail[i % trail.length];
            nearest = Math.min(nearest, Math.hypot(p.x - x, p.z - z));
        }
        return 3 * nearest;
    }

    void pursueTree(BlockPos pos, int tick) {
        pursuit = pos;
        pursuitTick = tick;
    }

    void enteredWater(Vec3d pos, int tick) {
        if (pursuit != null && tick - pursuitTick <= 5 && landing == null) retireTree(pursuit, tick);
        pursuit = null;
    }

    void retireTree(BlockPos tree, int tick) {
        trees[retiredTrees++ % trees.length] = new Tree(tree.toImmutable(), tick + 1800);
    }

    boolean avoidTree(BlockPos tree, Vec3d pos, int tick) {
        if (pos.squaredDistanceTo(tree.getX() + 0.5, tree.getY() + 0.5, tree.getZ() + 0.5) <= 9) return false;
        for (Tree t : trees) {
            if (t != null && tick < t.until && Math.abs(tree.getX() - t.pos.getX()) <= 5
                    && Math.abs(tree.getZ() - t.pos.getZ()) <= 5 && Math.abs(tree.getY() - t.pos.getY()) <= 10) return true;
        }
        return false;
    }

    /** A starving traveller can still wade a short calm reach, not strike out to sea. */
    static boolean safeSwim(float health, int air, boolean threatened, double length, int entryDrop) {
        if (air < 200 || health <= 0) return false;
        if (health <= 5) return !threatened && air >= 260 && length <= 7 && entryDrop <= 1;
        if (health <= 10) return !threatened && length <= 12;
        return true;
    }

    boolean preparingSwim() { return swimming() && swimDistance == Double.POSITIVE_INFINITY; }

    /** A witnessed, breathable channel ending at a low bank with a second dry tread. */
    boolean startSwim(BlockPos feet, double heading, int tick, ShoreExit.Probe probe) {
        if (tick < swimRetry || landing != null) return false;
        Vec3d origin = Vec3d.ofBottomCenter(feet);
        // Search outwards from the requested bearing, never behind a quarry or back
        // toward pursuers, even when the land planner is selecting a fresh detour.
        for (int i = 0; i <= 16; i++) {
            double rad = heading + (i % 2 == 0 ? 1 : -1) * ((i + 1) / 2) * Math.PI / 32;
            if (!allowsWater(origin, rad, tick)) continue;
            BlockPos bank = crossing(feet, rad, probe);
            if (bank == null) continue;
            double actual = Math.atan2(bank.getZ() - feet.getZ(), bank.getX() - feet.getX());
            if (Math.cos(actual - heading) < 0.70 || !allowsWater(origin, actual, tick)
                    || !ShoreExit.continuation(bank, actual, probe)
                    || !ShoreExit.clearLane(origin, Vec3d.ofBottomCenter(bank), waterY, 0.3, false, probe)) continue;
            takeoff = feet.toImmutable();
            landing = bank;
            across = actual;
            break;
        }
        if (landing == null) return false;
        swimDistance = Double.POSITIVE_INFINITY;
        lastGain = tick;
        return true;
    }

    private BlockPos crossing(BlockPos feet, double rad, ShoreExit.Probe probe) {
        double dx = Math.cos(rad), dz = Math.sin(rad);
        double stride = 1 / Math.max(Math.abs(dx), Math.abs(dz));
        boolean wet = ShoreExit.breathable(feet, probe);
        waterY = feet.getY();
        for (int i = 1; i * stride <= 25; i++) {
            BlockPos p = feet.add((int) Math.round(i * stride * dx), waterY - feet.getY(),
                (int) Math.round(i * stride * dz));
            if (!wet) {
                if (i <= 3 && ShoreExit.dry(p, probe)) continue;
                for (int drop = 0; drop < 2 && probe.at(p) == ShoreExit.Cell.OPEN; drop++) p = p.down();
                if (!ShoreExit.breathable(p, probe)
                        || p.getY() < feet.getY() - 1 && probe.at(p.up(3)) != ShoreExit.Cell.OPEN) return null;
                waterY = p.getY();
                wet = true;
            } else if (!ShoreExit.breathable(p, probe)) {
                if (probe.at(p) == ShoreExit.Cell.SOLID) p = p.up();
                return ShoreExit.dry(p, probe) ? p : null;
            }
        }
        return null;
    }

    BlockPos swimBank() { return landing; }
    double swimBearing() { return across; }
    int swimLevel() { return waterY; }

    boolean swimming() { return landing != null; }

    void stopSwim(int tick) {
        landing = takeoff = null;
        swimRetry = tick + 180;
    }

    BlockPos swimTarget(Vec3d pos, boolean dryGround, int tick, ShoreExit.Probe probe) {
        if (landing == null) return null;
        double d = Math.hypot(pos.x - landing.getX() - 0.5, pos.z - landing.getZ() - 0.5);
        if (dryGround && d < 0.8 || d > Math.hypot(landing.getX() - takeoff.getX(), landing.getZ() - takeoff.getZ()) + 2
                || tick - lastGain >= 36 || !ShoreExit.dry(landing, probe)
                || !ShoreExit.continuation(landing, across, probe)
                || !ShoreExit.clearLane(pos, Vec3d.ofBottomCenter(landing), waterY, 0.3, false, probe)) {
            stopSwim(tick);
        } else if (d + 0.25 < swimDistance) {
            swimDistance = d;
            lastGain = tick;
        }
        return landing;
    }

    private static double distance(Vec3d a, Vec3d b) { return Math.hypot(a.x - b.x, a.z - b.z); }
}
