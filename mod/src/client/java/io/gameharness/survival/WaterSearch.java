package io.gameharness.survival;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.BlockView;

/** A flowing stream or a sound is a lead, never authority to scoop. */
final class WaterSearch {
    enum Scoop { SWAP, AIM, FAILED }
    enum Scout { LOOK, WALK, SURFACE, DEFER }
    record Contact(BlockPos cell, Vec3d point) {}
    record Approach(BlockPos target, Pathfinder.Plan stairs) {}

    // A diagonal sliver past a stair lip may be the only part of the source in a use ray.
    private static final double[][] OFFSETS = {{.5, .85, .5}, {.1, .85, .5}, {.9, .85, .5},
        {.5, .85, .1}, {.5, .85, .9}, {.5, .48, .5},
        {.1, .85, .1}, {.1, .85, .9}, {.9, .85, .1}, {.9, .85, .9}};
    static final double PROBE_RANGE_SQ = (Motor.REACH + .57) * (Motor.REACH + .57);

    final TaskPolicy.WaterStop stop = new TaskPolicy.WaterStop();
    private int nextStopProbe;
    private final Map<BlockPos, Integer> rejected = new HashMap<>();
    private final Map<BlockPos, Integer> failedClicks = new HashMap<>();
    private final Set<BlockPos> triedBanks = new HashSet<>();
    private final Set<Long> explored = new HashSet<>();
    private int failedLeads;
    private BlockPos bankTarget;
    private BlockPos inspecting;
    private int inspectionTicks;
    private BlockPos passByBank;
    private int stepUntil = -40;
    private BlockPos sourceTarget;
    private BlockPos scoop;
    private boolean swapped;
    private BlockPos frontier;
    private int frontierTicks;
    private int scanTicks;
    private float scanYaw;
    private boolean inspect = true;
    private BlockPos scanned;
    private int scannedAt;
    private boolean listening;
    private final ArrayList<Perception.WaterSound> investigated = new ArrayList<>();
    private Perception.WaterSound listeningFrom;
    private Perception.WaterSound inspected;
    private int nextSurvey;
    private int searchEpoch;
    private boolean tookStairs;
    private Pathfinder.Plan bankWalk;
    private boolean openedPocket;
    enum Return { WALK, LOOK, LOCAL, STOP }
    private TaskRunner.Task overland;
    private int visit, lastGain, surveyTicks;
    private double bestGap;

    static boolean source(BlockState state) {
        return state != null && state.isOf(Blocks.WATER) && state.getFluidState().isStill();
    }

    static boolean stream(BlockState state) {
        return state != null && state.isOf(Blocks.WATER) && !state.getFluidState().isStill();
    }

