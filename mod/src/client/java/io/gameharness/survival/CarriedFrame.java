package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.CellProbe;
import io.gameharness.survival.PortalCaster.ShoreSite;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Unpaid cells are a set. Choose a reachable face, or a dry view of one, after each receipt. */
final class CarriedFrame {
    record Goal(BlockPos target, BlockPos stand) {}
    record Access(Set<BlockPos> keep, Set<BlockPos> missing, int cost) {}
    private final Set<Goal> missed = new HashSet<>();
    private Goal goal;
    private int since;
    private int payments;

    void clear() {
        missed.clear();
        goal = null;
        payments = -1;
    }

    /** Compare lifts on either flank. A natural ledge or an old guide is usable
     * only while present. Leave the central approach to the field open. */
    static Access access(ShoreSite site, CellProbe probe, Set<BlockPos> paid, boolean converted) {
        BlockPos left = site.a0().up(3), right = site.a3().up(3);
        boolean lintel = !paid.contains(site.a1().up(3)) && !paid.contains(site.a2().up(3));
        boolean corner = lintel && !probe.isSolid(left) && !probe.isSolid(right);
        boolean raise = corner || !paid.contains(site.a0().up(2)) || !paid.contains(site.a3().up(2));
        Set<BlockPos> keep = new HashSet<>(), missing = new HashSet<>();
        if (corner) {
            for (var p : List.of(left, right)) if (open(probe, p)) missing.add(p);
            if (missing.isEmpty()) return null;
        } else if (lintel) {
            for (var p : List.of(left, right)) if (probe.isSolid(p)) keep.add(p);
        }
        if (!raise) return new Access(keep, missing, 0);
        List<BlockPos> bases = new ArrayList<>();
        for (var side : converted ? List.of(site.shore(), site.inward()) : List.of(site.shore())) {
            for (var base : List.of(site.a0(), site.a1(), site.a3())) {
                for (int d = 1; d <= 2; d++) {
                    var p = base.offset(side, d);
                    if (probe.isSolid(p) || probe.isSolid(p.down()) && open(probe, p)) bases.add(p);
                }
            }
        }
        int best = Integer.MAX_VALUE;
        List<BlockPos> bestLift = List.of();
        double distance = Double.POSITIVE_INFINITY;
        for (var step : bases) {
            for (var base : bases) {
                if (!open(probe, step.up()) || !open(probe, step.up(2))) continue;
                if (corner && (base.getManhattanDistance(step) != 1
                        || !probe.isSolid(base.up()) && !open(probe, base.up())
                        || !open(probe, step.up(3)) || !open(probe, base.up(2)) || !open(probe, base.up(3)))) continue;
                if (!corner && !step.equals(base)) continue;
                var lift = corner ? List.of(step, base, base.up()) : List.of(step);
                int price = 0;
                for (var p : lift) if (!probe.isSolid(p)) price++;
                // Keep one coherent lift. Billing the cheapest alternative but
                // offering every tied placement could strand a half-built pair.
                double travel = step.getSquaredDistance(site.a2().offset(site.shore(), 2));
                if (price < best || price == best && travel < distance) {
                    bestLift = lift;
                    distance = travel;
                    best = price;
                }
            }
        }
        if (bestLift.isEmpty()) return null;
        if (corner && missing.size() > 1) {
            BlockPos top = bestLift.getLast();
            missing.remove(top.getSquaredDistance(left) <= top.getSquaredDistance(right) ? right : left);
        }
        for (var p : bestLift) {
            if (probe.isSolid(p)) keep.add(p);
            else missing.add(p);
        }
        return new Access(keep, missing, best + (corner ? 1 : 0));
    }

    static Access access(PortalWorksite work, CellProbe probe, Set<BlockPos> paid) {
        for (var p : work.site().allFrameCells()) if (!paid.contains(p) && probe.isStillLava(p)) return null;
        var lift = access(work.site(), probe, paid, work.dockOverride() != null);
        if (lift == null || work.fill().isEmpty()) return lift;
        var missing = new HashSet<>(lift.missing());
        int cost = lift.cost();
        for (var p : work.fill()) {
            if (probe.isSolid(p)) continue;
            if (!open(probe, p) || !probe.unknown(p) && !probe.isSolid(p.down())) return null;
            if (missing.add(p)) cost++;
        }
        return new Access(lift.keep(), missing, cost);
    }

    /** Remaining stock, never a debit for a placement request. -1 means no supported lift. */
    static int remaining(PortalWorksite work, CellProbe probe, Set<BlockPos> paid) {
        var access = access(work, probe, paid);
        return access == null ? -1 : access.cost();
    }

    private static boolean open(CellProbe probe, BlockPos p) {
        return probe.isPassableAir(p) || probe.unknown(p);
    }

    boolean changed(int count) {
        if (count == payments) return false;
        clear();
        payments = count;
        return true;
    }

