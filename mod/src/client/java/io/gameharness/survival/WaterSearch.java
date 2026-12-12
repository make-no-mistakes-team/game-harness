package io.gameharness.survival;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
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

    private static final double[][] OFFSETS = {{.5, .85, .5}, {.2, .85, .5}, {.8, .85, .5},
        {.5, .85, .2}, {.5, .85, .8}, {.5, .48, .5}};
    static final double PROBE_RANGE_SQ = (Motor.REACH + .37) * (Motor.REACH + .37);

    private final Map<BlockPos, Integer> rejected = new HashMap<>();
    private final Map<BlockPos, Integer> failedClicks = new HashMap<>();
    private final Set<BlockPos> triedBanks = new HashSet<>();
    private final Set<Long> explored = new HashSet<>();
    private int failedLeads;
    private BlockPos bankTarget;
    private BlockPos sourceTarget;
    private BlockPos scoop;
    private boolean swapped;
    private BlockPos frontier;
    private int frontierTicks;
    private int scanTicks;
    private float scanYaw;
    private boolean inspect = true;
    private boolean listening;
    private int inspectedCue = -1;
    private int nextSurvey;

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
        if (failedLeads >= 3) return null;
        if (!rejected.isEmpty()) rejected.values().removeIf(until -> until <= tick);
        if (!failedClicks.isEmpty()) failedClicks.values().removeIf(until -> until <= tick);
        // A coordinate is evidence of a lead, not a requirement to cross the cave after it fails.
        if (waypoint != null && inRange(feet, waypoint, fit, false) && !blocked(waypoint, observed)
                && (waypoint.equals(poured) || source(observed.apply(waypoint)))) return waypoint;
        if (poured != null && inRange(feet, poured, fit, false) && !blocked(poured, observed)) return poured;
        boolean local = waypoint != null || failedLeads > 0;
        if (sourceTarget != null && water.contains(sourceTarget) && source(observed.apply(sourceTarget))
                && inRange(feet, sourceTarget, fit, local) && !blocked(sourceTarget, observed)) return sourceTarget;
        BlockPos best = null;
        double score = Double.POSITIVE_INFINITY;
        for (BlockPos pos : water) {
            if (!inRange(feet, pos, fit, local && !pos.equals(waypoint))) continue;
            BlockState state = observed.apply(pos);
            if ((!source(state) && !(fit && stream(state))) || blocked(pos, observed)) continue;
            int rise = pos.getY() - feet.getY();
            double cost = Math.sqrt(pos.getSquaredDistance(feet)) + Math.abs(rise);
            // Prefer a known source at comparable travel cost, but inspect a nearby stream before
            // crossing the cavern. Higher, fuller sections of a flow point toward its origin.
            if (stream(state)) cost += 20 + (8 - state.getFluidState().getLevel()) * 1.5 - Math.min(6, rise) * 2;
            if (pos.equals(waypoint)) cost -= 16;
            if (cost < score) {
                best = pos;
                score = cost;
            }
        }
        sourceTarget = best != null && source(observed.apply(best)) ? best : null;
        return best;
    }

    private static boolean inRange(BlockPos feet, BlockPos pos, boolean fit, boolean local) {
        int radius = !fit ? 6 : local ? 20 : 48;
        int rise = Math.abs(feet.getY() - pos.getY());
        return rise <= (!fit ? 2 : local ? 6 : 24) && pos.getSquaredDistance(feet) <= radius * radius;
    }

    // Estimate a staircase in the same units as Pathfinder.Goal.climbToY. Daylight is evidence
    // of a cheaper way out; a deep blind ascent without a pick is especially expensive.
    static int ascentCost(int y, int skyLight, boolean pickaxe) {
        if (skyLight >= 9) return 60;
        return Math.max(3, 63 - y) * (pickaxe ? 34 : 90);
    }

    float scanYaw() { return scanYaw; }
    BlockPos frontier() { return frontier; }

    Scout scout(BlockPos feet, float yaw, int ascent, boolean fit, Perception.AudioCue sound, int tick,
                Collection<Perception.CaveSight> openings, Function<BlockPos, BlockPos> tread, Predicate<BlockPos> dry) {
        if (frontier != null) {
            if (fit && ++frontierTicks <= 220 && dry.test(frontier)) return Scout.WALK;
            endLeg(false);
        }
        boolean newSound = sound != null && (inspectedCue < 0 || sound.tick() - inspectedCue >= 60);
        if (scanTicks == 0 && (newSound || inspect)) {
            inspect = false;
            listening = newSound;
            scanYaw = newSound ? (float) Math.toDegrees(sound.bearingRad()) - 90 : yaw;
            scanTicks = newSound ? 12 : 24;
        }
        if (scanTicks > 0) {
            if (listening && sound != null) inspectedCue = sound.tick();
            if (!listening && scanTicks % 8 == 0) scanYaw += 90;
            if (--scanTicks == 0) nextSurvey = tick + 1;
            return Scout.LOOK;
        }
        // Do not turn a bucket chore into an indefinite cave expedition or a blind shaft.
        if (fit && (ascent > 0 || sound != null) && explored.size() < 5 && tick >= nextSurvey) {
            nextSurvey = tick + 60;
            frontier = selectFrontier(feet, ascent, sound, openings, tread, dry);
            if (frontier != null) return Scout.WALK;
        }
        return ascent > 1200 ? Scout.DEFER : Scout.SURFACE;
    }

    private BlockPos selectFrontier(BlockPos feet, int ascent, Perception.AudioCue sound,
                                    Collection<Perception.CaveSight> openings, Function<BlockPos, BlockPos> tread,
                                    Predicate<BlockPos> dry) {
        BlockPos best = null;
        double bestCost = Math.min(240, ascent);
        for (var opening : openings) {
            if (opening.pos().getSquaredDistance(feet) > 32 * 32) continue;
            BlockPos pos = tread.apply(opening.pos());
            if (pos == null || explored.contains(CaveExplorer.sectorKey(pos)) || !dry.test(pos)) continue;
            double distance = Math.sqrt(pos.getSquaredDistance(feet));
            if (distance < 3) continue;
            double cost = 42 + distance * 5 + Math.abs(pos.getY() - feet.getY()) * 10;
            if (sound != null) {
                double direction = Math.atan2(pos.getZ() - feet.getZ(), pos.getX() - feet.getX());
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
            int dx = (int) Math.round(Math.cos(sound.bearingRad()) * step);
            int dz = (int) Math.round(Math.sin(sound.bearingRad()) * step);
            for (int dy = -1; dy <= 1; dy++) {
                BlockPos pos = feet.add(dx, dy, dz);
                if (!explored.contains(CaveExplorer.sectorKey(pos)) && dry.test(pos)) return pos;
            }
        }
        return null;
    }

    void endLeg(boolean arrived) {
        explored.add(CaveExplorer.sectorKey(frontier));
        frontier = null;
        frontierTicks = nextSurvey = 0;
        inspect = arrived;
    }

    // A partial dry route can reveal a missing bank. A wet or constructed shortcut needs
    // a complete, short route before committing, and a hurt player only gets a few dry steps.
    Pathfinder.Plan approach(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                             BlockPos feet, BlockPos target, boolean fit, int scaffolds) {
        if (!target.equals(bankTarget)) {
            bankTarget = target;
            triedBanks.clear();
        }
        var dry = paths.search(sight, player, feet, bank(sight, target, false),
            Pathfinder.Options.travel(fit ? scaffolds : 0, false));
        if (!fit) return safeWhenHurt(sight, dry) ? dry : null;
        if (dry.complete()) return dry;
        if (feet.getSquaredDistance(target) <= 12 * 12) {
            var shortcut = paths.search(sight, player, feet, bank(sight, target, scaffolds > 0),
                Pathfinder.Options.surface(Math.min(2, scaffolds), false));
            if (safeShortcut(sight, shortcut, target)) return shortcut;
        }
        return dry.isEmpty() || dry.bestNode().getSquaredDistance(target) >= feet.getSquaredDistance(target)
            ? null : dry;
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
                var eye = new Vec3d(x + .5, y + 1.62, z + .5);
                return contact(eye, target, point -> BlockView.raycast(eye, point, sight, (view, cell) -> {
                    var state = view.getObserved(cell);
                    return state != null && !Perception.isPassable(state) ? Boolean.FALSE : null;
                }, view -> Boolean.TRUE)) != null;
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
        for (var offset : OFFSETS) {
            var point = new Vec3d(pos.getX() + offset[0], pos.getY() + offset[1], pos.getZ() + offset[2]);
            if (eye.squaredDistanceTo(point) <= Motor.REACH_SQ && hit.test(point)) return new Contact(pos, point);
        }
        return null;
    }

    boolean canScoop(BlockPos pos, int tick) {
        return failedClicks.getOrDefault(pos, 0) <= tick;
    }

    boolean triedLead() { return failedLeads > 0; }

    boolean changeBank(BlockPos feet) {
        return triedBanks.size() < 2 && triedBanks.add(feet.toImmutable());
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
        rejected.clear();
        failedClicks.clear();
        endTask();
    }

    void endTask() {
        bankTarget = null;
        failedLeads = 0;
        triedBanks.clear();
        inspect = true;
        swapped = false;
        explored.clear();
        sourceTarget = scoop = frontier = null;
        frontierTicks = scanTicks = nextSurvey = 0;
        inspectedCue = -1;
    }
}
