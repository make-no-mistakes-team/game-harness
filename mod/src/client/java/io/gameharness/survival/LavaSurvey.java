package io.gameharness.survival;

import io.gameharness.survival.LavaSearch.Candidate;
import io.gameharness.survival.LavaSearch.Lead;
import io.gameharness.survival.LavaSearch.Opportunity;
import io.gameharness.survival.LavaSearch.Sound;
import io.gameharness.survival.LavaSearch.Trial;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.BlockView;

/** Compare one untried view per independent lead. The same offers drive
 *  local selection and the brief. Nothing here records hypothesized cells. */
final class LavaSurvey {
    private final Perception sight;
    private final BlockPos feet;
    private final boolean underground;
    private final List<Trial> history;
    private final Set<BlockPos> walked;
    private Candidate best;
    private Map<BlockPos, PortalWorksite.Walk> walks;
    private List<Map.Entry<BlockPos, PortalWorksite.Walk>> launches;
    private int options;
    private Opportunity unavailable;

    LavaSurvey(Perception sight, BlockPos feet, boolean underground, List<Trial> history, Set<BlockPos> walked) {
        this.sight = sight;
        this.feet = feet;
        this.underground = underground;
        this.history = history;
        this.walked = walked;
    }

    Candidate best() { return best; }

    Pathfinder.Plan witnessedWalk() {
        if (best == null || walks == null || !walks.containsKey(best.lead().stand())) return null;
        return PortalWorksite.path(walks, best.lead().stand());
    }

