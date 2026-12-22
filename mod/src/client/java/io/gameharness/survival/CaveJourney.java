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
    private int level, walkMisses, cutMisses;
    private boolean active, excavating, survey, higherCourse;
    // A viewless detour consumes a physical allowance. Renaming or
    // redirecting a journey while still inside the rock cannot renew it.
    static final int SURVEY_CUT_LIMIT = 12;
    private int blindCuts, countedAt;
    private BlockPos lastView;
    private final List<BlockPos> rejected = new ArrayList<>();
    private BlockPos target, listened, glance;
    private int glanceUntil, stalled, legTicks, lastCuts;
    private double closest;

    void reset() {
        blindCuts = countedAt = 0;
        lastView = null;
        newOrder();
    }

    void newOrder() {
        pause();
        survey = higherCourse = false;
        purpose = null;
        walkMisses = cutMisses = 0;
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
        return admit(task, from, inCave, false);
    }

    boolean admit(TaskRunner.Task task, Vec3d from, boolean inCave, boolean ceiling) {
        if (!ResourceExpedition.directed(task)) {
            pause();
            return false;
        }
        String label = task.target();
        if (!ceiling && (label.startsWith("seek:surface:") || !inCave && !label.startsWith("seek:underground:")
                && !label.equals(purpose))) {
            pause();
            return false;
        }
        // Revising the same journey retains the distance already earned.
        if (!label.equals(purpose)) {
            newOrder();
            purpose = label;
            level = BlockPos.ofFloored(from).getY();
        }
        boolean redirect = distance.request(task, from);
        if (redirect || task.pos() != null && level != task.pos().getY()) {
            higherCourse = task.pos() != null && task.pos().getY() - from.y >= 5;
            target = null;
            walkMisses = cutMisses = 0;
            rejected.clear();
            listened = glance = null;
        }
        if (task.pos() != null) level = task.pos().getY();
        survey = ceiling && !label.startsWith("seek:underground:");
        active = true;
        return true;
    }

    void observe(Vec3d pos, String biome, double heading, int tick) {
        if (!distance.hasBearing()) distance.choose(heading);
        distance.observe(pos, biome, tick);
    }

    boolean active() { return active; }
    boolean surveying() { return active && survey; }
    int blindCuts() { return blindCuts; }

    BlockPos lastView() { return lastView; }

    void observeView(BlockPos feet, boolean open, boolean cut, int tick) {
        if (open && active) lastView = feet.toImmutable();
        observeView(open, cut, tick);
    }

    void observeView(boolean open, boolean cut, int tick) {
        if (!active) return;
        if (open) blindCuts = 0;
        else if (cut && excavating && countedAt != tick) {
            countedAt = tick;
            blindCuts++;
        }
    }

    boolean needsBearing(BlockPos feet) {
        // A tunnel to a new elevation may have to cross a long stretch
        // of rock. Count only the horizontal probe against the view limit.
        return surveying() && blindCuts >= SURVEY_CUT_LIMIT && Math.abs(feet.getY() - level) <= 4;
    }
    int level() { return level; }
    double heading() { return distance.bearing(); }

    // The Y on a survey is a preference, but walking past a high
    // structure below its deck should not exhaust the search by default.
    boolean wantsRise(BlockPos feet, TaskRunner.Task task) {
        return surveying() && higherCourse && task.pos() != null && !hasLeg()
            && level - feet.getY() >= 5 && distance.hasBearing();
    }
    int netBlocks() { return distance.netBlocks(); }
    int creditedBlocks() { return distance.creditedBlocks(); }
    boolean reached() { return distance.reached(); }
    boolean hasLeg() { return target != null; }
    BlockPos target() { return target; }

    private int horizon(BlockPos feet, Perception sight, double east, double south) {
        // A brief rise beside a longer level lane is a poor reason to
        // stop and replan on the hillside. Give both the same finish line.
        for (int d = 11; d >= 8; d--) {
            for (int offset = -2; offset <= 2; offset++) {
                var ahead = feet.add((int) Math.round(east * d - south * offset), 0,
                    (int) Math.round(south * d + east * offset));
                for (int y = -1; y <= 1; y++) {
                    if (LavaSurvey.tread(sight, ahead.up(y))) return d - 1;
                }
            }
        }
        return 6;
    }

    Pathfinder.Goal goal(BlockPos feet, Perception sight, Predicate<BlockPos> safe) {
        var exact = Pathfinder.Goal.near(target, 1.8);
        if (!surveying()) return exact;
        // A view across a gulf is evidence of open space, not a destination
        // worth retracing the entire bank for. Search for a reachable shelf
        // along the requested bearing in the same pass as the preferred one.
        double east = Math.cos(distance.bearing()), south = Math.sin(distance.bearing());
        int height = Math.abs(feet.getY() - level);
        int reach = excavating ? 0 : horizon(feet, sight, east, south);
        return new Pathfinder.Goal() {
            double forward(int x, int z) {
                return (x - feet.getX()) * east + (z - feet.getZ()) * south;
            }

            double across(int x, int z) {
                return Math.abs((x - feet.getX()) * south - (z - feet.getZ()) * east);
            }

            public boolean isSatisfied(int x, int y, int z) {
                if (excavating) return exact.isSatisfied(x, y, z);
                double gain = forward(x, z);
                if (gain < reach && !(reach == 6 && gain >= 3 && exact.isSatisfied(x, y, z))
                        || across(x, z) > gain + 1
                        || Math.abs(y - level) > Math.max(12, height)) return false;
                var landing = new BlockPos(x, y, z);
                return LavaSurvey.tread(sight, landing) && usable(landing, safe);
            }

            public double heuristic(int x, int y, int z) {
                if (excavating) return exact.heuristic(x, y, z);
                return 4.5 * Math.max(0, reach - forward(x, z)) + 1.5 * across(x, z)
                    + (higherCourse ? 3 : 1) * Math.max(0, Math.abs(y - level) - height);
            }

            public boolean acceptsPartial(int x, int y, int z) {
                // A replan starts at the new feet. One sideways or downhill
                // step toward distant air does not pay for another attempt.
                double gain = forward(x, z);
                if (excavating && height - Math.abs(y - level) >= 2 && gain >= 0) return true;
                if (gain < 3 || across(x, z) > gain + 1) return false;
                var landing = new BlockPos(x, y, z);
                return excavating || LavaSurvey.tread(sight, landing) && usable(landing, safe);
            }

            public boolean allowsStep(Pathfinder.Step step) {
                var p = step.to();
                // A survey needs a way back. Follow a witnessed stair or
                // switchback rather than jumping into a lower gallery the
                // player cannot climb out of. Deliberate digs are separate.
                if (!excavating && step.kind() == Pathfinder.MoveKind.DROP) {
                    var from = step.from();
                    if (from.getY() - p.getY() != 1 || !Pathfinder.dry(sight.getObserved(p.up(2)))
                            || !Perception.isSolidSupport(sight.getObserved(from.down()))
                            || RouteExecutor.isPhysicallyUnjumpableSurface(
                                Pathfinder.surface(p.down(), sight.getObserved(p.down())),
                                Pathfinder.surface(from.down(), sight.getObserved(from.down())))) return false;
                }
                // Keep the first search on the upper shelf even just after
                // cresting it. A failed walk can still open the lower flank.
                if (higherCourse && !excavating && walkMisses == 0
                        && p.getY() < Math.min(feet.getY(), level) - 1) return false;
                return forward(p.getX(), p.getZ()) >= -3 && across(p.getX(), p.getZ()) <= 14;
            }
        };
    }
    boolean excavating() { return excavating; }
    boolean exhausted() { return cutMisses >= 3; }
    ResourceExpedition.Snapshot snapshot() { return distance.snapshot(true, !rejected.isEmpty(), exhausted()); }

    void arrive() {
        walkMisses = cutMisses = 0;
        target = null;
        rejected.clear();
    }

    void reject() {
        if (target == null) return;
        rejected.add(target);
        target = null;
        if (excavating) cutMisses++;
        else walkMisses++;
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
        // A survey can choose a different reachable shelf than the original
        // sighting. Match goal()'s forward gain even when the path skirts a
        // gulf. Actual excavation still has to approach the named endpoint.
        double gap = surveying() && !excavating
            ? (target.getX() - feet.getX()) * Math.cos(distance.bearing())
                + (target.getZ() - feet.getZ()) * Math.sin(distance.bearing())
            : Math.sqrt(feet.getSquaredDistance(target));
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
        // A shelf across a gap can look promising at several points and
        // fail every walking search. Keep a separate allowance for short
        // cuts, without revisiting those same destinations indefinitely.
        boolean tryTreads = walkMisses < 3;
        if (!tryTreads && exhausted()) return;
        legTicks = stalled = 0;
        double heading = distance.bearing();
        double dx = Math.cos(heading), dz = Math.sin(heading);
        double best = Double.NEGATIVE_INFINITY;
        excavating = false;
        if (tryTreads) for (var sight : sights) {
            BlockPos pos = sight.pos();
            double range = feet.getSquaredDistance(pos);
            if (range > (survey ? 32 * 32 : 24 * 24) || range < 9 || sight.skyLight() > 11) continue;
            double x = pos.getX() - feet.getX(), z = pos.getZ() - feet.getZ();
            double gain = x * dx + z * dz;
            if (gain < 2) continue;
            BlockPos stand = tread.apply(pos);
            if (stand == null || !usable(stand, safe) || !alongCourse(feet, stand)
                    || Math.abs(stand.getY() - level) > Math.max(survey ? 12 : 4, Math.abs(feet.getY() - level))) continue;
            boolean climbing = survey && higherCourse && level - feet.getY() >= 5;
            double score = gain - .6 * Math.abs(x * dz - z * dx)
                - (survey && !climbing ? .35 : 1.5) * Math.abs((double) stand.getY() - level);
            if (score > best) {
                target = stand;
                best = score;
            }
        }
        // A sunlit bank or a gallery in unfamiliar rock may never be labelled
        // a cave. Check remembered footing along the course before tunnelling.
        if (tryTreads && terrain != null && target == null) {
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
        if (target != null || !canMine || exhausted() || needsBearing(feet)) return;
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
