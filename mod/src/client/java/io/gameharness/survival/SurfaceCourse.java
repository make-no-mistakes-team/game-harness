package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Physical travel memory. Reissuing an order neither erases a failure nor counts as progress. */
final class SurfaceCourse {
    record Snapshot(String phase, int bearingDegrees, int recentNetBlocks, int recentPathBlocks,
                    int loops, int bankFailures, int attempts, String reason) {}
    private record Approach(Vec3d pos, double bearing, int until) {}
    private record Tree(BlockPos pos, int until) {}
    private final Approach[] banks = new Approach[8];
    private final Approach[] blockedSteps = new Approach[6];
    private final Tree[] trees = new Tree[8];
    private int bankFailures, stepFailures, retiredTrees;
    private BlockPos pursuit;
    private int pursuitTick;

    // Three-block chords filter out footsteps, head bumps and shore bobbing, while
    // retaining a whole out-and-back even when it crosses several local sectors.
    private final Vec3d[] trail = new Vec3d[48];
    private final int[] times = new int[trail.length];
    private int samples, loopStart, pocketStart, loops, alertUntil;
    private Task leg;
    private double requested = Double.NaN;
    private double path, net;
    private Vec3d pocket, start;
    private double bearing, best;
    private int attempts, stalled;
    private final double[] tried = new double[3];
    private boolean impasse, reported, backout;
    private String reason = "";

    // The local escape bearing and the requested journey have different finish
    // lines. Keep this evidence through a detour, crossing or short interruption.
    private Vec3d legStart, lastStride;
    private double axis, furthest, pathWithoutGain, excessTravel, peak;
    private int lastStrideTick, ticksWithoutGain, riseAllowance, repairs;
    private final ArrayDeque<Vec3d> landings = new ArrayDeque<>();
    private List<Vec3d> circuit = List.of();
    private int circuitUntil;

    // The coarse trail never samples a two-block bank. Record actual
    // supported positions along this bearing, even across a short handoff.
    // A single trip back is legitimate. A second return after leaving the
    // same tread twice is evidence that the route needs a different exit.
    private boolean repeatedLanding(Vec3d pos, int tick) {
        if (!landings.isEmpty() && distance(landings.getLast(), pos) < .5) return false;
        boolean away = false;
        int visits = 0, count = 0;
        for (var earlier : landings.reversed()) {
            count++;
            double dx = earlier.x - pos.x, dz = earlier.z - pos.z;
            double d2 = dx * dx + dz * dz;
            if (d2 >= 1.5 * 1.5) away = true;
            else if (away && d2 <= .6 * .6 && Math.abs(earlier.y - pos.y) < .75) {
                if (++visits == 2) break;
                away = false;
            }
        }
        if (visits == 2) {
            while (landings.size() > count) landings.removeFirst();
            circuit = List.copyOf(landings);
            circuitUntil = tick + 240;
            landings.clear();
        }
        if (landings.size() == 32) landings.removeFirst();
        landings.addLast(pos);
        return visits == 2;
    }

    private void clearLandings() {
        landings.clear();
        circuit = List.of();
    }

