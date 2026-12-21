package io.gameharness.survival;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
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
    private final List<BlockPos> rejected = new ArrayList<>();
    private BlockPos target, listened, glance;
    private int glanceUntil, stalled, legTicks, lastCuts;
    private double closest;

    void reset() {
        pause();
        purpose = null;
        failures = 0;
        rejected.clear();
        listened = glance = null;
        distance.reset();
    }

    void pause() {
        active = false;
        target = glance = null;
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
        // A fresh local relocation starts at the latest failed face.
        // A model revising a journey retains the distance it requested.
        if (!label.equals(purpose) || "local".equals(task.source()) && distance.reached()) {
            reset();
            purpose = label;
            level = BlockPos.ofFloored(from).getY();
        }
        if (distance.request(task, from) || task.pos() != null && level != task.pos().getY()) {
            target = null;
            failures = 0;
            rejected.clear();
            listened = glance = null;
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
        target = null;
        rejected.clear();
    }

    void reject() {
        if (target == null) return;
        rejected.add(target);
        target = null;
        failures++;
    }

    // A directed journey has no resource-specific authority. Check an in-course
    // sound from the present junction, without leaving the bearing or digging to it.
    BlockPos glance(BlockPos feet, Double bearing, int tick) {
        if (glance != null && tick < glanceUntil && feet.getSquaredDistance(listened) <= 4) return glance;
        glance = null;
        if (bearing == null || Math.cos(bearing - distance.bearing()) < .6
                || listened != null && listened.getSquaredDistance(feet) < 9 * 9) return null;
        listened = feet;
        glanceUntil = tick + 10;
        glance = feet.add((int) Math.round(6 * Math.cos(bearing)), 0, (int) Math.round(6 * Math.sin(bearing)));
        return glance;
    }

    boolean alongCourse(BlockPos feet, BlockPos candidate) {
        double x = candidate.getX() - feet.getX(), z = candidate.getZ() - feet.getZ();
        double gain = x * Math.cos(distance.bearing()) + z * Math.sin(distance.bearing());
        return gain >= -1 && gain >= .35 * Math.hypot(x, z) - 1;
    }

    // Count only ticks spent on this leg, never a defensive retreat. A partial
    // route that keeps restarting at the same lip cannot hold the journey forever.
    boolean stalled(BlockPos feet, int cuts) {
        double gap = Math.sqrt(feet.getSquaredDistance(target));
        if (legTicks++ == 0 || gap < closest - .75 || cuts != lastCuts) {
            closest = gap;
            lastCuts = cuts;
            stalled = 0;
        } else stalled++;
        return stalled >= (excavating ? 180 : 90) || legTicks >= (excavating ? 1400 : 360);
    }

    /** Prefer a visible walkable extension. Only a short probe may hypothesize rock;
     * the mining planner still has to recheck every step and avoid fluids. */
    void plan(BlockPos feet, Collection<Perception.CaveSight> sights, Function<BlockPos, BlockPos> tread,
              Predicate<BlockPos> safe, boolean canMine) {
        plan(feet, sights, tread, safe, canMine, null);
    }

    void plan(BlockPos feet, Collection<Perception.CaveSight> sights, Function<BlockPos, BlockPos> tread,
              Predicate<BlockPos> safe, boolean canMine, Perception terrain) {
        // After the ordinary alternatives fail, allow one newly seen dry
        // extension to reopen the route, but no more speculative excavation.
        if (failures >= 4) return;
        legTicks = stalled = 0;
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
            if (stand == null || !usable(stand, safe) || !alongCourse(feet, stand)
                    || Math.abs(stand.getY() - level) > Math.max(4, Math.abs(feet.getY() - level))) continue;
            double score = gain - .6 * Math.abs(x * dz - z * dx) - 1.5 * Math.abs((double) stand.getY() - level);
            if (score > best) {
                target = stand;
                best = score;
            }
        }
        // A sunlit bank or a gallery in unfamiliar rock may never be labelled
        // a cave. Check remembered footing along the course before tunnelling.
        if (terrain != null && target == null) {
            for (int turn : new int[]{0, -1, 1, -2, 2}) {
                double angle = heading + turn * Math.PI / 8;
                for (int range = 12; range >= 4; range--) {
                    var column = feet.add((int) Math.round(range * Math.cos(angle)), 0,
                        (int) Math.round(range * Math.sin(angle)));
                    for (int y = -3; y <= 3; y++) {
                        var stand = column.up(y);
                        if (!LavaSurvey.tread(terrain, stand) || !usable(stand, safe)
                                || Math.abs(stand.getY() - level) > Math.max(4, Math.abs(feet.getY() - level))) continue;
                        double score = range * Math.cos(angle - heading) - Math.abs(turn) * 2
                            - Math.abs(stand.getY() - level);
                        if (score > best) {
                            target = stand;
                            best = score;
                        }
                    }
                }
            }
        }
        if (target != null || !canMine || exhausted()) return;
        int dy = Integer.compare(level, feet.getY()) * (int) Math.min(4L, Math.abs((long) level - feet.getY()));
        for (int attempt = 0; attempt < 3; attempt++) {
            double angle = heading + (attempt == 0 ? 0 : attempt == 1 ? Math.PI / 3 : -Math.PI / 3);
            BlockPos end = feet.add((int) Math.round(8 * Math.cos(angle)), dy, (int) Math.round(8 * Math.sin(angle)));
            if (!usable(end, safe)) continue;
            target = end;
            excavating = true;
            return;
        }
    }

    private boolean usable(BlockPos pos, Predicate<BlockPos> safe) {
        for (var blocked : rejected) if (blocked.getSquaredDistance(pos) <= 4) return false;
        return safe.test(pos);
    }
}
