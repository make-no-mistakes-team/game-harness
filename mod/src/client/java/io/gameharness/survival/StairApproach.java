package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;

/** Find new surface footing for an authorized excavation. A walking
 * surface over water is not necessarily a place to cut stairs. */
final class StairApproach {
    enum Action { DIG, LOOK, APPROACH, SCOUT, BLOCKED, DESCEND }
    private final List<BlockPos> rejected = new ArrayList<>();
    private final LedgeExit.Trail trail = new LedgeExit.Trail();
    private BlockPos origin, target, lastDig;
    private int lastDigTick = -1000;
    private int localFailures;
    private int spent, last, check, progress, looks, sinceLook, refusedAt = -1;
    private float turn, initialYaw;
    private double best;
    private boolean hint;
    private Pathfinder.Plan path;

    boolean active() { return origin != null; }
    BlockPos target() { return target; }
    float turn() { return turn; }
    boolean hint() { return hint; }
    boolean owns(Pathfinder.Plan plan) { return path != null && path == plan; }
    void follow(Pathfinder.Plan plan, RouteMemory memory, int tick) {
        path = plan;
        // The rejected tread can still be the cheapest first drop from
        // the bank. Preserve this one-way refusal after the search clears.
        var first = plan.steps().getFirst();
        if (first.kind() == Pathfinder.MoveKind.STEP_UP && first.from().equals(origin))
            memory.remember(first.to(), first.from(), tick);
    }

    void clear() {
        origin = target = null;
        trail.clear();
        localFailures = 0;
        path = null;
        rejected.clear();
        spent = looks = check = 0;
        refusedAt = -1;
    }

    static boolean terrain(BlockState state) {
        return state != null && (state.isIn(BlockTags.DIRT) || state.isIn(BlockTags.BASE_STONE_OVERWORLD)
            || state.isIn(BlockTags.SAND) || state.isOf(Blocks.SANDSTONE) || state.isOf(Blocks.GRAVEL)
            || state.isOf(Blocks.CLAY) || state.isOf(Blocks.TERRACOTTA));
    }

    static boolean thin(Perception sight, BlockPos feet) {
        var floor = sight.getObserved(feet.down());
        if (floor == null) return false;
        if (floor.isIn(BlockTags.ICE)) return true;
        var below = sight.getObserved(feet.down(2));
        return below != null && (below.isAir() || !below.getFluidState().isEmpty());
    }

    static boolean wet(Perception sight, BlockPos feet) {
        var floor = sight.getObserved(feet.down());
        boolean beach = feet.getY() <= 65 && floor != null && (floor.isIn(BlockTags.SAND) || floor.isOf(Blocks.GRAVEL));
        int radius = beach ? 3 : 2;
        int remaining = beach ? 2 : 4;
        for (int x = -radius; x <= radius; x++) for (int z = -radius; z <= radius; z++) {
            for (int y = 0; y >= -2; --y) {
                var cell = sight.getObserved(feet.getX() + x, feet.getY() + y, feet.getZ() + z);
                if (cell == null || cell.getFluidState().isEmpty()) continue;
                if (x == 0 && z == 0 || --remaining == 0) return true;
                break;
            }
        }
        return false;
    }