    void observeAxis(Vec3d pos, double heading, boolean supported, int tick) {
        if (lastStride != null && tick == lastStrideTick) return;
        if (legStart == null || tick - lastStrideTick > 1200 || Math.cos(heading - axis) < .7
                || distance(pos, lastStride) > 8) {
            legStart = lastStride = pos;
            axis = heading;
            furthest = pathWithoutGain = excessTravel = 0;
            ticksWithoutGain = riseAllowance = repairs = 0;
            peak = pos.y;
            clearLandings();
        }
        // A trip to a workstation elsewhere earns no movement on this leg.
        if (lastStrideTick + 1 != tick) {
            if (distance(pos, lastStride) > 2) landings.clear();
            legStart = legStart.add(pos.subtract(lastStride));
            lastStride = pos;
        }
        lastStrideTick = tick;
        double along = (pos.x - legStart.x) * Math.cos(axis) + (pos.z - legStart.z) * Math.sin(axis);
        double moved = distance(lastStride, pos);
        if (moved >= .5) {
            pathWithoutGain += moved;
            excessTravel += moved;
            lastStride = pos;
        }
        ticksWithoutGain++;
        if (supported && along >= furthest + 3) {
            // Normal forward travel can pay for a short contour, but small
            // positive gains cannot renew a much longer sideways crossing.
            excessTravel = pathWithoutGain <= 1.5 * (along - furthest)
                ? 0 : Math.max(0, excessTravel - 2 * (along - furthest));
            furthest = along;
            peak = pos.y;
            pathWithoutGain = 0;
            ticksWithoutGain = riseAllowance = 0;
            clearLandings();
            if (excessTravel < 10) repairs = 0;
        }
        if (supported && pos.y >= peak + 1.5 && along >= furthest - 1) {
            // A new tread on a staircase merits time to finish the rise. The
            // same summit never pays twice and cannot erase sideways mileage.
            riseAllowance += 60;
            peak = pos.y;
        }
        boolean repeated = supported && repeatedLanding(pos, tick);
        if (repairs < 2 && (repeated || ticksWithoutGain - riseAllowance >= 200 * (repairs + 1)
                || excessTravel >= 20 * (repairs + 1))) {
            repairs++;
            alertUntil = tick + 600;
            redirect(pos, repeated ? "repeated the same bank or stair" : "no sustained progress along the requested bearing");
        }
    }

    boolean drifting(int tick) { return repairs > 0 && tick - lastStrideTick <= 1; }
    boolean stalledAxis(int tick) { return repairs == 2 && tick - lastStrideTick <= 1; }

    String axisReport() {
        return "blocked bearing, " + Math.round(pathWithoutGain) + " blocks traveled in "
            + ticksWithoutGain + " active ticks since the last three-block advance";
    }

    /** A witnessed onward passage may end a stale local detour, but must
     * still respect a physical rejection at this stance. */
    boolean allowsPassage(Vec3d pos, double rad, int tick) {
        return !blockedStep(pos, rad, tick) && allowsWater(pos, rad, tick);
    }

    void rejoined() {
        clearPocket();
        loopStart = samples;
    }

    final ChannelSwim channel = new ChannelSwim();
    final BankWalk bankWalk = new BankWalk();
    final Shoreline shoreline = new Shoreline();
    private BlockPos takeoff, landing;
    private boolean dryApproach, touchedWater;
    private double across;
    private int waterY;
    private int swimRetry, lastGain;
    private double swimDistance;

    void reset() {
        Arrays.fill(banks, null);
        Arrays.fill(blockedSteps, null);
        Arrays.fill(trees, null);
        Arrays.fill(trail, null);
        pursuit = takeoff = landing = null;
        channel.reset();
        bankWalk.reset();
        shoreline.reset();
        leg = null;
        legStart = lastStride = null;
        clearLandings();
        repairs = 0;
        requested = Double.NaN;
        swimRetry = retiredTrees = bankFailures = stepFailures = loops = 0;
        restartTrail();
        clearPocket();
    }

    private void clearPocket() {
        pocket = start = null;
        attempts = stalled = alertUntil = 0;
        impasse = reported = false;
        reason = "";
    }

    Snapshot snapshot() { return snapshot(false); }

    Snapshot snapshot(boolean boating) {
        String phase = boating || swimming() ? "crossing" : impasse ? "blocked" : committed() ? "detour"
            : selecting() ? "seeking_exit" : "travel";
        return new Snapshot(phase, committed() ? Math.floorMod((int) Math.round(Math.toDegrees(bearing)), 360) : -1,
            (int) net, (int) path, loops, bankFailures, attempts, reason);
    }

    boolean committed() { return start != null; }
    boolean selecting() { return pocket != null && !committed() && !impasse; }
    boolean loopDetected(int tick) { return tick < alertUntil; }
    double bearingOr(double fallback) { return committed() ? bearing : fallback; }
    boolean canBackOut() { return selecting() && stalled >= 12; }
    boolean backingOut() { return committed() && backout; }

