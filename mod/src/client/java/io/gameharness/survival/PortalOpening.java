package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.CellProbe;
import io.gameharness.survival.PortalCaster.Quote;
import io.gameharness.survival.PortalCaster.ScanReport;
import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalWorksite.Walk;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Investigate a dry recess from a connected tread. An unanswered question
 * about a covered floor is never a placement, supply or walking permission. */
final class PortalOpening {
    record Step(BlockPos stand, BlockPos target, boolean cut) {}
    private record Option(PortalWorksite work, List<BlockPos> inspect, int score) {}

    private final Set<Step> retired = new HashSet<>();
    private ShoreSite preferred;
    private BlockPos anchor;
    private Step active;
    private int since;
    private int completed;

    Step active() { return active; }

    /** Preview another bank without retiring an active inspection here. */
    PortalOpening near(BlockPos feet) {
        return anchor == null || feet.getSquaredDistance(anchor) <= 16 * 16 ? this : new PortalOpening();
    }
    boolean expired(int tick) { return tick - since > (active.cut() ? 140 : 90); }
    void begin(PortalSurvey survey, int tick) {
        preferred = survey.work() == null ? null : survey.work().site();
        begin(survey.opening(), tick);
    }

    void begin(Step step, int tick) {
        anchor = step.stand();
        active = step;
        since = tick;
    }

    void finish(boolean changed) {
        if (changed) completed++;
        else retired.add(active);
        active = null;
    }

    void reset() {
        retired.clear();
        preferred = null;
        anchor = null;
        active = null;
        completed = 0;
    }

    PortalSurvey find(CellProbe probe, Collection<BlockPos> lava, Map<BlockPos, Walk> reachable,
                      PortalSurvey.Stock stock, ScanReport report, Set<ShoreSite> rejected,
                      Set<BlockPos> blocked, Set<BlockPos> spent, Set<PortalSupply.Approach> failed,
                      Predicate<PortalWorksite> separate) {
        if (reachable.isEmpty()) return null;
        BlockPos origin = reachable.keySet().iterator().next();
        if (completed >= 40 || retired.size() >= 6) return null;
        var local = lava.stream().filter(p -> !spent.contains(p) && probe.isStillLava(p))
            .sorted(Comparator.comparingDouble(p -> p.getSquaredDistance(origin)))
            .limit(96).toList();
        if (local.size() + stock.lava() < 10) return null;
        // Anchor at a witnessed dock, not at a guessed walk beyond a solid wall.
        // Narrow galleries and stairs need no fan of already open neighbors.
        var candidates = new ArrayList<Option>();
        int checked = 0;
        for (var entry : reachable.entrySet()) {
            var dock = entry.getKey();
            if (++checked > 64) break;
            for (var inward : Direction.Type.HORIZONTAL) {
                Direction along = inward.rotateYClockwise();
                var site = new ShoreSite(dock.down().offset(inward, -1).offset(along, -2), along, inward);
                if (rejected.contains(site)) continue;
                var inspect = new ArrayList<BlockPos>();
                var work = PortalWorksite.basin(probe, site, inspect);
                if (work == null || !work.canPrepare(probe, blocked) || !separate.test(work)) continue;
                int score = 2 * entry.getValue().distance() + work.clear().size() + 3 * inspect.size() + work.fill().size();
                candidates.add(new Option(work, inspect, site.equals(preferred) ? -1 : score));
            }
        }
        candidates.sort(Comparator.comparingInt(Option::score));
        PortalSurvey opening = null;
        int tried = 0;
        for (var option : candidates) {
            if (++tried > 8) break;
            var work = option.work();
            var supply = PortalSupply.from(work, probe, local, spent, failed);
            if (supply.missing(10 - stock.lava(), false) != 0) continue;
            var quote = PortalSurvey.price(work, stock, supply, report, PortalSurvey.Progress.NEW, null,
                reachable.get(work.dock()).distance());
            if (option.inspect().isEmpty()) return quote;
            if (opening != null || !quote.quote().ready() || stock.pickUses() < work.clear().size() + 4) continue;
            var step = next(probe, reachable, work.clear(), true);
            if (step == null) step = next(probe, reachable, option.inspect(), false);
            if (step != null) opening = offer(work, step, report, work.supports(), supply.total(), 0, origin,
                "inspect the covered floor of a possible dry mold");
        }
        if (opening != null || stock.pickUses() < 5 || stock.water() == 0 || !stock.igniter() || stock.supports() < 7)
            return opening;
        return rim(probe, reachable, local, report, failed, 10 - stock.lava());
    }

    private PortalSurvey offer(PortalWorksite work, Step step, ScanReport report, int supports,
                               int sources, int missing, BlockPos origin, String reason) {
        return new PortalSurvey(work, new Quote(false, false, false, "mold", reason, supports, 0,
            sources, missing, 0, false, false, false, step.stand(), !step.stand().equals(origin), true), report, 0, step);
    }

