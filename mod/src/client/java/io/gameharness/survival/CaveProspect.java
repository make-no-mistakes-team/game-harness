package io.gameharness.survival;

import io.gameharness.survival.Perception.OreKind;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Search observed openings for a common ore. A landing is a place to
 * inspect the rock. It cannot prove a cave, an ore deposit or a pickup. */
final class CaveProspect {
    enum Action { LOOK, WALK, REPORT }

    record Lead(BlockPos face, BlockPos stand, boolean ore, boolean ravine) {}
    private record Checked(BlockPos face, BlockPos stand) {}
    private record OreSite(OreKind kind, BlockPos pos) {}

    private static final Pathfinder.Options WALK =
        new Pathfinder.Options(false, true, false, false, false, true, 2, 0);
    private static final int MAX_CUTS = 4;
    private final List<Checked> checked = new ArrayList<>();
    private final List<BlockPos> views = new ArrayList<>();
    private final List<OreSite> examinedOre = new ArrayList<>();
    private final Set<BlockPos> walked = new HashSet<>();
    private final Set<BlockPos> obstructed = new HashSet<>();
    private BlockPos lastFeet, lastOre;
    private boolean inside, passage;
    private int advances;
    private OreKind kind;
    private Lead lead;
    private Pathfinder.Plan plan;
    private Vec3d look, bearing;
    private float heading;
    private int spent, reserved, surveys, widens, failures, legs, attempts, aligned, turning, looks;
    private int epoch = -1;
    private double best;
    private boolean wet, flank, triedDrop, active;
    private boolean remoteOre, returned;

    static boolean common(OreKind kind) { return kind == OreKind.IRON || kind == OreKind.COAL; }

    static boolean ordinary(Task work, OreKind kind, boolean diagnostic) {
        if (diagnostic || !common(kind)) return false;
        if (work.kind() == TaskKind.EXPLORE_CAVE) return !branch(work);
        return work.pos() == null && (work.kind() == TaskKind.MINE_ORE || work.kind() == TaskKind.GATHER_BLOCK);
    }

    static boolean branch(Task task) {
        return task.kind() == TaskKind.EXPLORE_CAVE && task.pos() == null && "model".equals(task.source())
            && ("branch:iron".equals(task.target()) || "branch:coal".equals(task.target()))
            && task.count() >= -64 && task.count() <= 320;
    }

    static boolean atLayer(Task task, BlockPos feet, int sky, boolean roof) {
        return branch(task) && Math.abs(task.count() - feet.getY()) <= 2 && sky <= 8 && roof;
    }

    static boolean entered(Perception sight, BlockPos feet, boolean settled, int sky, boolean roof) {
        if (!settled || !roof || sky > 8 || !tread(sight, feet)) return false;
        for (var side : Direction.Type.HORIZONTAL) {
            var adjacent = feet.offset(side);
            if (tread(sight, adjacent) || tread(sight, adjacent.down()) || tread(sight, adjacent.up())) return true;
        }
        return false;
    }