    // Price bank access with the same observed dry steps the caster can use.
    // Avoid even a one-block shortcut through the edge of a known spill.
    private PortalWorksite.Walk walk(BlockPos stand) {
        if (walks == null) {
            var edge = new HashSet<BlockPos>();
            for (var lava : sight.observedLava()) {
                if (lava.getSquaredDistance(feet) > 26 * 26) continue;
                for (var side : Direction.Type.HORIZONTAL) edge.add(lava.offset(side));
            }
            walks = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, 24, edge);
        }
        return walks.get(stand);
    }

    Opportunity choose(Sound heard, int tick) {
        for (var cells : clusters(sight, sight.observedLava(), feet, 32, false)) bank(cells);
        var samples = LavaListening.samples(sight, feet, tick, heard);
        for (var sample : samples) listen(sample, samples);
        return best == null ? unavailable : best.describe(options - 1);
    }

    private void offer(Candidate candidate) {
        options++;
        if (best == null || candidate.score() < best.score()) best = candidate;
    }

    private void unavailable(String method, String reason, int tried, int sources) {
        if (unavailable == null || sources > unavailable.sources()
                || sources == unavailable.sources() && tried > unavailable.tried())
            unavailable = new Opportunity(null, method, reason, false, 0, tried, sources, 0);
    }

    static boolean source(Perception sight, BlockPos pos) {
        var state = sight.getObserved(pos);
        return state != null && state.getFluidState().isIn(FluidTags.LAVA) && state.getFluidState().isStill();
    }

    static boolean tread(Perception sight, BlockPos pos) {
        return sight.isSolidGeometry(pos.getX(), pos.getY() - 1, pos.getZ())
            && sight.isDryPassable(pos.getX(), pos.getY(), pos.getZ())
            && sight.isDryPassable(pos.getX(), pos.getY() + 1, pos.getZ());
    }

    static int bestClusterSize(Perception sight, BlockPos feet, int radius) {
        int most = 0;
        for (var cells : clusters(sight, sight.observedLava(), feet, radius, true)) most = Math.max(most, cells.size());
        return most;
    }

    // Travel memory only. Do not copy distant samples back to the local supply index.
    static List<BlockPos> returnBank(Perception sight, Set<BlockPos> history, BlockPos feet) {
        if (history.size() < 4) return null;
        List<BlockPos> best = null;
        double score = Double.POSITIVE_INFINITY;
        for (var group : clusters(sight, history, feet, -1, true)) {
            if (group.size() < 4 || !unresolved(sight, group, group.size())) continue;
            group.sort(java.util.Comparator.comparingDouble(feet::getSquaredDistance));
            double distance = Math.sqrt(feet.getSquaredDistance(group.getFirst()));
            if (distance <= 32 && group.stream().anyMatch(p -> sight.observedLava().contains(p)
                    && p.getSquaredDistance(feet) <= 32 * 32)) continue;
            double cost = distance / Math.min(10, group.size());
            if (cost >= score) continue;
            var tried = trials(sight.lavaTrials(), group, group.size());
            if (!tried.isEmpty()) {
                // A trip needs a different dry view. Test it from the previous
                // approach, without budgeting a blind tunnel from far away.
                var prior = new LavaSurvey(sight, tried.getLast().from(), false, tried, Set.of());
                prior.bank(group);
                if (prior.best() == null) continue;
            }
            best = group;
            score = cost;
        }
        return best;
    }

    // Don't add up separate shelves or let a waterfall connecting two levels
    // count as one supply. A disconnected source can still serve a dry mold.
    private static List<List<BlockPos>> clusters(Perception sight, Set<BlockPos> samples,
                                                  BlockPos feet, int radius, boolean stillOnly) {
        var remaining = new HashSet<BlockPos>();
        for (var pos : samples) {
            if (radius >= 0 && pos.getSquaredDistance(feet) > radius * radius) continue;
            var state = sight.getObserved(pos);
            if (state != null && state.getFluidState().isIn(FluidTags.LAVA)
                    && (!stillOnly || state.getFluidState().isStill())) remaining.add(pos);
        }
        var groups = new ArrayList<List<BlockPos>>();
        for (var first : samples) {
            if (!remaining.remove(first)) continue;
            boolean still = source(sight, first);
            var cells = new ArrayList<BlockPos>();
            groups.add(cells);
            cells.add(first);
            for (int i = 0; i < cells.size(); i++) {
                for (var side : Direction.values()) {
                    if (still && side.getOffsetY() != 0) continue;
                    var neighbor = cells.get(i).offset(side);
                    if (remaining.contains(neighbor) && source(sight, neighbor) == still) {
                        cells.add(neighbor);
                        remaining.remove(neighbor);
                    }
                }
            }
        }
        return groups;
    }

    private static boolean unresolved(Perception sight, List<BlockPos> cells, int sources) {
        if (sources == 0 || sources >= 10) return true;
        for (var edge : cells) for (var side : Direction.Type.HORIZONTAL)
            if (sight.getObserved(edge.offset(side)) == null) return true;
        return false;
    }

    private static List<Trial> trials(List<Trial> history, List<BlockPos> cells, int sources) {
        var tried = new ArrayList<Trial>();
        for (var trial : history) {
            var view = trial.view();
            // After a substantial patch is known, another cell in that same
            // patch is not a reason to repeat an identical camera position.
            if (view.sound() == null && view.sources() >= Math.min(10, sources)
                    && cells.contains(view.lead().focus())) tried.add(trial);
        }
        return tried;
    }

    private void bank(List<BlockPos> cells) {
        boolean flow = !source(sight, cells.getFirst());
        int sources = flow ? 0 : cells.size();
        var attempts = trials(history, cells, sources);
        var tried = attempts.stream().filter(t -> !t.view().lead().approach()).toList();
        int height = cells.getFirst().getY();
        if (flow) for (var cell : cells) height = Math.max(height, cell.getY());
        if (flow && coveredFlow(cells, height)) {
            unavailable("flow", "checked the upper flow, no additional source seen", 1, 0);
            return;
        }
        int inspected = (int) tried.stream().filter(Trial::inspected).count();
        if (inspected >= (sources < 4 ? 2 : 4)) {
            unavailable("bank", "checked " + inspected + " views of " + sources
                + " adjoining sources, no confirmed site", tried.size(), sources);
            return;
        }
        Candidate choice = null;
        boolean unresolved = unresolved(sight, cells, sources);
        if (unresolved) for (var edge : cells) {
            if (edge.getY() != height) continue;
            for (var side : Direction.Type.HORIZONTAL) {
                var outside = edge.offset(side);
                if (sight.observedLava().contains(outside) || source(sight, outside)) continue;
                boolean unknown = sight.getObserved(outside) == null;
                for (int distance = 2; distance <= 5; distance++) {
                    var flank = edge.offset(side, distance);
                    for (int across = -1; across <= 1; across++) {
                        var base = flank.offset(side.rotateYClockwise(), across);
                        choice = lookout(choice, base, edge, tried, unknown, sources, across);
                    }
                }
            }
        }
        // A glimpse of the far bank can make a disconnected stand look
        // cheap. Get closer on witnessed ground before pricing a blind cut.
        if (unresolved && sources >= 4 && (choice == null || walk(choice.lead().stand()) == null)) {
            Candidate closer = approach(cells, attempts);
            if (closer != null) choice = closer;
        }
        if (unresolved && choice != null) offer(choice);
        else if (sources >= 4 && feet.getY() - height > 3 && tried.isEmpty())
            unavailable("bank", "no witnessed dry steps down to the bank", 0, sources);
        else unavailable(flow ? "flow" : "bank", !unresolved ? "small patch with no unseen edge"
            : inspected > 0 ? "rim checked, no further safe angle or new source seen"
            : "no untried safe rim view", tried.size(), sources);
    }

    /** A short move can expose a return route below a ledge. Never
     * pay for the same view twice or count it as a visit to the rim. */
    private Candidate approach(List<BlockPos> cells, List<Trial> attempts) {
        var edge = cells.stream().min(java.util.Comparator.comparingDouble(feet::getSquaredDistance)).orElseThrow();
        double before = Math.sqrt(feet.getSquaredDistance(edge));
        if (before < 8 || attempts.stream().filter(t -> t.view().lead().approach()).count() >= 4) return null;
        walk(feet);
        BlockPos bestStand = null;
        double bestCost = Double.POSITIVE_INFINITY;
        int ticks = 0;
        for (var entry : walks.entrySet()) {
            int steps = entry.getValue().distance();
            if (steps < 2 || steps > 16) continue;
            var p = entry.getKey();
            int rise = p.getY() - edge.getY();
            if (rise < 1 || rise > 9) continue;
            double left = Math.sqrt(p.getSquaredDistance(edge));
            double cost = left + .2 * steps + .6 * rise;
            if (cost >= bestCost || left + 3 > before || left < 3 || left > 27) continue;
            boolean repeated = false;
            for (var attempt : attempts) {
                if (sameView(attempt.view().lead().stand(), p)
                        && (attempt.inspected() || attempt.view().lead().approach())) {
                    repeated = true;
                    break;
                }
            }
            if (repeated || !canInspect(sight, p, edge) || !LavaSearch.safeColumn(sight, p)) continue;
            var plan = PortalWorksite.path(walks, p);
            if (!LavaSearch.safeRoute(sight, plan)) continue;
            bestCost = cost;
            bestStand = p;
            ticks = LavaSearch.LOOK_TICKS + 15 * steps;
        }
        if (bestStand == null) return null;
        return new Candidate(new Lead(bestStand, edge, false, true), null, cells.size(), true,
            ticks, attempts.size(), ticks - 40 * Math.min(cells.size(), 10) - 70,
            "check the route to " + cells.size() + " adjoining sources from nearer dry ground");
    }

    // Sparse rays can split one waterfall into many disconnected fragments.
    // Lower fragments alone do not buy a second descent. A higher lip or an
    // actual still patch is a separate question, even right beside the fall.
    private boolean coveredFlow(List<BlockPos> cells, int height) {
        for (var trial : history) {
            if (!trial.inspected() || trial.view().sound() != null) continue;
            var top = trial.view().lead().focus();
            if (top.getY() < height || top.getY() - height > 12) continue;
            for (var cell : cells) {
                if (cell.getY() == height && top.getSquaredDistance(cell) <= (top.getY() == height ? 16 : 144)) return true;
            }
        }
        return false;
    }

    private Candidate lookout(Candidate choice, BlockPos base, BlockPos edge, List<Trial> tried,
                              boolean unknown, int sources, int across) {
        for (int rise = 1; rise <= 3; rise++) {
            var stand = base.up(rise);
            boolean dry = tread(sight, stand);
            if (!dry && (!underground || rise != 1 || across != 0 || stand.getSquaredDistance(feet) > 100)) continue;
            if (!fresh(stand, dry, tried, sources >= 4 ? 4 : 2) || !LavaSearch.safeColumn(sight, stand)) continue;
            var route = dry && sources >= 4 ? walk(stand) : null;
            // Do not authorize a blind staircase down over a pool. An elevated
            // observation is still useful if the lower ledge isn't reachable.
            if (sources >= 4 && feet.getY() - stand.getY() > 1 && route == null) continue;
            int ticks = route == null ? estimate(stand, dry) : LavaSearch.LOOK_TICKS + 15 * route.distance();
            if (ticks > LavaSearch.BUDGET) continue;
            // Spend more travel on a substantial patch. Failed angles make
            // another local lead more attractive without writing off a whole area.
            double cost = ticks - 40 * Math.min(sources, 10) + 60 * tried.size()
                + (unknown ? 0 : 20) + (rise - 1) * 8 + Math.abs(across) * 24;
            if (route != null) {
                // Prefer a lower bank within the supply planner's horizontal
                // reach. Only live use can confirm a scoop.
                cost -= rise == 1 ? 220 : rise == 2 ? 110 : 30;
                double horizontal = stand.getSquaredDistance(edge) - rise * rise;
                if (horizontal <= (rise == 1 ? 10 : rise == 2 ? 5 : 4)) cost -= 45;
            }
            if (choice != null && cost >= choice.score()) continue;
            if (!canInspect(sight, stand, edge)) continue;
            String reason = sources == 0 ? "check the top of a lava flow" : sources < 10
                ? "inspect an incomplete bank (" + sources + " still)"
                : "check dry access to " + sources + " adjoining sources";
            choice = new Candidate(new Lead(stand, edge, false), null, sources, dry, ticks, tried.size(),
                cost, reason + (route != null && rise == 1 ? " via witnessed steps to the lip"
                    : dry ? " from a dry tread" : " via a short probe"));
        }
        return choice;
    }

    // Check the lip from the proposed eye level. Unknown space is worth a look,
    // a witnessed wall across the approach is a reason to try another side.
    static boolean canInspect(Perception sight, BlockPos stand, BlockPos edge) {
        Vec3d eye = Vec3d.ofBottomCenter(stand).add(0, 1.62, 0);
        return BlockView.raycast(eye, Vec3d.ofCenter(edge.up()), sight, (view, cell) -> {
            if (cell.equals(stand) || cell.equals(stand.up())) return null;
            var state = view.getObserved(cell);
            return state != null && state.blocksMovement() ? Boolean.FALSE : null;
        }, view -> Boolean.TRUE);
    }

    private static boolean fresh(BlockPos stand, boolean dry, List<Trial> tried, int limit) {
        int attempts = 0;
        for (var trial : tried) {
            var view = trial.view();
            // The identical approach is different if its missing tread is now witnessed.
            if (dry && !view.bank() && !trial.inspected()) continue;
            var old = view.lead().stand();
            boolean sameHeight = Math.abs(old.getY() - stand.getY()) < 2;
            if (sameView(old, stand)) return false;
            if (sameHeight && view.sound() != null) {
                // Shortening the same blind tunnel is not a new angle on the sound.
                var listener = view.sound().heardAt();
                double prior = Math.atan2(old.getZ() - listener.getZ(), old.getX() - listener.getX());
                double next = Math.atan2(stand.getZ() - listener.getZ(), stand.getX() - listener.getX());
                if (Math.cos(next - prior) > .95) return false;
            }
            if (!dry || sameHeight) attempts++;
        }
        return attempts < limit;
    }

    private boolean retracesProbe(BlockPos stand) {
        if (walked.contains(stand)) return true;
        for (var trial : history) {
            if (trial.view().sound() == null) continue;
            if (sameView(stand, trial.from())
                    || trial.inspected() && sameView(stand, trial.view().lead().stand())) return true;
        }
        return false;
    }

    private static boolean sameView(BlockPos a, BlockPos b) {
        return Math.abs(a.getY() - b.getY()) < 2 && a.getSquaredDistance(b) < 9;
    }

    private void listen(Sound sound, List<Sound> samples) {
        int attempts = 0;
        for (var trial : history) {
            var prior = trial.view().sound();
            if (prior != null && prior.heardAt().getSquaredDistance(sound.heardAt()) <= 16 * 16) attempts++;
        }
        if (LavaListening.spent(sound, history)) {
            unavailable("sound", "local listening approaches already tested", attempts, 0);
            return;
        }
        var tried = new ArrayList<Trial>();
        for (var trial : history)
            if (trial.view().sound() != null && trial.view().sound().sameSector(sound)) tried.add(trial);
        double bearing = sound.cue().bearingRad();
        int reach = sound.reach();
        // A delayed order might arrive after the player has already passed
        // the listening point's whole probe. Keep the original anchor.
        double covered = sound.alongBearing(feet);
        if (covered >= reach) {
            unavailable("sound", "already passed the listening approach", tried.size(), 0);
            return;
        }
        Candidate choice = null;
        for (int offset : new int[]{0, 1, -1, 2, -2}) {
            double angle = bearing + offset * Math.PI / 8;
            for (int distance = reach; distance >= 3; distance--) {
                int dx = (int) Math.round(distance * Math.cos(angle));
                int dz = (int) Math.round(distance * Math.sin(angle));
                if (dx * Math.cos(bearing) + dz * Math.sin(bearing) <= covered) continue;
                for (int rise : new int[]{0, 2, -2, 1, -1, 3, -3}) {
                    var stand = sound.heardAt().add(dx, rise, dz);
                    boolean dry = tread(sight, stand);
                    if (!dry && (!underground || distance < reach - 3 || Math.abs(rise) > 2
                            || stand.getSquaredDistance(feet) > 12 * 12)) continue;
                    if (stand.getSquaredDistance(feet) < 4 || retracesProbe(stand) || !fresh(stand, dry, tried, 3)
                            || !LavaSearch.safeColumn(sight, stand)) continue;
                    int ticks = probeCost(stand, dry);
                    if (ticks > LavaSearch.BUDGET) continue;
                    var gaze = stand.add((int) Math.round(3 * Math.cos(bearing)), 1, (int) Math.round(3 * Math.sin(bearing)));
                    int votes = LavaListening.overlap(sound, gaze, samples);
                    double cost = ticks + Math.abs(offset) * (dry ? 18 : 70) + (reach - distance) * (dry ? 16 : 64)
                        + 50 * tried.size() - votes * 90;
                    if (choice != null && cost >= choice.score()) continue;
                    choice = new Candidate(new Lead(stand, gaze, true), sound, 0, dry, ticks, attempts, cost,
                        "check " + sound.cue().direction() + (votes > 0 ? " overlapping lava bearings " : " lava sound ")
                            + (dry ? "from a dry tread" : "via a short probe"));
                }
            }
        }
        if (choice != null) offer(choice);
        else unavailable("sound", "no safe listening approach", tried.size(), 0);
    }

    // Price known walks by the actual steps. Dry endpoints across a wall
    // still require an approach. Digging advances one cardinal column at a
    // time and a stair needs extra headroom, regardless of straight-line range.
    private int probeCost(BlockPos stand, boolean dry) {
        var walk = walk(stand);
        if (walk != null) return LavaSearch.LOOK_TICKS + 15 * walk.distance();
        if (dry && !tread(sight, feet)) return estimate(stand, true);
        int height = Math.abs(stand.getY() - feet.getY());
        if (!dry && (stand.getManhattanDistance(feet) - height < 3 || height > 2
                || protectedCut(stand) || protectedCut(stand.up()))) return Integer.MAX_VALUE;

        // A short existing gallery can make a new side cut much cheaper than
        // digging all the way from here. Bound this shortlist; admission still
        // checks the complete route and the return over each new tread.
        if (launches == null) launches = walks.entrySet().stream()
            .filter(e -> e.getValue().distance() <= 6).limit(24).toList();
        int best = excavation(feet, stand, 0);
        for (var launch : launches)
            best = Math.min(best, excavation(launch.getKey(), stand, launch.getValue().distance()));
        return best;
    }

    private boolean protectedCut(BlockPos cell) {
        var state = sight.getObserved(cell);
        return walked.contains(cell.up()) || state != null && (HeldMining.needsHarvest(state)
            || Pathfinder.protectedBlock(state) || Perception.isUnbreakable(state));
    }

    private static int excavation(BlockPos launch, BlockPos stand, int walked) {
        int height = Math.abs(stand.getY() - launch.getY());
        int columns = launch.getManhattanDistance(stand) - height;
        if (columns == 0 || height > columns || columns * 2 + height > LavaApproach.MAX_CUTS)
            return Integer.MAX_VALUE;
        return LavaSearch.LOOK_TICKS + 15 * walked + 60 * columns + 24 * height;
    }

    // Rank before paying for A*. Roughly one walk out and back, plus two
    // assumed cuts per step for a blind approach. Admission charges the actual plan.
    private int estimate(BlockPos stand, boolean dry) {
        double distance = Math.sqrt(feet.getSquaredDistance(stand));
        return LavaSearch.LOOK_TICKS + (int) Math.ceil(distance * (dry ? 14 : 49))
            + Math.abs(stand.getY() - feet.getY()) * 4;
    }
}