    /** A local bypass needn't commandeer the next sixty blocks. Only rejoin
     * once we've cleared the pocket and can see a safe stretch on the axis. */
    boolean rejoin(Vec3d pos, double axis, int tick, ShoreExit.Probe probe) {
        if (!committed() || distance(pos, start) < 12 || Math.cos(bearing - axis) < -.5
                || blockedStep(pos, axis, tick) || !allowsWater(pos, axis, tick)) return false;
        double dx = Math.cos(axis), dz = Math.sin(axis);
        for (int d = 1; d <= 4; d++) {
            if (!ShoreExit.dry(BlockPos.ofFloored(pos.x + d * dx, pos.y, pos.z + d * dz), probe)) return false;
        }
        clearPocket();
        return true;
    }

    /** A route belongs to its search. Keep physical hazards when switching
     * purposes, but don't append an unrelated excursion to the loop detector. */
    boolean beginLeg(Task task, Vec3d from, int tick) {
        int last = (samples - 1) % trail.length;
        boolean displaced = samples > 0 && (distance(trail[last], from) > 6 || tick - times[last] > 1200);
        boolean same = leg != null && (ResourceExpedition.supports(leg) && ResourceExpedition.supports(task)
            && !ResourceExpedition.directed(leg) && !ResourceExpedition.directed(task)
            || leg.kind() == task.kind() && Objects.equals(leg.target(), task.target()));
        leg = task;
        if (same && !displaced) return false;
        requested = Double.NaN;
        loops = 0;
        restartTrail();
        clearPocket();
        return true;
    }

    private void restartTrail() {
        samples = loopStart = pocketStart = 0;
        path = net = 0;
    }

    /** A local turn isn't a new strategic bearing. Drop an incompatible turn, not the failed approaches. */
    void orient(double requested) {
        if (Double.isFinite(this.requested) && Math.cos(requested - this.requested) > .9999) return;
        if (Double.isFinite(this.requested) && Math.cos(requested - this.requested) < .2) {
            // Walking back along the inbound route is now the actual order.
            restartTrail();
            clearLandings();
            clearPocket();
        }
        this.requested = requested;
        if (committed() && Math.cos(bearing - requested) < .2) {
            start = null;
            attempts--; // The interrupted leg wasn't a failed trial.
            stalled = 0;
        }
    }

    void crossed() {
        shoreline.reset();
        clearPocket();
        loopStart = samples;
    }

    boolean blocked() { return impasse; }

    void tick(Vec3d pos, int tick) {
        if (pocket != null && distance(pocket, pos) >= 64) clearPocket();
        if (samples > 0) {
            int last = (samples - 1) % trail.length;
            double step = distance(trail[last], pos);
            if (tick - times[last] > 1200 || step > 16) restartTrail();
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
            // Committing a bypass excuses a single retrace, not repeated laps
            // in a small pocket split across walking, swimming and local turns.
            boolean localCircuit = i >= pocketStart && excursion <= 16 && net <= 4;
            boolean returned = i >= loopStart && (net <= 1.5 || net <= 7 && excursion >= 10);
            if ((returned || localCircuit) && path >= 36 && Math.abs(pos.y - old.y) < 3) {
                loops++;
                pocketStart = loopStart = samples;
                alertUntil = tick + 1200;
                redirect(pos, "returned to a recently explored pocket");
            }
            previous = old;
        }
        trail[samples % trail.length] = pos;
        times[samples++ % trail.length] = tick;
    }

    /** A route ending on the circuit isn't an escape. Keep intermediate
     * treads usable and allow a different elevation or a new model bearing. */
    boolean revisits(BlockPos target, int tick) {
        if (tick < circuitUntil) for (var p : circuit) {
            if (Math.abs(p.y - target.getY()) < .75
                    && Math.hypot(p.x - target.getX() - .5, p.z - target.getZ() - .5) < 1) return true;
        }
        if (!loopDetected(tick) || pocketStart == 0) return false;
        for (int i = pocketStart - 1; i >= Math.max(0, samples - trail.length); i--) {
            int index = i % trail.length;
            if (tick - times[index] > 1200) break;
            Vec3d p = trail[index];
            if (Math.abs(p.y - target.getY()) < 2
                    && Math.hypot(p.x - target.getX() - .5, p.z - target.getZ() - .5) <= 2) return true;
        }
        return false;
    }

