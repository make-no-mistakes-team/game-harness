package io.gameharness.survival;

import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** Cut at most two treads into a natural wall opposite a sighting. The
 * quarry can leave sight during excavation. Only a fresh sighting and
 * the ordinary hunt checks can authorize a challenge after the turn. */
final class HuntPocket {
    enum Kind { CUT, STEP, CHECK }
    record Action(Kind kind, BlockPos at) {}

    private final BlockPos entry;
    private final Direction inward;
    private final Vec3d sighting;
    private final int started;
    private int checking = -1;

    private HuntPocket(BlockPos entry, Direction inward, Vec3d sighting, int tick) {
        this.entry = entry;
        this.inward = inward;
        this.sighting = sighting;
        started = tick;
    }

    static HuntPocket start(BlockPos feet, Vec3d target, Function<BlockPos, BlockState> seen,
                            Predicate<BlockPos> allowed, int tick) {
        var offset = Vec3d.ofBottomCenter(feet).subtract(target);
        double distance = offset.horizontalLength();
        if (distance < 4 || distance > 18 || Math.abs(offset.y) > 2 || !allowed.test(feet)) return null;
        for (var dir : Direction.Type.HORIZONTAL) {
            // A corner pocket would hide the target behind its own jamb.
            double forward = offset.x * dir.getOffsetX() + offset.z * dir.getOffsetZ();
            if (forward < distance * .92) continue;
            var step = feet.offset(dir);
            if (!rock(seen.apply(step.up())) || !rock(seen.apply(step))
                    || !safe(step, seen, allowed)) continue;
            return new HuntPocket(feet, dir, target, tick);
        }
        return null;
    }

    boolean current(int tick) {
        return tick - started < 125 && (checking < 0 || tick - checking < 26);
    }

    Vec3d look() { return sighting.add(0, .8, 0); }

    void checking(int tick) {
        if (checking < 0) checking = tick;
    }

    static boolean rock(BlockState state) {
        return state != null && (state.isOf(Blocks.NETHERRACK) || state.isOf(Blocks.BASALT)
            || state.isOf(Blocks.BLACKSTONE) || state.isOf(Blocks.STONE) || state.isOf(Blocks.DEEPSLATE));
    }

    private static boolean safe(BlockPos step, Function<BlockPos, BlockState> seen, Predicate<BlockPos> allowed) {
        var cap = seen.apply(step.up(2));
        if (!allowed.test(step) || !allowed.test(step.up()) || !Perception.isSolidSupport(seen.apply(step.down()))
                || !Perception.isSolidSupport(cap) || cap.getBlock() instanceof FallingBlock
                || !cap.isFullCube(EmptyBlockView.INSTANCE, BlockPos.ORIGIN)) return false;
        for (var side : Direction.values()) {
            if (side == Direction.DOWN) continue;
            var cell = step.offset(side);
            var low = seen.apply(cell);
            var high = seen.apply(cell.up());
            if (low != null && !low.getFluidState().isEmpty() || high != null && !high.getFluidState().isEmpty())
                return false;
        }
        return true;
    }

    Action next(BlockPos feet, Vec3d pos, Function<BlockPos, BlockState> seen, Predicate<BlockPos> allowed) {
        int depth = entry.getManhattanDistance(feet);
        if (depth > 2 || !entry.offset(inward, depth).equals(feet) || !allowed.test(feet)
                || !Perception.isSolidSupport(seen.apply(feet.down()))) return null;
        if (depth > 0) {
            var exit = feet.offset(inward.getOpposite());
            if (!allowed.test(exit) || !Perception.isSolidSupport(seen.apply(exit.down()))
                    || !Pathfinder.dry(seen.apply(exit)) || !Pathfinder.dry(seen.apply(exit.up()))) return null;
            if (!EndermanHunt.centered(pos)) return new Action(Kind.STEP, feet);
            if (EndermanHunt.stance(feet, seen, p -> false).roof()) return new Action(Kind.CHECK, feet);
        }
        if (depth == 2 || checking >= 0) return null;
        var step = feet.offset(inward);
        if (!safe(step, seen, allowed)) return null;
        var head = seen.apply(step.up());
        var low = seen.apply(step);
        if (!(rock(low) || Pathfinder.dry(low)) || !(rock(head) || Pathfinder.dry(head))) return null;
        if (rock(head)) return new Action(Kind.CUT, step.up());
        if (rock(low)) return new Action(Kind.CUT, step);
        return new Action(Kind.STEP, step);
    }
}
