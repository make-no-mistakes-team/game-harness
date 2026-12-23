package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.StairsBlock;
import net.minecraft.block.SlabBlock;
import net.minecraft.world.EmptyBlockView;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** One level threshold with a witnessed floor on the far side. A walk
 * through an open panel never grants permission to reopen a closed one. */
final class Doorway {
    enum Action { BLOCKED, OPEN, CROSS }

    static boolean floor(BlockState state) {
        return Perception.isSolidSupport(state) && (state.getBlock() instanceof StairsBlock
            || state.getBlock() instanceof SlabBlock || state.isFullCube(EmptyBlockView.INSTANCE, BlockPos.ORIGIN));
    }

    // A swung door occupies 3/16 of the corridor. Steer through the middle
    // of the remaining opening, especially when approaching from a turn.
    static Vec3d crossing(BlockPos next, BlockState state) {
        var center = Vec3d.ofBottomCenter(next);
        if (!open(state)) return center;
        var panel = state.getCollisionShape(EmptyBlockView.INSTANCE, next).getBoundingBox().getCenter();
        return center.add((.5 - panel.x) * 3 / 13, 0, (.5 - panel.z) * 3 / 13);
    }

    static boolean panel(BlockState state) {
        return state != null && state.getBlock() instanceof DoorBlock;
    }

    static boolean open(BlockState state) {
        return panel(state) && state.get(DoorBlock.OPEN);
    }

    static boolean enters(Pathfinder.Step step) {
        return step.kind() == Pathfinder.MoveKind.DOOR || step.kind() == Pathfinder.MoveKind.OPEN_DOOR;
    }

    static boolean along(BlockState state, int dx, int dz) {
        return Math.abs(dx) + Math.abs(dz) == 1
            && state.get(DoorBlock.FACING).getAxis() == (dx == 0 ? Direction.Axis.Z : Direction.Axis.X);
    }

    private static boolean clear(BlockState state) {
        return Pathfinder.dry(state) && !state.isOf(Blocks.NETHER_PORTAL) && !state.isOf(Blocks.END_PORTAL);
    }

    static Action check(BlockPos from, BlockPos at, Function<BlockPos, BlockState> read, boolean mayOpen) {
        var low = read.apply(at);
        int dx = at.getX() - from.getX(), dz = at.getZ() - from.getZ();
        if (!panel(low) || from.getY() != at.getY() || !along(low, dx, dz)
                || low.get(DoorBlock.HALF) != DoubleBlockHalf.LOWER
                || low.with(DoorBlock.HALF, DoubleBlockHalf.UPPER) != read.apply(at.up())
                || !floor(read.apply(at.down()))) return Action.BLOCKED;
        var exit = at.add(dx, 0, dz);
        if (!floor(read.apply(exit.down())) || !clear(read.apply(exit))
                || !clear(read.apply(exit.up()))) return Action.BLOCKED;
        if (low.get(DoorBlock.OPEN)) return Action.CROSS;
        return mayOpen && low.isIn(BlockTags.WOODEN_DOORS) ? Action.OPEN : Action.BLOCKED;
    }

    static boolean safe(Pathfinder.Step step, Function<BlockPos, BlockState> sight, boolean ultrawarm) {
        var at = step.to();
        var exit = at.add(at.subtract(step.from()));
        // A solid panel would otherwise stop the spill check at the feet.
        // Test the space the player will occupy, including the way out.
        Function<BlockPos, BlockState> gap = p -> p.equals(at) || p.equals(at.up())
            ? Blocks.AIR.getDefaultState() : sight.apply(p);
        return LavaBreach.threat(at, gap, ultrawarm) == null
            && LavaBreach.threat(exit, gap, ultrawarm) == null;
    }

    // At an oblique approach a 0.6-wide body can catch on the hinge.
    // Correct laterally before the shoulder meets the plane of the wall.
    static Vec3d steer(Pathfinder.Step step, BlockState panel, Vec3d pos, Vec3d velocity) {
        var at = step.to();
        var gap = crossing(at, panel);
        int dx = at.getX() - step.from().getX(), dz = at.getZ() - step.from().getZ();
        double cross = (pos.x - gap.x) * dz - (pos.z - gap.z) * dx;
        double coast = cross + 1.8 * (velocity.x * dz - velocity.z * dx);
        double distance = (gap.x - pos.x) * dx + (gap.z - pos.z) * dz;
        if (distance >= .79 && Math.abs(coast) > .09)
            return gap.add(-dx * (distance - .03), 0, -dz * (distance - .03));
        return gap;
    }
}