    void failedBank(Vec3d pos, double failedBearing, int tick, String why) {
        if (excludesLaunch(pos, tick)) alertUntil = tick + 1200;
        banks[bankFailures++ % banks.length] = new Approach(pos, failedBearing, tick + 12000);
        redirect(pos, why);
    }

    boolean excludesLaunch(Vec3d pos, int tick) {
        for (Approach b : banks) {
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
        commit(pos, heading, heading);
    }

    void commit(Vec3d pos, double heading, double axis) {
        backout = canBackOut() && Math.cos(heading - axis) < -.05;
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
            if (++stalled >= 48) markBlocked();
        } else if (committed()) {
            double along = (pos.x - start.x) * Math.cos(bearing) + (pos.z - start.z) * Math.sin(bearing);
            if (backout && along >= 6) {
                redirect(pos, "backed out to look for another approach");
            } else if (along >= best + 3) {
                best = along;
                stalled = 0;
            } else if (++stalled >= 64) redirect(pos, "no forward progress around the obstruction");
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
        int failures = attempts - (committed() ? 1 : 0);
        if (!reported && failures > 0 && distance(pocket, pos) < 16) {
            for (int i = 0; i < failures; i++) {
                if (Math.cos(rad - tried[i]) > 0.78) return false;
            }
        }
        return !blockedStep(pos, rad, tick) && allowsWater(pos, rad, tick);
    }

    private boolean blockedStep(Vec3d pos, double rad, int tick) {
        for (Approach a : blockedSteps) {
            if (a != null && tick < a.until && Math.abs(a.pos.y - pos.y) < 1.5
                    && a.pos.squaredDistanceTo(pos) < 16 && Math.cos(rad - a.bearing) > .85) return true;
        }
        return false;
    }

    boolean allowsWater(Vec3d pos, double rad, int tick) {
        for (Approach b : banks) {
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
        blockedSteps[stepFailures++ % blockedSteps.length] = new Approach(pos, heading, tick + 240);
        if (pocket == null || reported) confined(pos);
        if (selecting()) commit(pos, heading);
        if (committed()) {
            alertUntil = tick + 600;
            redirect(pos, "blocked route to observed land");
        }
    }

    double headingScore(Vec3d pos, double rad) {
        double alignment = committed() ? 96 * Math.cos(rad - bearing) : 0;
        if (samples == 0) return alignment;
        // A turn onto our own approach isn't fresh ground. Check close as well
        // as far so a short shuttle doesn't look open beyond the old trail.
        double dx = Math.cos(rad), dz = Math.sin(rad);
        double near = 6, far = 14;
        for (int i = samples - 1; i >= Math.max(0, samples - trail.length); i--) {
            Vec3d p = trail[i % trail.length];
            if (Math.abs(p.y - pos.y) >= 3) continue;
            double x = p.x - pos.x, z = p.z - pos.z;
            near = Math.min(near, Math.hypot(x - 6 * dx, z - 6 * dz));
            far = Math.min(far, Math.hypot(x - 14 * dx, z - 14 * dz));
        }
        boolean escapingCircuit = pocketStart > 0 && pocketStart > samples - trail.length;
        double nearWeight = selecting() ? (escapingCircuit ? 14 : 5) : 3;
        return alignment + nearWeight * (near - 6) + 2 * (far - 14);
    }

    void pursueTree(BlockPos pos, int tick) {
        pursuit = pos;
        pursuitTick = tick;
    }

    void enteredWater(Vec3d pos, int tick) {
        if (pursuit != null && tick - pursuitTick <= 5 && !swimming()) retireTree(pursuit, tick);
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

    boolean preparingSwim() { return landing != null && swimDistance == Double.POSITIVE_INFINITY; }

    boolean approachingWater() {
        return channel.active() ? !channel.entered() : landing != null && dryApproach;
    }

    /** A witnessed, breathable channel ending at a low bank with a second dry tread. */
    boolean startSwim(BlockPos feet, double heading, int tick, ShoreExit.Probe probe) {
        return startSwim(feet, heading, tick, probe, null);
    }

    boolean startSwim(BlockPos feet, double heading, int tick, ShoreExit.Probe probe, BlockPos destination) {
        if (tick < swimRetry || landing != null || channel.active()) return false;
        Vec3d origin = Vec3d.ofBottomCenter(feet);
        // Search outwards from the requested bearing, never behind a quarry or back
        // toward pursuers, even when the land planner is selecting a fresh detour.
        for (int i = 0; i <= 16; i++) {
            double rad = heading + (i % 2 == 0 ? 1 : -1) * ((i + 1) / 2) * Math.PI / 32;
            if (!allowsWater(origin, rad, tick)) continue;
            BlockPos bank = crossing(feet, rad, probe);
            if (bank == null || ShoreExit.dry(feet, probe)
                    && (revisits(bank, tick) || !clearsLip(feet, bank, heading, probe))) continue;
            if (destination != null && !ChannelSwim.usefulStop(feet, destination, bank, probe)) continue;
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
        dryApproach = ShoreExit.dry(feet, probe);
        touchedWater = false;
        swimDistance = Double.POSITIVE_INFINITY;
        lastGain = tick;
        return true;
    }

    /** A diagonal across one wet corner can end back on the same beach.
     * For a very short gap, require onward steps on the requested bearing.
     * This never rules out an exit for a player already in the water. */
    private static boolean clearsLip(BlockPos feet, BlockPos bank, double heading, ShoreExit.Probe probe) {
        double advance = TerrainPassage.gain(feet, bank, heading);
        if (advance >= 3) return true;
        for (Direction dir : Direction.Type.HORIZONTAL) {
            BlockPos next = ShoreExit.tread(bank, dir, probe);
            if (next != null && TerrainPassage.gain(bank, next, heading) > .25
                    && TerrainPassage.gain(feet, next, heading) >= 3 - 1e-6
                    && ShoreExit.continuation(next, heading, probe)) return true;
        }
        return false;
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
                // Keep a return tread within reach of a swimmer.
                if (probe.at(p) == ShoreExit.Cell.OPEN) p = p.down();
                if (!ShoreExit.breathable(p, probe)) return null;
                waterY = p.getY();
                wet = true;
            } else if (!ShoreExit.breathable(p, probe)) {
                if (probe.at(p) == ShoreExit.Cell.SOLID) p = p.up();
                return ShoreExit.dry(p, probe) ? p : null;
            }
        }
        return null;
    }

    BlockPos swimBank() { return channel.committed() ? channel.bank() : landing; }
    double swimBearing() { return channel.committed() ? channel.bearing() : across; }
    int swimLevel() { return channel.committed() ? channel.level() : waterY; }

    boolean swimming() { return landing != null || channel.committed(); }

    boolean canInspectChannel(int tick) { return !swimming() && tick >= swimRetry && !channel.active(); }

    void stopSwim(int tick) {
        channel.end(tick);
        landing = takeoff = null;
        swimRetry = tick + 180;
    }

    BlockPos swimTarget(Vec3d pos, boolean dryGround, int tick, ShoreExit.Probe probe) {
        return swimTarget(pos, dryGround, false, tick, probe);
    }

    boolean landedAfterSwim(BlockPos feet, BlockPos bank, ShoreExit.Probe probe) {
        return touchedWater && feet.equals(bank) && ShoreExit.dry(bank, probe);
    }

    BlockPos swimTarget(Vec3d pos, boolean dryGround, boolean wet, int tick, ShoreExit.Probe probe) {
        if (landing == null) return null;
        if (wet) {
            touchedWater = true;
            dryApproach = false;
        }
        double d = Math.hypot(pos.x - landing.getX() - 0.5, pos.z - landing.getZ() - 0.5);
        if (dryGround && landing.equals(BlockPos.ofFloored(pos))
                || d > Math.hypot(landing.getX() - takeoff.getX(), landing.getZ() - takeoff.getZ()) + 2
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