    static boolean ready(Perception sight, BlockPos feet) {
        if (!terrain(sight.getObserved(feet.down())) || !LavaSurvey.tread(sight, feet)
                || thin(sight, feet) || sight.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ())) return false;
        // Need an adjoining bank, not just a single block above the water.
        for (var dir : Direction.Type.HORIZONTAL) {
            var next = feet.offset(dir);
            var sideBelow = sight.getObserved(next.down());
            boolean solidSide = sideBelow != null ? terrain(sideBelow)
                : sight.isSolidGeometry(next.getX(), next.getY() - 1, next.getZ());
            if (solidSide && !thin(sight, next)
                    && !sight.isNearKnownFluidAboveOrSide(next.getX(), next.getY() - 1, next.getZ()))
                return !wet(sight, feet);
        }
        return false;
    }

    // A landmark directly underneath the player offers no walking
    // direction. Only a witnessed bank can be a nearby destination.
    private static boolean bearing(BlockPos feet, BlockPos at) {
        return Math.hypot(feet.getX() - at.getX(), feet.getZ() - at.getZ()) > 2;
    }

    private boolean allowed(BlockPos feet, BlockPos at, Predicate<BlockPos> accept) {
        if (feet.getSquaredDistance(at) > 64 * 64 || Math.abs(feet.getY() - at.getY()) > 12) return false;
        for (var old : rejected) if (at.getSquaredDistance(old) < 16) return false;
        return accept.test(at);
    }

    private BlockPos select(Perception sight, BlockPos feet, Predicate<BlockPos> accept, boolean firmOnly) {
        var walked = sight.stairs().lastLanding(p -> allowed(feet, p, accept) && ready(sight, p));
        if (walked != null) return walked;
        BlockPos ground = null, landmark = null;
        double near = Double.MAX_VALUE, distance = Double.MAX_VALUE;
        for (var p : sight.observedGround()) {
            if (!terrain(sight.getObserved(p))) continue;
            var at = p.up();
            double d = feet.getSquaredDistance(at);
            if (d >= near || !allowed(feet, at, accept)) continue;
            if (ready(sight, at)) {
                near = d;
                ground = at;
            } else if (!firmOnly && d < distance && bearing(feet, at) && !thin(sight, at) && !wet(sight, at)) {
                distance = d;
                landmark = at;
            }
        }
        if (ground != null || firmOnly) return ground;
        for (var log : sight.observedLogs()) {
            double d = feet.getSquaredDistance(log);
            if (d > 9 && d < distance && bearing(feet, log) && allowed(feet, log, accept) && sight.getObserved(log) != null) {
                distance = d;
                landmark = log;
            }
        }
        return landmark;
    }

    void reject() {
        if (target != null) {
            rejected.add(target);
            localFailures++;
        }
        target = null;
        path = null;
        check = 0;
    }

    /** Charge only calls made while mining owns movement, including
     * reissued orders. A meal or a changed order ID buys no new attempt. */
    Action next(Perception sight, BlockPos feet, boolean grounded, float yaw, int tick,
                Predicate<BlockPos> accept) {
        if (active() && (tick - last > 400 || refusedAt >= 0 && tick - refusedAt >= 200
                || feet.getSquaredDistance(origin) > 72 * 72)) clear();
        last = tick;
        if (grounded && ready(sight, feet) && accept.test(feet)) {
            BlockPos chosen = feet.toImmutable();
            clear();
            lastDig = chosen;
            lastDigTick = tick;
            return Action.DIG;
        }
        // If stepping off a just-approved stair rim immediately lands in wet/thin
        // footing, retire that rim instead of walking back and forth across the seam.
        if (!active() && lastDig != null && tick - lastDigTick <= 40 && feet.getSquaredDistance(lastDig) <= 9) {
            if (!rejected.contains(lastDig)) rejected.add(lastDig);
            lastDig = null;
        }
        if (!active()) {
            origin = feet.toImmutable();
            turn = initialYaw = yaw;
        }
        if (grounded && trail.moved(feet)) localFailures = 0;
        spent++;
        if (target != null) {
            double now = feet.getSquaredDistance(target);
            if (best - now >= 1) {
                progress = spent;
                best = now;
            }
            if (spent - progress >= 36 || grounded && (now == 0 || hint && now <= 4)
                    || !accept.test(target) || !hint && !ready(sight, target)) reject();
        }
        // Never rotate through every remembered bank below a single
        // shelf just because the next one has individually solid footing.
        if (localFailures >= 5) {
            if (refusedAt < 0) refusedAt = tick;
            return Action.BLOCKED;
        }
        // A tree suggests a bearing only until a genuine landing comes into
        // view. Don't keep aiming at a trunk across the next bay.
        boolean exhausted = spent > 420 || rejected.size() >= 5;
        if ((target == null || hint) && tick >= check) {
            check = tick + (target == null ? 5 : 10);
            var landing = select(sight, feet, accept, exhausted || target != null);
            if (landing != null) {
                refusedAt = -1;
                path = null;
                target = landing;
                progress = spent;
                best = feet.getSquaredDistance(target);
                hint = !ready(sight, target);
            }
        }
        // Budget blind scouting separately from a progressing return.
        // Refusing a duplicate request must not push the retry time out.
        if (spent > 840 || exhausted && (target == null || hint && spent - progress >= 20)) {
            if (refusedAt < 0) refusedAt = tick;
            path = null;
            return Action.BLOCKED;
        }
        if (target != null) return Action.APPROACH;
        if (looks < 3 && (spent == 1 || Math.abs(MathHelper.wrapDegrees(yaw - turn)) < 12
                || spent - sinceLook >= 12)) {
            // Look to either side of one fixed orientation. Resampling
            // the yaw after each glance would wind up a full turn.
            turn = initialYaw + (looks == 0 ? 70 : looks == 1 ? -70 : -145);
            sinceLook = spent;
            looks++;
        }
        return looks < 3 || spent - sinceLook < 8 ? Action.LOOK : Action.SCOUT;
    }
}