    Goal choose(CellProbe probe, ShoreSite site, Set<BlockPos> paid, Access access, BlockPos feet,
                Box body, Vec3d eye, Vec3d look, int tick, Function<BlockPos, Vec3d> liveHit) {
        var targets = new ArrayList<>(site.allFrameCells());
        targets.removeAll(paid);
        targets.addAll(access.missing());
        targets.removeIf(p -> !open(probe, p) || p.getY() <= site.a0().getY()
            && !probe.isSolid(p.down()) && !probe.unknown(p.down()));
        if (goal != null) {
            if (!targets.contains(goal.target())) goal = null;
            else if (tick - since > 80) {
                missed.add(goal);
                goal = null;
            } else if (!body.intersects(new Box(goal.target())) && liveHit.apply(goal.target()) != null) {
                return goal;
            } else if (!feet.equals(goal.stand())) return goal;
            else {
                missed.add(goal);
                goal = null;
            }
        }
        since = tick;
        double best = Double.POSITIVE_INFINITY;
        for (var p : targets) {
            if (body.intersects(new Box(p)) || missed.contains(new Goal(p, feet))) continue;
            var hit = liveHit.apply(p);
            if (hit == null) continue;
            double score = cost(site, p, eye, look, hit);
            if (score < best) {
                best = score;
                goal = new Goal(p, feet);
            }
        }
        if (goal != null) return goal;
        for (var entry : PortalWorksite.walks(probe, feet, 6).entrySet()) {
            var stand = entry.getKey();
            if (stand.equals(feet)) continue;
            Vec3d from = Vec3d.ofBottomCenter(stand).add(0, 1.27, 0);
            for (var p : targets) {
                if (p.equals(stand) || p.equals(stand.up()) || missed.contains(new Goal(p, stand))) continue;
                var hit = face(probe, from, p);
                if (hit == null) continue;
                double score = entry.getValue().distance() * 2 + cost(site, p, from, look, hit);
                if (score < best) {
                    best = score;
                    goal = new Goal(p, stand);
                }
            }
        }
        return goal;
    }

    /** A raised lip can hide the ignition face from the original return point. */
    static BlockPos ignition(PortalWorksite work, CellProbe probe, BlockPos feet) {
        return ignition(work, probe, feet, null);
    }

    static BlockPos ignition(PortalWorksite work, CellProbe probe, BlockPos feet, BlockPos approach) {
        var site = work.site();
        // A jump can put the feet over open air. Rebuilding the walk map
        // from that cell would redirect a working route to its origin.
        if (approach != null) return approach;
        for (var stand : PortalWorksite.walks(probe, feet, 10).keySet()) {
            int height = stand.getY() - site.a2().getY();
            if (height < 0 || height > 1 || site.isFrameOrInterior(stand)) continue;
            var floor = stand.down(height);
            if (floor.getManhattanDistance(site.a2()) != 1 && floor.getManhattanDistance(site.a1()) != 1) continue;
            var eye = Vec3d.ofBottomCenter(stand).add(0, 1.27, 0);
            if (face(probe, eye, site.a2()) != null || face(probe, eye, site.a1()) != null) return stand;
        }
        // From above the guide the lane floor can be visible even when
        // the eye ray to the ignition face is not. Find its approach with
        // the normal route planner, then require a live face for the click.
        if (work.method() == PortalWorksite.Method.SHORE || work.dockOverride() != null) {
            var inner = new ShoreWaterfall(site).channel();
            if (probe.isSolid(inner.down()) && probe.isWalkableSpace(inner)
                    && probe.isWalkableSpace(inner.up())) return inner;
        }
        return work.dock();
    }

    private static double cost(ShoreSite site, BlockPos target, Vec3d eye, Vec3d look, Vec3d hit) {
        var delta = hit.subtract(eye);
        return (site.isFrameOrInterior(target) ? 0 : 6) + delta.length() - 3 * look.dotProduct(delta.normalize());
    }

    /** Estimate a clickable face from a future crouch. Only Motor's live ray can issue the placement. */
    static Vec3d face(CellProbe probe, Vec3d eye, BlockPos target) {
        for (Direction side : Direction.values()) {
            if (!probe.isSolid(target.offset(side))) continue;
            Vec3d normal = Vec3d.of(side.getVector());
            Vec3d point = Vec3d.ofCenter(target).add(normal.multiply(.5));
            if (eye.squaredDistanceTo(point) > Motor.REACH_SQ || eye.subtract(point).dotProduct(normal) >= 0) continue;
            boolean clear = true;
            for (int n = 1; n < 16; n++) {
                if (probe.isSolid(BlockPos.ofFloored(eye.lerp(point, n / 16.0)))) { clear = false; break; }
            }
            if (clear) return point;
        }
        return null;
    }
}