    private static boolean tread(Perception sight, BlockPos p) {
        return LavaSurvey.tread(sight, p) && LavaSearch.safeColumn(sight, p)
            && !Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ());
    }

    // A ray may hit a ceiling, a partly flooded wall or a ravine. Keep
    // the sighting separate from any known landing beside or below it.
    static BlockPos landing(Perception sight, BlockPos face, BlockPos feet, Predicate<BlockPos> avoid) {
        BlockPos best = null;
        double cost = Double.POSITIVE_INFINITY;
        boolean column = true;
        for (int h = 1; h >= -4; --h) {
            var at = face.up(h);
            if (h <= 0) {
                column &= Pathfinder.dry(sight.getObserved(at));
                if (column && tread(sight, at) && !avoid.test(at)) return at;
            }
            for (var side : Direction.Type.HORIZONTAL) {
                var p = at.offset(side);
                double score = Math.abs(h) + Math.sqrt(p.getSquaredDistance(feet)) * .2;
                if (score < cost && tread(sight, p) && !avoid.test(p)) {
                    best = p;
                    cost = score;
                }
            }
        }
        return best;
    }

    private boolean tried(BlockPos face, BlockPos stand) {
        for (var old : checked) {
            if (old.face().getSquaredDistance(face) > 9) continue;
            // A fresh view can establish a new bank beside a failed one.
            if (stand == null || old.stand() != null && stand.getSquaredDistance(old.stand()) <= 4) return true;
        }
        return false;
    }

    Lead opening(CaveExplorer caves, Perception sight, BlockPos feet, int hint, int tick, Predicate<BlockPos> avoid) {
        Lead choice = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (var s : sight.observedCaveSights()) {
            var p = s.pos();
            double distance = Math.sqrt(feet.getSquaredDistance(p));
            if (distance < 2 || distance > 64 || tick - s.tick() > 3600 || caves.isVisitedOrUnreachable(p)
                    || !Pathfinder.dry(sight.getObserved(p)) || avoid.test(p)) continue;
            // A nearby supported passage beats a remote deep shadow. An
            // indicated layer can break a tie, never exclude a higher shelf.
            double score = (10 - s.skyLight()) * .45 + (s.ravineLike() ? 2 : 0)
                + Math.max(0, 2 - .15 * Math.abs(p.getY() - hint)) - distance * .7;
            if (score + 16 <= bestScore) continue;
            var stand = landing(sight, p, feet, avoid);
            if (tried(p, stand) || stand != null && (obstructed.contains(stand) || covered(stand))) continue;
            if (stand != null) {
                score += 10;
                for (var side : Direction.Type.HORIZONTAL)
                    if (tread(sight, stand.offset(side))) score += 1.5;
            }
            if (score > bestScore) {
                choice = new Lead(p, stand, false, s.ravineLike());
                bestScore = score;
            }
        }
        return choice;
    }

    boolean followingPassage() { return passage; }

    Lead lead() { return lead; }
    Pathfinder.Plan plan() { return plan; }
    Vec3d look() { return look; }
    boolean owns(Pathfinder.Plan running) { return running != null && running == plan; }

    // The next depth or lava order has its own frontiers. Retain the
    // physical cost of the old search, never its active route or gaze.
    boolean leave() {
        if (!active) return false;
        active = false;
        plan = null;
        look = null;
        aligned = turning = 0;
        return true;
    }

    boolean onLeg(BlockPos feet) {
        return plan != null && (feet.equals(plan.bestNode()) || plan.steps().stream().anyMatch(s -> feet.equals(s.from())
            || s.kind() == Pathfinder.MoveKind.DIAGONAL && feet.getManhattanDistance(s.from()) == 1
                && feet.getManhattanDistance(s.to()) == 1));
    }

    // A witnessed floor below a different edge does not advance this search.
    // The descent controller still has to approve and execute the maneuver.
    boolean canDescend(BlockPos feet, SafeDescent.Overlook edge, SafeDescent.Method method) {
        return !remoteOre && !triedDrop && lead != null && lead.stand() != null && edge != null
            && method != SafeDescent.Method.CLIFF_STAIR && method != SafeDescent.Method.AVOID
            && edge.floorObserved() && edge.landingSurface() == SafeDescent.LandingSurface.DRY_SOLID
            && !edge.landingHazard() && !edge.landingLava() && edge.landingHostiles() == 0
            && edge.takeoffPos().getSquaredDistance(feet) <= 4 && edge.dropDepth() >= 5
            && edge.dropCol().withY(edge.landingY()).getSquaredDistance(lead.stand()) <= 9;
    }

    void startDrop() {
        triedDrop = true;
        look = null;
        aligned = turning = 0;
    }

    private void select(Lead next, BlockPos feet) {
        lead = next;
        plan = null;
        look = null;
        views.clear();
        aligned = turning = failures = legs = attempts = 0;
        flank = triedDrop = returned = passage = false;
        remoteOre = next != null && next.ore() && OreAccess.remote(feet, next.face());
        if (next != null) {
            best = Math.sqrt(feet.getSquaredDistance(next.face()));
            bearing = Vec3d.of(next.face().subtract(feet)).multiply(1, 0, 1).normalize();
            if (bearing.lengthSquared() < .1) bearing = Vec3d.fromPolar(0, heading);
        }
    }

    // A new order, meal or tool replacement cannot buy another staircase
    // or another lap at the same spot. Moving elsewhere can expose new ground.
    void observe(Perception sight, BlockPos feet, OreKind ore, float yaw) {
        observe(sight, feet, ore, yaw, false);
    }

    void observe(Perception sight, BlockPos feet, OreKind ore, float yaw, boolean inside) {
        this.inside = inside;
        active = true;
        if (epoch != sight.searchEpoch() || lastFeet == null || feet.getSquaredDistance(lastFeet) > 24 * 24) {
            epoch = sight.searchEpoch();
            heading = yaw;
            spent = reserved = surveys = widens = looks = advances = 0;
            walked.clear();
            obstructed.clear();
            checked.clear();
            examinedOre.clear();
            lastOre = null;
            select(null, feet);
        }
        if (kind != ore) {
            kind = ore;
            lastOre = null;
            select(null, feet);
        }
        lastFeet = feet.toImmutable();
        walked.add(lastFeet);
        spent++;
    }

    // An unsafe ore can justify looking from dry ground, never cutting
    // into the fluid. The normal mine/survey caller checks usable faces first.
    void reconsiderOre(Perception sight, BlockPos feet, Set<BlockPos> skip, Predicate<BlockPos> avoid) {
        if (lead != null && lead.ore()) {
            var state = sight.remembered(lead.face());
            if (state != null && TaskRunner.matchesOreBlock(state, kind) && !skip.contains(lead.face())
                    && !avoid.test(lead.face())) return;
            select(null, feet);
        }
        var ore = sight.nearestMatchingOre(kind, feet, skip, p -> sight.remembered(p) != null && !avoid.test(p)
            && examinedOre.stream().noneMatch(old -> old.kind() == kind && old.pos().getSquaredDistance(p) <= 3));
        if (ore == null || lead != null && OreAccess.remote(feet, ore)) return;
        select(new Lead(ore, landing(sight, ore, feet, avoid), true, false), feet);
    }

    private void retire(Perception sight, BlockPos feet) {
        if (lead.ore()) {
            lastOre = lead.face();
            examinedOre.add(new OreSite(kind, lastOre));
            wet = sight.isNearKnownFluidAboveOrSide(lastOre.getX(), lastOre.getY(), lastOre.getZ());
        } else checked.add(new Checked(lead.face(), lead.stand()));
        select(null, feet);
    }

    private boolean approach(Pathfinder paths, Perception sight, ClientPlayerEntity player, BlockPos feet,
                             Predicate<BlockPos> avoid, Predicate<BlockPos> mayCut) {
        var stand = landing(sight, lead.face(), feet, avoid);
        if (!Objects.equals(stand, lead.stand())) lead = new Lead(lead.face(), stand, lead.ore(), lead.ravine());
        var dest = stand == null ? lead.face() : stand;
        double range = stand == null ? 3 : 0;
        if (feet.getSquaredDistance(dest) <= range * range || flank && views.contains(dest)) return false;
        var goal = new Approach(sight, dest, range, avoid.or(obstructed::contains), mayCut, !lead.ore());
        var walk = paths.search(sight, player, feet, goal, WALK);
        if (!walk.isEmpty() && (walk.complete() || failures == 0
                && Math.sqrt(walk.bestNode().getSquaredDistance(dest)) + 2 <= Math.sqrt(feet.getSquaredDistance(dest)))) {
            int n = Math.min(12, walk.steps().size());
            var steps = List.copyOf(walk.steps().subList(0, n));
            plan = new Pathfinder.Plan(steps, true, steps.getLast().to(), true);
            return true;
        }
        if (stand == null || attempts == 0 || reserved >= MAX_CUTS || feet.getSquaredDistance(stand) > 8 * 8) return false;
        var access = paths.search(sight, player, feet, goal, Pathfinder.Options.passage(0));
        if (!access.complete() || access.isEmpty() || access.steps().size() > 10) return false;
        int cost = access.steps().stream().mapToInt(s -> s.toBreak().size()).sum();
        if (cost > 2 || cost + reserved > MAX_CUTS) return false;
        reserved += cost;
        plan = access;
        return true;
    }

    private record Approach(Perception sight, BlockPos dest, double range, Predicate<BlockPos> avoid,
                            Predicate<BlockPos> mayCut, boolean exploring) implements Pathfinder.Goal {
        public boolean isSatisfied(int x, int y, int z) {
            var p = new BlockPos(x, y, z);
            return p.getSquaredDistance(dest) <= range * range && tread(sight, p);
        }

        public double heuristic(int x, int y, int z) {
            return Pathfinder.ticksEstimate(x, y, z, dest.getX(), dest.getY(), dest.getZ());
        }

        public boolean allowsStep(Pathfinder.Step step) {
            var p = step.to();
            // The alternate route around a failed passage must still allow
            // a return. A larger drop needs a separate descent decision.
            if (exploring && step.from().getY() - p.getY() > 1) return false;
            if (!LavaSearch.safeColumn(sight, p) || Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ())
                    || avoid.test(p) || !step.toPlace().isEmpty()) return false;
            for (var cut : step.toBreak()) {
                var state = sight.getObserved(cut);
                if (cut.getSquaredDistance(dest) > 16 || state == null || HeldMining.needsHarvest(state)
                        || !mayCut.test(cut)) return false;
            }
            return true;
        }
    }

    // Change viewpoint around an obstruction, or move to the edge of
    // existing sight when there is no opening in view. No blind cuts here.
    private boolean moveView(CaveExplorer caves, Perception sight, BlockPos feet, Predicate<BlockPos> avoid) {
        var walks = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, lead == null ? 10 : 6,
            Set.of(), (a, b) -> tread(sight, b) && !avoid.test(b) && !obstructed.contains(b));
        BlockPos next = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        double bearing = Math.toRadians(heading + 90);
        for (var entry : walks.entrySet()) {
            var p = entry.getKey();
            if (inside && covered(p)) continue;
            if (p.getSquaredDistance(feet) < 4 || views.stream().anyMatch(old -> old.getSquaredDistance(p) < 4)) continue;
            int x = p.getX() - feet.getX(), z = p.getZ() - feet.getZ();
            double score;
            if (lead == null) {
                if (caves.isVisitedOrUnreachable(p) || p.getSquaredDistance(feet) < 16) continue;
                score = Math.hypot(x, z) + .5 * (x * Math.cos(bearing) + z * Math.sin(bearing));
            } else {
                double gap = Math.sqrt(p.getSquaredDistance(lead.face()));
                if (gap > best + 3) continue;
                int dx = lead.face().getX() - feet.getX(), dz = lead.face().getZ() - feet.getZ();
                score = Math.abs(x * dz - z * dx) / Math.max(1, Math.hypot(dx, dz)) - gap;
            }
            score -= .25 * entry.getValue().distance();
            if (score > bestScore) {
                bestScore = score;
                next = p;
            }
        }
        if (next == null) return false;
        plan = PortalWorksite.path(walks, next);
        return true;
    }

    // Nearby floor, wall and ceiling samples often describe one passage.
    // Count the ground we actually covered, independent of sight buckets.
    private boolean covered(BlockPos p) {
        for (var old : walked) if (p.getSquaredDistance(old) < 4) return true;
        return false;
    }

    private boolean freshFace(BlockPos face) {
        for (var old : walked) {
            int height = face.getY() - old.getY();
            if (height >= 0 && height <= 4 && face.withY(old.getY()).getSquaredDistance(old) < 4) return false;
        }
        return true;
    }

    // Follow a returnable floor beyond a mouth before trying other angles
    // on that same mouth. Each cardinal step is reversible: a single rise
    // or drop with observed head clearance on the lower side. No cuts here.
    private boolean advance(Perception sight, BlockPos feet, int tick, Predicate<BlockPos> avoid) {
        if (!tread(sight, feet) || avoid.test(feet)) return false;
        var walks = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, 10, Set.of(),
            (from, to) -> !obstructed.contains(to) && tread(sight, to) && !avoid.test(to)
                && !PortalWorksite.exposedDrop(sight, from, to));
        var nearby = sight.observedCaveSights().stream()
            .filter(s -> tick - s.tick() <= 3600 && feet.getSquaredDistance(s.pos()) <= 16 * 16
                && Pathfinder.dry(sight.getObserved(s.pos()))
                && freshFace(s.pos())).toList();
        Vec3d course = lead == null ? Vec3d.fromPolar(0, heading) : bearing;
        double bestScore = Double.NEGATIVE_INFINITY;
        BlockPos target = null;
        for (var entry : walks.entrySet()) {
            var p = entry.getKey();
            var delta = Vec3d.of(p.subtract(feet));
            double distance = delta.horizontalLength();
            if (distance < 2 || covered(p)) continue;
            // A shaded wall beside a shelf is useful even when there is
            // no ray to the floor directly beneath that particular wall.
            double shade = 0;
            for (var sample : nearby) {
                double gap = sample.pos().getSquaredDistance(p);
                if (gap <= 16) shade = Math.max(shade, 11 - sample.skyLight() - .5 * Math.sqrt(gap));
            }
            double forward = delta.dotProduct(course);
            // Without a fresh cave sample, extend a passage under a roof
            // but don't turn back onto a parallel strip of daylight.
            if (shade <= 0 && (!inside || forward < -.1)) continue;
            double descent = Math.clamp(-delta.y, -2, 4);
            double score = distance + .65 * forward + .7 * shade + .65 * descent
                - .4 * entry.getValue().distance();
            if (score > bestScore) {
                target = p;
                bestScore = score;
            }
        }
        if (target == null) return false;
        select(new Lead(target, target, false, false), feet);
        passage = true;
        plan = PortalWorksite.path(walks, target);
        return true;
    }

    void settled(BlockPos feet, RouteExecutor.Status result) {
        if (result == RouteExecutor.Status.RUNNING || plan == null) return;
        if (result == RouteExecutor.Status.COMPLETE && feet.equals(plan.bestNode())) {
            for (var step : plan.steps()) walked.add(step.to());
            if (passage) advances++;
        } else if (passage) {
            for (var step : plan.steps()) {
                if (step.from().equals(feet)) {
                    obstructed.add(step.to());
                    break;
                }
            }
        }
        if (lead != null) {
            double remaining = Math.sqrt(feet.getSquaredDistance(lead.face()));
            if (result == RouteExecutor.Status.COMPLETE && remaining + 1 <= best) {
                best = remaining;
                failures = 0;
            } else failures++;
            legs++;
        }
        plan = null;
    }

    void inspectFloor(Perception sight) {
        if (lead == null || lead.ore() || look == null) return;
        sight.inspectBankApproach(BlockPos.ofFloored(look), turning);
    }

    void looked(boolean facing) {
        if (look == null) return;
        if (facing) aligned++;
        if (++turning < 24 && aligned < 6) return;
        if (aligned >= 6) looks++;
        look = null;
        aligned = turning = 0;
        if (lead == null) surveys++;
        else attempts++;
    }

    Action next(Pathfinder paths, Perception sight, ClientPlayerEntity player, CaveExplorer caves, BlockPos feet,
                int hint, int tick, Predicate<BlockPos> avoid, Predicate<BlockPos> mayCut) {
        if (plan != null) return Action.WALK;
        if (spent > 1400 || checked.size() + examinedOre.size() >= 8) return Action.REPORT;
        boolean atOpening = lead == null ? inside : !lead.ore() && (passage || feet.equals(lead.stand()));
        if (atOpening && look == null) {
            if (advance(sight, feet, tick, avoid)) return Action.WALK;
            if (lead != null) {
                // Check the floor ahead once. Looking straight up at a
                // ceiling sample cannot reveal the next landing.
                if (attempts == 0) {
                    look = Vec3d.ofCenter(feet).add(bearing.multiply(5)).add(0, -.5, 0);
                    return Action.LOOK;
                }
                retire(sight, feet);
            }
        }
        if (lead == null) {
            var opening = opening(caves, sight, feet, hint, tick, avoid);
            if (opening != null) select(opening, feet);
        }
        if (look != null) return Action.LOOK;
        if (lead == null) {
            if (inside && advances > 0) return Action.REPORT;
            if (surveys < 2) {
                look = Vec3d.ofCenter(feet).add(Vec3d.fromPolar(15, heading + (surveys == 0 ? 50 : -50)).multiply(9));
                return Action.LOOK;
            }
            if (widens >= 3 || !moveView(caves, sight, feet, avoid)) return Action.REPORT;
            widens++;
            surveys = 0;
            return Action.WALK;
        }
        if (!avoid.test(lead.face())) {
            // Inspect from the new side before repricing the route. An
            // opening seen on that second look still deserves its approach.
            if (!remoteOre && (!flank || attempts >= 2) && legs < 8 && failures < 3
                    && approach(paths, sight, player, feet, avoid, mayCut)) return Action.WALK;
            if (attempts == 1 && !flank) {
                flank = true;
                if (moveView(caves, sight, feet, avoid)) return Action.WALK;
            }
            if (attempts < 2 || attempts == 2 && feet.equals(lead.stand()) && !views.contains(feet)) {
                views.add(feet.toImmutable());
                var face = Vec3d.ofCenter(lead.face());
                if (!lead.ore() && lead.face().getY() >= feet.getY()
                        && feet.getSquaredDistance(lead.face().withY(feet.getY())) < 4)
                    face = Vec3d.ofCenter(feet).add(bearing.multiply(4)).add(0, 1, 0);
                look = attempts == 0 ? face : face.add(-bearing.z * 1.5, .65, bearing.x * 1.5);
                return Action.LOOK;
            }
            // No pickup route appeared from the second angle. Rejoin
            // the survey over known dry ground, with no construction.
            if (remoteOre && !returned && !views.isEmpty() && !feet.equals(views.getFirst())) {
                returned = true;
                var home = new Approach(sight, views.getFirst(), 0, avoid, p -> false, false);
                var back = paths.search(sight, player, feet, home, WALK);
                if (back.complete() && !back.isEmpty() && back.steps().size() <= 8 && SurfaceLava.safe(sight, back)) {
                    plan = back;
                    return Action.WALK;
                }
            }
        }
        retire(sight, feet);
        return next(paths, sight, player, caves, feet, hint, tick, avoid, mayCut);
    }

    String report(BlockPos feet) {
        String ore = lastOre == null ? "" : " Saw " + kind.name().toLowerCase(java.util.Locale.ROOT) + " at "
            + lastOre.toShortString() + (wet ? " near fluid." : " without a safe approach.");
        String reason = spent > 1400 || checked.size() + examinedOre.size() >= 8
            ? "Reached the local search limit at " : "No further supported cave approach from ";
        return reason + feet.toShortString() + ". Tried " + checked.size()
            + (checked.size() == 1 ? " opening" : " openings") + " with " + looks + " views. Followed "
            + advances + (advances == 1 ? " passage leg." : " passage legs.") + ore
            + " Choose another area or an explicit excavation.";
    }
}
