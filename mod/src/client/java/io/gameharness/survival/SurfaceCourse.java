package io.gameharness.survival;

import java.util.Arrays;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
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
    private Direction across;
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
            if (i >= loopStart && path >= 48 && excursion >= 22 && net <= 7) {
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
        if (pocket != null) return false;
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
        if (attempts == tried.length) blocked();
    }

    void commit(Vec3d pos, double heading) {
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
            if (++stalled >= 96) blocked();
        } else if (committed()) {
            double along = (pos.x - start.x) * Math.cos(bearing) + (pos.z - start.z) * Math.sin(bearing);
            if (along >= best + 3) {
                best = along;
                stalled = 0;
            } else if (++stalled >= 120) redirect(pos, "no forward progress around the obstruction");
        }
    }

    private void blocked() {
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
        for (Bank b : banks) {
            if (b == null || tick >= b.until) continue;
            double d = distance(pos, b.pos);
            if (d < 8 && Math.cos(rad - b.bearing) > 0.45) return false;
            if (d >= 3 && d < 28 && (b.pos.x - pos.x) * Math.cos(rad) + (b.pos.z - pos.z) * Math.sin(rad) > 0.55 * d) return false;
        }
        return true;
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

    /** A witnessed, breathable channel ending at a low bank with a second dry tread. */
    boolean startSwim(BlockPos feet, double heading, int tick, ShoreExit.Probe probe) {
        if (tick < swimRetry || landing != null) return false;
        double bestAlignment = selecting() ? -2 : 0.65;
        Vec3d origin = Vec3d.ofBottomCenter(feet);
        for (Direction dir : Direction.Type.HORIZONTAL) {
            double alignment = dir.getOffsetX() * Math.cos(heading) + dir.getOffsetZ() * Math.sin(heading);
            if (alignment <= bestAlignment) continue;
            double rad = Math.atan2(dir.getOffsetZ(), dir.getOffsetX());
            if (!allows(origin, rad, tick)) continue;
            BlockPos bank = crossing(feet, dir, probe);
            if (bank != null) {
                takeoff = feet.toImmutable();
                landing = bank;
                across = dir;
                bestAlignment = alignment;
            }
        }
        if (landing == null) return false;
        swimDistance = Double.POSITIVE_INFINITY;
        lastGain = tick;
        return true;
    }

    private static BlockPos crossing(BlockPos feet, Direction dir, ShoreExit.Probe probe) {
        BlockPos water = feet.offset(dir);
        for (int i = 0; i < 3 && ShoreExit.dry(water, probe); i++) water = water.offset(dir);
        for (int i = 0; i < 2 && probe.at(water) == ShoreExit.Cell.OPEN; i++) water = water.down();
        if (probe.at(water) != ShoreExit.Cell.WATER) return null;
        if (water.getY() < feet.getY() - 1 && probe.at(water.up(3)) != ShoreExit.Cell.OPEN) return null;
        for (int width = 1; width <= 7; width++) {
            if (probe.at(water.up()) != ShoreExit.Cell.OPEN || probe.at(water.up(2)) != ShoreExit.Cell.OPEN) return null;
            BlockPos bank = water.offset(dir);
            if (probe.at(bank) == ShoreExit.Cell.WATER) {
                water = bank;
                continue;
            }
            if (probe.at(bank) == ShoreExit.Cell.SOLID) bank = bank.up();
            if (!ShoreExit.dry(bank, probe)) return null;
            BlockPos next = bank.offset(dir);
            return ShoreExit.dry(next, probe) || ShoreExit.dry(next.up(), probe)
                && probe.at(bank.up(2)) == ShoreExit.Cell.OPEN ? bank : null;
        }
        return null;
    }

    boolean swimming() { return landing != null; }

    void stopSwim(int tick) {
        landing = takeoff = null;
        swimRetry = tick + 180;
    }

    BlockPos swimTarget(Vec3d pos, boolean dryGround, int tick, ShoreExit.Probe probe) {
        if (landing == null) return null;
        double d = Math.hypot(pos.x - landing.getX() - 0.5, pos.z - landing.getZ() - 0.5);
        if (dryGround && d < 0.8 || d > 12 || tick - lastGain >= 36 || !landing.equals(crossing(takeoff, across, probe))) {
            stopSwim(tick);
        } else if (d + 0.25 < swimDistance) {
            swimDistance = d;
            lastGain = tick;
        }
        return landing;
    }

    private static double distance(Vec3d a, Vec3d b) { return Math.hypot(a.x - b.x, a.z - b.z); }
}
