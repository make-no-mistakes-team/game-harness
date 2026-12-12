package io.gameharness.survival;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A flowing stream or a sound is a lead, never authority to scoop. */
final class WaterSearch {
    enum Scoop { SWAP, AIM, FAILED }
    enum Scout { LOOK, WALK, SURFACE, DEFER }

    private final Set<BlockPos> rejected = new HashSet<>();
    private final Set<Long> explored = new HashSet<>();
    private final MiningFace.Pursuit pursuit = new MiningFace.Pursuit();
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
            if (task.kind() == TaskRunner.TaskKind.FILL_WATER) return task.pos() != null;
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
                    Function<BlockPos, BlockState> observed) {
        // A named bank may be outside optical memory. Walk there on witnessed terrain and check it in person.
        if (waypoint != null) return rejected.contains(waypoint) ? null : waypoint;
        if (poured != null && poured.getSquaredDistance(feet) <= 64 * 64 && !rejected.contains(poured)) return poured;
        if (sourceTarget != null && water.contains(sourceTarget) && source(observed.apply(sourceTarget))) return sourceTarget;
        BlockPos best = null;
        double score = Double.POSITIVE_INFINITY;
        for (BlockPos pos : water) {
            double distance = pos.getSquaredDistance(feet);
            if (distance > 64 * 64 || rejected.contains(pos)) continue;
            BlockState state = observed.apply(pos);
            if (!source(state) && !stream(state)) continue;
            int rise = pos.getY() - feet.getY();
            double cost = Math.sqrt(distance) + Math.abs(rise);
            // Prefer a known source at comparable travel cost, but inspect a nearby stream before
            // crossing the cavern. Higher, fuller sections of a flow point toward its origin.
            if (stream(state)) cost += 20 + (8 - state.getFluidState().getLevel()) * 1.5 - Math.min(6, rise) * 2;
            if (cost < score) {
                best = pos;
                score = cost;
            }
        }
        sourceTarget = best != null && source(observed.apply(best)) ? best : null;
        return best;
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
        if (scanTicks == 0 && (newSound || inspect && ascent > 0)) {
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

    Pathfinder.Goal stance(BlockPos target, BlockPos feet, Predicate<BlockPos> dry) {
        return pursuit.advance(target, feet) ? pursuit.stance(target, false, dry) : null;
    }

    boolean changeBank(BlockPos feet) { return pursuit.anotherStance(feet); }
    boolean blocked(BlockPos pos) { return rejected.contains(pos); }

    void reject(BlockPos pos) {
        rejected.add(pos);
        if (pos.equals(sourceTarget)) sourceTarget = null;
        if (pos.equals(scoop)) scoop = null;
        pursuit.reset();
    }

    void reset() {
        rejected.clear();
        inspect = true;
        swapped = false;
        explored.clear();
        sourceTarget = scoop = frontier = null;
        frontierTicks = scanTicks = nextSurvey = 0;
        inspectedCue = -1;
        pursuit.reset();
    }
}