    // Extrapolate the visible slope for a glance only. A thinner neighbour is downstream.
    static BlockPos upstreamGaze(BlockPos flow, BlockState state, Function<BlockPos, BlockState> observed) {
        int level = state.getFluidState().getLevel();
        if (level == 8) return flow.up(3); // falling column
        Direction upstream = null;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos neighbor = flow.offset(side);
            BlockState other = observed.apply(neighbor);
            if (source(other)) return neighbor;
            if (!stream(other)) continue;
            int adjacent = other.getFluidState().getLevel();
            if (adjacent > level) return flow.offset(side, 2);
            if (adjacent < level) upstream = side.getOpposite();
        }
        return upstream == null ? flow.up() : flow.offset(upstream, 2);
    }

    static boolean reserved(Iterable<TaskRunner.Task> queue) {
        for (var task : queue) {
            if (task.kind() == TaskRunner.TaskKind.USE_ITEM
                    && ("bucket".equals(task.target()) || "minecraft:bucket".equals(task.target()))) return true;
        }
        return false;
    }

    BlockPos scoopTarget() { return scoop; }
    boolean swapPending() { return swapped; }

    // Called only outside an active GUI job. Don't reopen a failed swap every tick.
    Scoop prepareScoop(BlockPos target, int slot) {
        scoop = target;
        if (swapped) {
            swapped = false;
            return slot >= 0 ? Scoop.AIM : Scoop.FAILED;
        }
        if (slot >= 0) return Scoop.AIM;
        swapped = true;
        return Scoop.SWAP;
    }

    BlockPos choose(BlockPos feet, BlockPos poured, BlockPos waypoint, Set<BlockPos> water,
                    Function<BlockPos, BlockState> observed, boolean fit, int tick) {
        return choose(feet, poured, waypoint, water, observed, fit, tick, null);
    }

    private boolean requestedSource(TaskRunner.Task task, Perception sight, BlockPos feet) {
        BlockPos p = task.pos();
        return task.kind() == TaskRunner.TaskKind.FILL_WATER && "model".equals(task.source())
            && !stop.detour(task) && p != null && p.getY() >= feet.getY() + 4
            && sight.observedWater().contains(p) && source(sight.getObserved(p))
            && !sight.isNearKnownLava(p.getX(), p.getY(), p.getZ());
    }

    TaskRunner.Task admit(TaskRunner.Task task, Perception sight, TravelProgress travel, Vec3d from) {
        var local = TaskPolicy.localWaterOrder(task, from.x, from.z);
        if (local == task) return task;
        var feet = BlockPos.ofFloored(from);
        return requestedSource(task, sight, feet) && travel.waterLanding(sight, feet, task.pos()) != null
            ? task : local;
    }

    TaskRunner.Task admit(TaskRunner.Task task, Perception sight, TravelProgress travel, Vec3d from,
                          boolean surface, int tick) {
        var local = admit(task, sight, travel, from);
        BlockPos at = task.pos();
        if (surface && task.kind() == TaskRunner.TaskKind.FILL_WATER && "model".equals(task.source())
                && !stop.detour(task) && SurfaceSurvey.overland(BlockPos.ofFloored(from), at)
                && local.pos() == null && from.squaredDistanceTo(Vec3d.ofCenter(at)) <= 96 * 96
                && Math.abs(from.y - at.getY()) <= 28 && sight.recentSurfaceWater(at, tick)
                && source(sight.getObserved(at)) && !sight.isNearKnownLava(at.getX(), at.getY(), at.getZ())
                && !blocked(at, sight::getObserved)) {
            overland = task;
            visit = sight.searchEpoch();
            bestGap = Math.hypot(at.getX() + .5 - from.x, at.getZ() + .5 - from.z);
            return task;
        }
        return local;
    }

    boolean overland(TaskRunner.Task work) { return work != null && work == overland; }

    Return surfaceReturn(TaskRunner.Task work, Perception sight, BlockPos feet, int ticks, int tick,
                         boolean fit, Predicate<BlockPos> avoid) {
        if (!overland(work) || sight.searchEpoch() != visit || !fit) return Return.STOP;
        var at = work.pos();
        // Never walk past a better local source for a delayed coordinate.
        if (stopSource(sight, feet, at, tick) != null) return Return.LOCAL;
        if (avoid.test(at) || !source(sight.getObserved(at))
                || sight.isNearKnownLava(at.getX(), at.getY(), at.getZ())) return Return.STOP;
        if (inRange(feet, at, true) && sight.observedWater().contains(at)) return Return.LOCAL;
        double gap = Math.hypot(at.getX() - feet.getX(), at.getZ() - feet.getZ());
        if (gap <= bestGap - 4) {
            bestGap = gap;
            lastGain = ticks;
        }
        if (ticks - lastGain > 300 || ticks >= 1200) return Return.STOP;
        if (gap > 12) return Return.WALK;
        return ++surveyTicks <= 18 ? Return.LOOK : Return.LOCAL;
    }

    boolean expired(boolean fit, int ticks, int progress) {
        int credit = fit ? Math.max(Math.min(lastGain, 1000), tookStairs ? Math.min(1200, progress) : 0) : 0;
        return TaskRunner.effectiveActiveTicks(ticks, credit) > (fit ? 440 : 55);
    }

    // The bucket ray was checked first. Nearby usable water wins even partway
    // up the flight. A named source alone never authorizes a blind climb.
    Approach destination(TaskRunner.Task task, Perception sight, TravelProgress travel, Pathfinder paths,
                         ClientPlayerEntity player, BlockPos feet, BlockPos poured, boolean fit, int tick,
                         Pathfinder.Plan current, Predicate<BlockPos> avoid) {
        if (stop.detour(task)) return new Approach(stopSource(sight, feet, task.pos(), tick), null);
        BlockPos local = choose(feet, poured, task.pos(), sight.observedWater(), sight::getObserved, fit, tick,
            p -> !sight.isNearKnownLava(p.getX(), p.getY(), p.getZ()) && !avoid.test(p));
        bankWalk = null;
        if (fit && current == null && local != null && poured == null && task.kind() == TaskRunner.TaskKind.FILL_WATER
                && "model".equals(task.source())
                && (inspecting == null || inspectionTicks == 0)) {
            var alternative = reachableBank(sight, feet, tick, avoid);
            if (alternative != null) {
                sourceTarget = alternative;
                finishInspection();
                return new Approach(alternative, null);
            }
        }
        BlockPos source = task.pos();
        if (!fit || !requestedSource(task, sight, feet) || avoid.test(source) || blocked(source, sight::getObserved)
                || local != null && (local.getY() <= feet.getY() + 3 || !tookStairs && !source.equals(local)
                    || current != null && !travel.retracing(current) && local.equals(bankTarget)))
            return new Approach(local, null);

        // A knockback or intervening action can move the player off the old
        // flight. Replan from actual footing instead of steering at a stale step.
        var route = travel.retracing(current) && current.steps().stream().anyMatch(step ->
            step.from().getSquaredDistance(feet) <= 2 || step.to().getSquaredDistance(feet) <= 2)
            ? current : null;
        if (route == null) {
            BlockPos landing = travel.waterLanding(sight, feet, source);
            if (landing != null && !avoid.test(landing))
                route = travel.waterStairs(paths, sight, player, feet, landing, tick, TaskRunner.scaffoldCount(player));
        }
        if (route == null) return new Approach(local, null);
        if (!safeStairs(sight, route, avoid)) {
            travel.blockStairs(tick);
            return new Approach(null, null);
        }
        tookStairs = true;
        // Don't lock the local bank choice to the distant waypoint as soon
        // as it enters the radius. The next steps may reveal nearer water.
        sourceTarget = null;
        return new Approach(source, route);
    }

    // A lake contains many cells. Price the supported walks to its banks
    // together before spending three retries on one obstructed side.
    private BlockPos reachableBank(Perception sight, BlockPos feet, int tick, Predicate<BlockPos> avoid) {
        var water = new ArrayList<BlockPos>();
        for (var p : sight.observedWater()) {
            if (inRange(feet, p, true) && source(sight.getObserved(p)) && canScoop(p, tick)
                    && !avoid.test(p) && !blocked(p, sight::getObserved)) water.add(p);
        }
        if (water.isEmpty()) return null;
        var walks = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, 16);
        // Breadth-first order gives the nearest reachable new angle first.
        for (var stand : walks.keySet()) {
            if (stand.equals(feet) || triedBanks.contains(stand) || avoid.test(stand)) continue;
            for (var p : water) {
                if (stand.getSquaredDistance(p) > 36 || !WaterBanks.usable(sight, stand, p)) continue;
                var plan = PortalWorksite.path(walks, stand);
                if (!safeStairs(sight, plan, avoid)) break;
                bankWalk = plan;
                return p;
            }
        }
        return null;
    }

    static boolean safeStairs(Perception sight, Pathfinder.Plan route, Predicate<BlockPos> avoid) {
        if (!route.observedTravel() || route.isEmpty() || route.steps().size() > 32) return false;
        for (var step : route.steps()) {
            var p = step.to();
            if (avoid.test(p) || Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ())
                    || sight.isNearKnownLava(p.getX(), p.getY(), p.getZ())) return false;
            for (var cell : step.toBreak()) {
                if (sight.isNearKnownFluidAboveOrSide(cell.getX(), cell.getY(), cell.getZ())) return false;
            }
            var floor = sight.getObserved(p.down());
            if (!Perception.isSolidSupport(floor)) {
                if (!step.toPlace().contains(p.down()) || !Pathfinder.dry(floor) || !floor.isReplaceable()
                        || !Perception.isSolidSupport(sight.getObserved(p.down(2)))) return false;
            } else if (!LavaSearch.safeColumn(sight, p)) return false;
            for (var cell : List.of(p, p.up())) {
                var seen = sight.getObserved(cell);
                if (!Pathfinder.dry(seen) && (seen == null || !step.toBreak().contains(cell)
                        || !seen.getFluidState().isEmpty() || Perception.isHazardBlock(seen))) return false;
            }
        }
        return true;
    }

    boolean canStop(Perception sight, BlockPos feet, BlockPos waypoint, int tick) {
        if (tick < nextStopProbe) return false;
        if (stopSource(sight, feet, waypoint, tick) != null) return true;
        // The water index can cover an entire lake above a dry staircase.
        nextStopProbe = tick + 20;
        return false;
    }

    // A brief diversion, not permission to chase flow, climb out or scout a new cave.
    BlockPos stopSource(Perception sight, BlockPos feet, BlockPos waypoint, int tick) {
        return choose(feet, null, waypoint, sight.observedWater(), sight::getObserved, true, tick,
            pos -> feet.getSquaredDistance(pos) <= 18 * 18 && Math.abs(pos.getY() - feet.getY()) <= 8
                && source(sight.getObserved(pos)) && !sight.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ()));
    }

    private BlockPos choose(BlockPos feet, BlockPos poured, BlockPos waypoint, Set<BlockPos> water,
                            Function<BlockPos, BlockState> observed, boolean fit, int tick, Predicate<BlockPos> eligible) {
        if (failedLeads >= 3) return null;
        if (!rejected.isEmpty()) rejected.values().removeIf(until -> until <= tick);
        if (!failedClicks.isEmpty()) failedClicks.values().removeIf(until -> until <= tick);
        if (poured != null && inRange(feet, poured, fit) && !blocked(poured, observed)) return poured;
        if (sourceTarget != null && water.contains(sourceTarget) && source(observed.apply(sourceTarget))
                && inRange(feet, sourceTarget, fit) && (eligible == null || eligible.test(sourceTarget))
                && !blocked(sourceTarget, observed)) return sourceTarget;
        BlockPos best = null;
        double score = Double.POSITIVE_INFINITY;
        for (BlockPos pos : water) {
            if (!inRange(feet, pos, fit) || eligible != null && !eligible.test(pos)) continue;
            BlockState state = observed.apply(pos);
            if ((!source(state) && !(fit && stream(state))) || blocked(pos, observed)) continue;
            int rise = pos.getY() - feet.getY();
            double cost = Math.sqrt(pos.getSquaredDistance(feet)) + Math.abs(rise);
            // Prefer a known source at comparable travel cost, but inspect a nearby stream before
            // crossing the cavern. Higher, fuller sections of a flow point toward its origin.
            if (stream(state)) cost += 20 + (8 - state.getFluidState().getLevel()) * 1.5 - Math.min(6, rise) * 2;
            // A waypoint breaks close ties. It must not hide a different pool down the slope.
            if (pos.equals(waypoint)) cost -= 2;
            if (cost < score) {
                best = pos;
                score = cost;
            }
        }
        sourceTarget = best != null && source(observed.apply(best)) ? best : null;
        return best;
    }

    static boolean inRange(BlockPos feet, BlockPos pos, boolean fit) {
        int dx = pos.getX() - feet.getX(), dz = pos.getZ() - feet.getZ();
        int radius = fit ? 24 : 6;
        int rise = pos.getY() - feet.getY();
        // A bank directly below a cliff is local even when a delayed coordinate is not.
        return rise >= (fit ? -28 : -2) && rise <= (fit ? 12 : 2) && dx * dx + dz * dz <= radius * radius;
    }

    // Estimate a staircase in the same units as Pathfinder.Goal.climbToY. Daylight is evidence
    // of a cheaper way out; a deep blind ascent without a pick is especially expensive.
    static int ascentCost(int y, int skyLight, boolean pickaxe) {
        if (skyLight >= 9) return 60;
        return Math.max(3, 63 - y) * (pickaxe ? 34 : 90);
    }

    Perception.AudioCue cue(Perception sight, BlockPos feet, int tick) {
        if (searchEpoch != sight.searchEpoch()) {
            resetScout();
            investigated.clear();
            scanned = null;
            searchEpoch = sight.searchEpoch();
        }
        investigated.removeIf(sample -> sample.nearby(feet, tick) == null);
        if (listeningFrom != null && listeningFrom.nearby(feet, tick) == null) listeningFrom = null;
        if (listeningFrom == null && frontier == null) {
            for (var sample : sight.recentWaterSounds(feet, tick)) {
                if (sample.alongBearing(feet) >= 8 || investigated.stream().anyMatch(sample::sameSector)) continue;
                listeningFrom = sample;
                break;
            }
        }
        return listeningFrom == null ? null : listeningFrom.cue();
    }

    private void finishListening() {
        if (listeningFrom == null) return;
        investigated.add(listeningFrom);
        if (investigated.size() > 16) investigated.removeFirst();
        listeningFrom = null;
    }

    float scanYaw() { return scanYaw; }
    BlockPos frontier() { return frontier; }

    Scout scout(BlockPos feet, float yaw, int ascent, boolean fit, Perception.AudioCue sound, int tick,
                Collection<Perception.CaveSight> openings, Function<BlockPos, BlockPos> tread, Predicate<BlockPos> dry) {
        if (frontier != null) {
            if (fit && ++frontierTicks <= 220 && dry.test(frontier)) return Scout.WALK;
            if (listeningFrom != null) sound = null;
            endLeg(false);
        }
        var sample = sound == null ? null : listeningFrom != null ? listeningFrom : new Perception.WaterSound(sound, feet);
        boolean newSound = sample != null && (inspected == null || !sample.sameSector(inspected));
        boolean freshView = scanned == null || tick - scannedAt >= 600 || scanned.getSquaredDistance(feet) >= 16;
        if (scanTicks == 0 && (newSound || inspect && freshView)) {
            inspect = false;
            listening = newSound;
            scanYaw = newSound ? (float) Math.toDegrees(sound.bearingRad()) - 90 : yaw;
            scanTicks = newSound ? 12 : 24;
        }
        if (scanTicks > 0) {
            if (listening && sample != null) inspected = sample;
            if (!listening && scanTicks % 8 == 0) scanYaw += 90;
            if (--scanTicks == 0) {
                nextSurvey = tick + 1;
                if (!listening) {
                    scanned = feet.toImmutable();
                    scannedAt = tick;
                }
            }
            return Scout.LOOK;
        }
        // Do not turn a bucket chore into an indefinite cave expedition or a blind shaft.
        if (fit && (ascent > 0 || sound != null) && explored.size() < 5 && tick >= nextSurvey) {
            nextSurvey = tick + 60;
            frontier = selectFrontier(feet, ascent, sound, openings, tread, dry);
            if (frontier != null) return Scout.WALK;
            if (listeningFrom != null && investigated.size() < 5) {
                finishListening();
                nextSurvey = tick + 1;
                return Scout.LOOK;
            }
        }
        return ascent > 1200 ? Scout.DEFER : Scout.SURFACE;
    }

    private BlockPos selectFrontier(BlockPos feet, int ascent, Perception.AudioCue sound,
                                    Collection<Perception.CaveSight> openings, Function<BlockPos, BlockPos> tread,
                                    Predicate<BlockPos> dry) {
        BlockPos best = null;
        BlockPos origin = listeningFrom == null ? feet : listeningFrom.heardAt();
        double bestCost = Math.min(240, ascent);
        for (var opening : openings) {
            if (opening.pos().getSquaredDistance(feet) > 32 * 32) continue;
            BlockPos pos = tread.apply(opening.pos());
            if (pos == null || explored.contains(CaveExplorer.sectorKey(pos)) || !dry.test(pos)) continue;
            double distance = Math.sqrt(pos.getSquaredDistance(feet));
            if (distance < 3) continue;
            double cost = 42 + distance * 5 + Math.abs(pos.getY() - feet.getY()) * 10;
            if (sound != null) {
                double direction = Math.atan2(pos.getZ() - origin.getZ(), pos.getX() - origin.getX());
                cost -= 100 * Math.cos(direction - sound.bearingRad());
            }
            if (cost < bestCost) {
                bestCost = cost;
                best = pos;
            }
        }
        if (best != null || sound == null) return best;
        // A sound in a visited corridor can still be useful. Only walk to an actual dry tread,
        // never dig toward a guessed water cell or add the guess to optical memory.
        for (int step = 8; step >= 3; step--) {
            if (listeningFrom != null && step <= listeningFrom.alongBearing(feet)) break;
            int dx = (int) Math.round(Math.cos(sound.bearingRad()) * step);
            int dz = (int) Math.round(Math.sin(sound.bearingRad()) * step);
            for (int dy = -1; dy <= 1; dy++) {
                BlockPos pos = origin.add(dx, dy, dz);
                if (pos.getSquaredDistance(feet) > 4 && !explored.contains(CaveExplorer.sectorKey(pos)) && dry.test(pos)) return pos;
            }
        }
        return null;
    }

    void endLeg(boolean arrived) {
        finishListening();
        explored.add(CaveExplorer.sectorKey(frontier));
        frontier = null;
        frontierTicks = nextSurvey = 0;
        inspect = arrived;
    }

    // Bank rejections concern the approach, not the source. A fresh live ray wins even
    // after a failed route or a backpack exchange, but a failed click has its own cooldown.
    Contact reachable(Perception sight, Vec3d eye, BlockPos poured, int tick, Function<BlockPos, Contact> probe) {
        if (poured != null && canScoop(poured, tick)) {
            var contact = probe.apply(poured);
            if (contact != null) return contact;
        }
        if (scoop != null && source(sight.getObserved(scoop))) {
            var contact = probe.apply(scoop);
            if (contact != null) return contact;
        }
        Contact best = null;
        double bestSq = PROBE_RANGE_SQ;
        for (BlockPos pos : sight.observedWater()) {
            double distance = eye.squaredDistanceTo(pos.getX() + .5, pos.getY() + .85, pos.getZ() + .5);
            if (distance >= bestSq || pos.equals(poured) || pos.equals(scoop)
                    || !source(sight.getObserved(pos)) || !canScoop(pos, tick)) continue;
            var contact = probe.apply(pos);
            if (contact == null) continue;
            bestSq = distance;
            best = contact;
        }
        return best;
    }

    private static boolean safeStep(Perception sight, BlockPos step) {
        return Pathfinder.dry(sight.getObserved(step)) && Pathfinder.dry(sight.getObserved(step.up()))
            && Perception.isSolidSupport(sight.getObserved(step.down())) && !Pathfinder.besideCliff(sight, step)
            && !sight.isNearKnownLava(step.getX(), step.getY(), step.getZ())
            && !Pathfinder.isAdjacentToOpenLavaDrop(sight, step.getX(), step.getY(), step.getZ());
    }

    static BlockPos passByStep(Perception sight, BlockPos feet, BlockPos source) {
        if (!source(sight.getObserved(source)) || !Perception.isSolidSupport(sight.getObserved(feet.down()))) return null;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos step = feet.offset(side);
            if (step.getSquaredDistance(source) < feet.getSquaredDistance(source)
                    && safeStep(sight, step) && possibleRay(sight, step, source)) return step;
        }
        return null;
    }

    // At most one level step. Never let a missed opportunity spin into a second navigation task.
    BlockPos nearbyStep(Perception sight, BlockPos feet, int tick) {
        if (passByBank != null) {
            if (tick < stepUntil && feet.getSquaredDistance(passByBank) == 1 && safeStep(sight, passByBank))
                return passByBank;
            passByBank = null;
        }
        if (tick < stepUntil + 40) return null;
        stepUntil = tick;
        BlockPos closest = null;
        double best = 36;
        for (BlockPos pos : sight.observedWater()) {
            double distance = feet.getSquaredDistance(pos);
            if (distance < best && source(sight.getObserved(pos)) && canScoop(pos, tick)) {
                best = distance;
                closest = pos;
            }
        }
        if (closest != null) passByBank = passByStep(sight, feet, closest);
        if (passByBank != null) stepUntil = tick + 16;
        return passByBank;
    }

    private static BlockPos obstruction(Perception sight, Vec3d eye, Vec3d point, BlockPos ignore) {
        return BlockView.raycast(eye, point, sight, (view, cell) -> {
            var state = view.getObserved(cell);
            return state != null && !cell.equals(ignore) && (!Perception.isPassable(state) || Motor.isClearableMask(state))
                ? cell.toImmutable() : null;
        }, view -> null);
    }

    static boolean possibleRay(Perception sight, BlockPos feet, BlockPos target) {
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
        return possibleContact(eye, target, point -> obstruction(sight, eye, point, null) == null);
    }

    // Only the single witnessed obstruction of a reachable ray, never a tunnel into a pocket.
    static BlockPos bankObstruction(Perception sight, Vec3d eye, BlockPos target) {
        Vec3d point = aim(target);
        if (!source(sight.getObserved(target)) || eye.squaredDistanceTo(point) > Motor.REACH_SQ) return null;
        BlockPos cap = obstruction(sight, eye, point, null);
        if (cap == null || obstruction(sight, eye, point, cap) != null) return null;
        BlockState above = sight.getObserved(cap.up());
        if (above == null || above.getBlock() instanceof net.minecraft.block.FallingBlock
                || Pathfinder.protectedBlock(above) || Pathfinder.protectedBlock(sight.getObserved(cap))
                || sight.isNearKnownLava(cap.getX(), cap.getY(), cap.getZ())
                || sight.isNearKnownFluidAboveOrSide(cap.getX(), cap.getY(), cap.getZ())) return null;
        return cap;
    }

    // A partial dry route can reveal a missing bank. A wet or constructed shortcut needs
    // a complete, short route before committing, and a hurt player only gets a few dry steps.
    Pathfinder.Plan approach(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                             BlockPos feet, BlockPos target, boolean fit, int scaffolds) {
        return approach(paths, sight, player, feet, target, fit, scaffolds, null);
    }

    Pathfinder.Plan approach(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                             BlockPos feet, BlockPos target, boolean fit, int scaffolds, TaskRunner.Task task) {
        if (!target.equals(bankTarget)) {
            bankTarget = target;
            inspecting = null;
        }
        if (bankWalk != null && fit && target.equals(sourceTarget) && feet.equals(bankWalk.steps().getFirst().from())) {
            var plan = bankWalk;
            bankWalk = null;
            if (WaterBanks.usable(sight, plan.bestNode(), target) && safeStairs(sight, plan, p -> false)) return plan;
        }
        var dry = paths.search(sight, player, feet, bank(sight, target, false),
            Pathfinder.Options.travel(fit ? scaffolds : 0, false));
        if (!fit) return safeWhenHurt(sight, dry) ? dry : null;
        if (dry.complete()) return dry;
        if (feet.getSquaredDistance(target) <= 12 * 12) {
            if (scaffolds > 0) {
                var built = paths.search(sight, player, feet, bank(sight, target, true),
                    Pathfinder.Options.access(Math.min(2, scaffolds)));
                if (safeShortcut(sight, built, target)) return built;
            }
            var shortcut = paths.search(sight, player, feet, bank(sight, target, false),
                Pathfinder.Options.surface(0, false));
            if (safeShortcut(sight, shortcut, target)) return shortcut;
        }
        if (!openedPocket && triedBanks.contains(feet) && task != null && task.kind() == TaskRunner.TaskKind.FILL_WATER
                && "model".equals(task.source()) && !stop.detour(task) && source(sight.getObserved(target))
                && feet.getSquaredDistance(target) <= 36 && LavaSurvey.tread(sight, feet)) {
            var access = bankStep(paths, sight, player, feet, target);
            if (access != null) {
                openedPocket = true;
                return access;
            }
        }
        return dry.isEmpty() || dry.bestNode().getSquaredDistance(target) >= feet.getSquaredDistance(target)
            ? null : dry;
    }

    // One adjacent work stance after the ordinary bank scan. Every obstruction
    // has to be witnessed and clearable by the normal travel executor. The
    // prospective ray is a reason to try this stance, never a successful use.
    private Pathfinder.Plan bankStep(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                     BlockPos feet, BlockPos target) {
        var goal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                var stand = new BlockPos(x, y, z);
                if (stand.equals(feet) || triedBanks.contains(stand)
                        || x == target.getX() && z == target.getZ()
                        || !Perception.isSolidSupport(sight.getObserved(stand.down()))) return false;
                var eye = Vec3d.ofBottomCenter(stand).add(0, 1.62, 0);
                return possibleContact(eye, target, point -> obstruction(sight, eye, point, stand.up()) == null);
            }
            public boolean workPocket(int x, int y, int z) { return isSatisfied(x, y, z); }
            public boolean allowsStep(Pathfinder.Step step) {
                if (!feet.equals(step.from()) || step.toBreak().isEmpty() || !step.toPlace().isEmpty()
                        || step.kind() != Pathfinder.MoveKind.STEP_UP && step.kind() != Pathfinder.MoveKind.DIG_WALK)
                    return false;
                for (var cut : step.toBreak()) {
                    if (cut.getX() == target.getX() && cut.getZ() == target.getZ()) return false;
                    if (sight.isNearKnownFluidAboveOrSide(cut.getX(), cut.getY(), cut.getZ())) return false;
                }
                return true;
            }
            public double heuristic(int x, int y, int z) { return 0; }
            public boolean acceptsPartial(int x, int y, int z) { return false; }
        };
        var route = paths.search(sight, player, feet, goal, Pathfinder.Options.access(0));
        return route.complete() && safeStairs(sight, route, p -> false) ? route : null;
    }

    static boolean safeWhenHurt(Perception sight, Pathfinder.Plan plan) {
        if (!plan.complete() || !plan.observedTravel() || plan.steps().size() > 5) return false;
        for (var step : plan.steps()) {
            var to = step.to();
            if (!step.toBreak().isEmpty() || !step.toPlace().isEmpty() || to.getY() < step.from().getY() - 1
                    || Pathfinder.besideCliff(sight, to)
                    || Pathfinder.isAdjacentToOpenLavaDrop(sight, to.getX(), to.getY(), to.getZ())) return false;
        }
        return true;
    }

    private static boolean safeShortcut(Perception sight, Pathfinder.Plan plan, BlockPos target) {
        if (!plan.complete() || plan.isEmpty() || plan.steps().size() > 10) return false;
        for (var step : plan.steps()) {
            BlockPos to = step.to();
            if (step.toPlace().contains(target) || Pathfinder.isAdjacentToOpenLavaDrop(sight, to.getX(), to.getY(), to.getZ())) return false;
            // Never drop or drift into a falling column. A short wade needs breathable air and a floor.
            if (step.kind() == Pathfinder.MoveKind.SWIM || step.kind() == Pathfinder.MoveKind.DROP) {
                BlockState body = sight.getObserved(to);
                if (!Pathfinder.dry(body) && (!source(body) || !Pathfinder.dry(sight.getObserved(to.up()))
                        || !Perception.isSolidSupport(sight.getObserved(to.down())))) return false;
            }
        }
        return true;
    }

    private Pathfinder.Goal bank(Perception sight, BlockPos target, boolean build) {
        var aim = aim(target);
        var reach = Pathfinder.Goal.interactReach(target, Motor.REACH);
        return new Pathfinder.Goal() {
            @Override public boolean isSatisfied(int x, int y, int z) {
                if (aim.squaredDistanceTo(x + .5, y + 1.62, z + .5) > PROBE_RANGE_SQ) return false;
                var feet = new BlockPos(x, y, z);
                if (triedBanks.contains(feet) || feet.down().equals(target)
                        || !Pathfinder.dry(sight.getObserved(feet)) || !Pathfinder.dry(sight.getObserved(feet.up()))
                        || sight.isNearKnownLava(x, y, z) || Pathfinder.isAdjacentToOpenLavaDrop(sight, x, y, z)) return false;
                var floor = sight.getObserved(feet.down());
                if (!Perception.isSolidSupport(floor) && !(build && floor != null && floor.isReplaceable()
                        && !Perception.isHazardBlock(floor))) return false;
                // Known stone or glass in the bucket ray makes this bank useless. Unknown
                // sightlines warrant a look, never a click; the live item ray decides that.
                return possibleRay(sight, feet, target);
            }

            @Override public double heuristic(int x, int y, int z) {
                return reach.heuristic(x, y, z);
            }
        };
    }

    static Vec3d aim(BlockPos pos) {
        return new Vec3d(pos.getX() + 0.5, pos.getY() + 0.85, pos.getZ() + 0.5);
    }

    static Contact contact(Vec3d eye, BlockPos pos, Predicate<Vec3d> hit) {
        if (eye.squaredDistanceTo(pos.getX() + .5, pos.getY() + .85, pos.getZ() + .5) > PROBE_RANGE_SQ) return null;
        var aim = BucketSight.find(eye, pos, OFFSETS, null, hit);
        return aim == null ? null : new Contact(pos, aim);
    }

    // Path search scores many hypothetical stances. Check fine aim only
    // when the player is actually in place to use the bucket.
    private static boolean possibleContact(Vec3d eye, BlockPos pos, Predicate<Vec3d> hit) {
        if (eye.squaredDistanceTo(aim(pos)) > PROBE_RANGE_SQ) return false;
        for (var offset : OFFSETS) {
            var point = Vec3d.of(pos).add(offset[0], offset[1], offset[2]);
            if (eye.squaredDistanceTo(point) <= Motor.REACH_SQ && hit.test(point)) return true;
        }
        return false;
    }

    boolean canScoop(BlockPos pos, int tick) {
        return failedClicks.getOrDefault(pos, 0) <= tick;
    }

    boolean triedLead() { return failedLeads > 0; }

    boolean changeBank(BlockPos feet) {
        if (triedBanks.size() >= 3 || !triedBanks.add(feet.toImmutable())) return false;
        inspecting = feet.toImmutable();
        inspectionTicks = 0;
        return true;
    }

    int inspectBank(BlockPos feet) {
        if (feet.equals(inspecting)) return ++inspectionTicks;
        inspecting = null;
        return 0;
    }

    void finishInspection() {
        inspecting = null;
    }

    private boolean blocked(BlockPos pos, Function<BlockPos, BlockState> observed) {
        for (BlockPos failed : rejected.keySet()) {
            // A newly seen source at the head of a rejected stream is fresh evidence.
            if (failed.equals(pos) || failed.getSquaredDistance(pos) <= 4
                    && source(observed.apply(failed)) == source(observed.apply(pos))) return true;
        }
        return false;
    }

    void reject(BlockPos pos, int tick) {
        rejected.put(pos.toImmutable(), tick + 600);
        failedLeads++;
        if (pos.equals(sourceTarget)) sourceTarget = null;
        if (pos.equals(scoop)) {
            failedClicks.put(pos.toImmutable(), tick + 120);
            scoop = null;
        }
    }

    void reset() {
        stop.clear();
        scanned = null;
        nextStopProbe = 0;
        rejected.clear();
        failedClicks.clear();
        investigated.clear();
        endTask();
    }

    void endTask() {
        tookStairs = openedPocket = false;
        overland = null;
        lastGain = surveyTicks = 0;
        bankWalk = null;
        bankTarget = inspecting = passByBank = null;
        stepUntil = -40;
        failedLeads = 0;
        triedBanks.clear();
        swapped = false;
        sourceTarget = scoop = null;
        resetScout();
    }

    private void resetScout() {
        inspect = true;
        explored.clear();
        frontier = null;
        frontierTicks = scanTicks = nextSurvey = 0;
        inspected = listeningFrom = null;
    }
}
