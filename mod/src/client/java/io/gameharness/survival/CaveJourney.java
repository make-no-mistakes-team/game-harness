package io.gameharness.survival;

import java.util.Collection;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A bearing through a cave, not a request to climb out and survey the surface. */
final class CaveJourney {
    private final ResourceExpedition distance = new ResourceExpedition();
    private String purpose;
    private int level, failures;
    private boolean active, excavating;
    private BlockPos target, rejected;

    void reset() {
        pause();
        purpose = null;
        failures = 0;
        rejected = null;
        distance.reset();
    }

    void pause() {
        active = false;
        target = null;
        distance.pause();
    }

    boolean admit(TaskRunner.Task task, Vec3d from, boolean inCave) {
        if (!ResourceExpedition.directed(task)) {
            pause();
            return false;
        }
        String label = task.target();
        if (label.startsWith("seek:surface:") || !inCave && !label.startsWith("seek:underground:")
                && !label.equals(purpose)) {
            pause();
            return false;
        }
        if (!label.equals(purpose)) {
            reset();
            purpose = label;
            level = BlockPos.ofFloored(from).getY();
        }
        if (distance.request(task, from) || task.pos() != null && level != task.pos().getY()) {
            target = null;
            failures = 0;
            rejected = null;
        }
        if (task.pos() != null) level = task.pos().getY();
        active = true;
        return true;
    }

    void observe(Vec3d pos, String biome, double heading, int tick) {
        if (!distance.hasBearing()) distance.choose(heading);
        distance.observe(pos, biome, tick);
    }

    boolean active() { return active; }
    int level() { return level; }
    int netBlocks() { return distance.netBlocks(); }
    boolean reached() { return distance.reached(); }
    boolean hasLeg() { return target != null; }
    BlockPos target() { return target; }
    boolean excavating() { return excavating; }
    boolean exhausted() { return failures >= 3; }
    ResourceExpedition.Snapshot snapshot() { return distance.snapshot(true, failures > 0, exhausted()); }

    void arrive() {
        failures = 0;
        rejected = target = null;
    }

    void reject() {
        if (target == null) return;
        rejected = target;
        target = null;
        failures++;
    }

    /** Prefer a visible walkable extension. Only a short probe may hypothesize rock;
     * the mining planner still has to recheck every step and avoid fluids. */
    void plan(BlockPos feet, Collection<Perception.CaveSight> sights, Function<BlockPos, BlockPos> tread,
              Predicate<BlockPos> safe, boolean canMine) {
        double heading = distance.bearing();
        double dx = Math.cos(heading), dz = Math.sin(heading);
        double best = Double.NEGATIVE_INFINITY;
        excavating = false;
        for (var sight : sights) {
            BlockPos pos = sight.pos();
            double range = feet.getSquaredDistance(pos);
            if (range > 24 * 24 || range < 9 || sight.skyLight() > 11) continue;
            double x = pos.getX() - feet.getX(), z = pos.getZ() - feet.getZ();
            double gain = x * dx + z * dz;
            if (gain < 2) continue;
            BlockPos stand = tread.apply(pos);
            if (stand == null || !usable(stand, safe)) continue;
            double score = gain - .6 * Math.abs(x * dz - z * dx) - 1.5 * Math.abs((double) stand.getY() - level);
            if (score > best) {
                target = stand;
                best = score;
            }
        }
        if (target != null || !canMine) return;
        int dy = Integer.compare(level, feet.getY()) * (int) Math.min(4L, Math.abs((long) level - feet.getY()));
        for (int attempt = failures; attempt < 3; attempt++) {
            double angle = heading + (attempt == 0 ? 0 : attempt == 1 ? Math.PI / 3 : -Math.PI / 3);
            BlockPos end = feet.add((int) Math.round(8 * Math.cos(angle)), dy, (int) Math.round(8 * Math.sin(angle)));
            if (!usable(end, safe)) continue;
            target = end;
            excavating = true;
            return;
        }
    }

    private boolean usable(BlockPos pos, Predicate<BlockPos> safe) {
        return (rejected == null || rejected.getSquaredDistance(pos) > 4) && safe.test(pos);
    }
}