    /** If the supply itself is inaccessible, try an adjoining witnessed
     * obstruction only where the new view could serve a different source. */
    private PortalSurvey rim(CellProbe probe, Map<BlockPos, Walk> walks, List<BlockPos> lava,
                             ScanReport report, Set<PortalSupply.Approach> failed, int needed) {
        var served = new HashSet<BlockPos>();
        for (var p : lava) {
            for (var rim : walks.keySet()) {
                if (!angle(p, rim)) continue;
                var angle = new PortalSupply.Approach(p, rim);
                if (!failed.contains(angle) && PortalSupply.possibleRay(probe, Set.of(), angle)) {
                    served.add(p);
                    break;
                }
            }
        }
        if (served.size() >= needed) return null;
        Step best = null;
        int value = 0;
        for (var entry : walks.entrySet()) {
            var stand = entry.getKey();
            for (Direction side : Direction.Type.HORIZONTAL) {
                var rim = stand.offset(side);
                if (walks.containsKey(rim)) {
                    // A shelf one block above the pool can screen its back row.
                    // Never lower the current tread or the way we came in.
                    var lower = rim.down();
                    var step = new Step(stand, lower, true);
                    if (rim.equals(entry.getValue().from()) || retired.contains(step)
                            || !probe.isClearableDryBlock(lower)
                            || !probe.isSolid(lower.down()) && !probe.unknown(lower.down())) continue;
                    int score = -entry.getValue().distance();
                    for (var p : lava) if (!served.contains(p) && angle(p, lower)) score += 12;
                    if (score > value) {
                        best = step;
                        value = score;
                    }
                    continue;
                }
                if (!probe.isSolid(rim.down()) && !probe.unknown(rim.down())) continue;
                if (!(probe.isPassableAir(rim) || probe.isClearableDryBlock(rim))
                    || !(probe.isPassableAir(rim.up()) || probe.isClearableDryBlock(rim.up()))) continue;
                int score = -entry.getValue().distance();
                for (var p : lava) if (!served.contains(p) && angle(p, rim)) score += 12;
                if (score <= value) continue;
                for (var p : List.of(rim.up(), rim)) {
                    var step = new Step(stand, p, true);
                    if (!probe.isPassableAir(p) && probe.isClearableDryBlock(p)
                            && !walks.containsKey(p.up()) && !retired.contains(step)) {
                        value = score;
                        best = step;
                        break;
                    }
                }
            }
        }
        return best == null ? null : offer(null, best, report, 7, served.size(), needed - served.size(), walks.keySet().iterator().next(),
            "open a second dry angle on the observed lava before pricing a mold");
    }

    private static boolean angle(BlockPos p, BlockPos rim) {
        int dy = rim.getY() - p.getY();
        int horizontal = (int) rim.getSquaredDistance(p) - dy * dy;
        return dy >= 1 && dy <= 3 && horizontal > 0 && horizontal <= (dy == 1 ? 10 : dy == 2 ? 5 : 4);
    }

    Step next(CellProbe probe, Map<BlockPos, Walk> walks, List<BlockPos> targets, boolean cut) {
        Step best = null;
        double lowest = Double.POSITIVE_INFINITY;
        for (var target : targets) {
            if (cut && (!probe.isClearableDryBlock(target) || walks.containsKey(target.up()))) continue;
            for (var entry : walks.entrySet()) {
                var stand = entry.getKey();
                if (cut && target.getY() < stand.getY() || stand.down().equals(target)) continue;
                Vec3d eye = Vec3d.ofBottomCenter(stand).add(0, 1.27, 0);
                Vec3d aim = cut ? Vec3d.ofCenter(target) : floorView(stand, target);
                double distance = eye.squaredDistanceTo(aim);
                double cost = distance + 3 * entry.getValue().distance();
                if (distance > 4 * 4 || cost >= lowest) continue;
                var step = new Step(stand, target, cut);
                if (retired.contains(step) || !line(probe, eye, aim, target)) continue;
                best = step;
                lowest = cost;
            }
        }
        return best;
    }

    /** Looking at the center of the buried cube can catch the player's
     * own supporting lip. Use the exposed far half of its upper face. */
    static Vec3d floorView(BlockPos stand, BlockPos floor) {
        Vec3d top = Vec3d.ofBottomCenter(floor.up()).add(0, -.02, 0);
        Vec3d across = top.subtract(Vec3d.ofBottomCenter(stand)).multiply(1, 0, 1).normalize();
        return top.add(across.multiply(.24));
    }

    private static boolean line(CellProbe probe, Vec3d eye, Vec3d aim, BlockPos target) {
        for (int n = 1; n < 16; n++) {
            BlockPos p = BlockPos.ofFloored(eye.lerp(aim, n / 16.0));
            if (p.equals(target)) break;
            if (probe.isSolid(p) || probe.isStillLava(p)) return false;
        }
        return true;
    }
}
