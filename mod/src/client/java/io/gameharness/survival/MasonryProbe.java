package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** One roof column and at most two short side openings per permission.
 * A face cleared at the end of one order is not authority for another. */
final class MasonryProbe {
    private final Set<BlockPos> reserved = new HashSet<>();
    private boolean passageFound;
    private BlockPos advance;

    boolean available() { return !passageFound && advance == null && reserved.size() < 2; }
    void blocked() { advance = null; }
    void arrived(BlockPos feet) { if (feet.equals(advance)) advance = null; }
    void opened(BlockPos column) { advance = column; }
    int attempts() { return reserved.size(); }

    boolean reserve(BlockPos at) {
        return available() && at != null && reserved.add(at);
    }

    // Leave doors, stairs, partial supports, ordinary stone and player-made
    // shafts intact. No opening is needed beside an existing built passage.
    static boolean corridor(BlockPos at, Perception sight, Set<BlockPos> cuts) {
        for (var side : Direction.Type.HORIZONTAL) {
            var next = at.offset(side);
            var step = RoomTrail.edge(at, side, sight::remembered);
            if (RoomTrail.door(sight.remembered(next))) return true;
            if (step == null || cuts.contains(step.at()) || step.action() != RoomTrail.Action.WALK
                    || !RoomTrail.clue(sight.remembered(step.at().down()))) continue;
            for (var d : Direction.Type.HORIZONTAL) {
                var wall = step.at().offset(d);
                if (RoomTrail.brick(sight.remembered(wall)) && RoomTrail.brick(sight.remembered(wall.up())))
                    return true;
            }
        }
        return false;
    }

    BlockPos find(BlockPos at, Direction heading, Perception sight, Predicate<BlockPos> allowed) {
        if (!available() || !LavaSurvey.tread(sight, at) || !LavaSearch.safeColumn(sight, at)
                || corridor(at, sight, reserved)) return null;
        BlockPos best = null;
        int rank = -1;
        for (var d : Direction.Type.HORIZONTAL) {
            var p = at.offset(d);
            if (reserved.contains(p) || !RoomTrail.brick(sight.remembered(p))
                    || !RoomTrail.brick(sight.remembered(p.up())) || !RoomTrail.floor(sight.remembered(p.down()))
                    || !allowed.test(p) || !allowed.test(p.up())) continue;
            int value = d == heading ? 2 : d == heading.getOpposite() ? 0 : 1;
            if (RoomTrail.brick(sight.remembered(p.down()))) value += 3;
            if (value > rank) {
                best = p;
                rank = value;
            }
        }
        return best;
    }

    void observe(BlockPos feet, Perception sight) {
        arrived(feet);
        if (corridor(feet, sight, reserved)) passageFound = true;
    }

    RoomTrail.Choice advance(BlockPos feet, Perception sight) {
        if (advance == null) return null;
        for (var d : Direction.Type.HORIZONTAL) {
            if (!feet.offset(d).equals(advance)) continue;
            var step = RoomTrail.edge(feet, d, sight::remembered);
            if (step != null && step.action() == RoomTrail.Action.WALK && step.at().equals(advance))
                return new RoomTrail.Choice(step, advance, false);
        }
        advance = null;
        return null;
    }
}
