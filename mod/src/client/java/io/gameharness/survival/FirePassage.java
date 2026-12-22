package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** Transit beside a short patch of fire. Neither an attack stance nor
 * permission to cross a flame, jump the gap or remove the burning floor. */
final class FirePassage {
    private static final int LIMIT = 3;

    static boolean beside(BlockPos p, Function<BlockPos, BlockState> read) {
        for (var d : Direction.Type.HORIZONTAL) {
            if (FireContact.flame(read.apply(p.offset(d)))) return true;
        }
        return false;
    }

    private static boolean floor(BlockPos p, Function<BlockPos, BlockState> read) {
        var state = read.apply(p);
        return Perception.isSolidSupport(state) && (state.isOf(Blocks.SOUL_SAND)
            || state.isFullCube(EmptyBlockView.INSTANCE, p));
    }

    private static boolean tread(BlockPos p, Function<BlockPos, BlockState> read) {
        return floor(p.down(), read) && Pathfinder.dry(read.apply(p)) && Pathfinder.dry(read.apply(p.up()))
            && LavaBreach.threat(p, read, true) == null;
    }

    private static boolean shoulder(BlockPos at, Function<BlockPos, BlockState> read) {
        return floor(at, read) || tread(at, read);
    }

    /** Both ends must be usable and the same side must stay clear. The
     * opposite direction is checked too, so no pivot inside the patch. */
    static boolean valid(Pathfinder.Step step, Function<BlockPos, BlockState> read) {
        var from = step.from();
        var to = step.to();
        int dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
        if (from.getY() != to.getY() || Math.abs(dx) + Math.abs(dz) != 1
                || !tread(from, read) || !tread(to, read)) return false;
        var hot = beside(to, read) ? to : from;
        if (!beside(hot, read)) return step.kind() == Pathfinder.MoveKind.FIRE_LANE;
        int side = FireContact.flame(read.apply(hot.add(dz, 0, -dx))) ? 1 : -1;
        int length = 0;
        for (int sign : new int[]{1, -1}) {
            var p = sign > 0 ? hot : hot.add(-dx, 0, -dz);
            while (beside(p, read)) {
                var flame = p.add(dz * side, 0, -dx * side);
                if (++length > LIMIT || !tread(p, read) || !FireContact.flame(read.apply(flame))
                        || !floor(flame.down(), read) || !Pathfinder.dry(read.apply(flame.up()))
                        || !shoulder(p.add(-dz * side, 0, dx * side), read)) return false;
                p = p.add(sign * dx, 0, sign * dz);
            }
            if (!tread(p, read)) return false;
        }
        return true;
    }

    static boolean allows(Pathfinder.Step step, Perception sight, BlockPos start) {
        boolean entering = beside(step.to(), sight::getObserved);
        if (!entering && (step.from().equals(start) || !beside(step.from(), sight::getObserved))) {
            var p = step.to();
            return !Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ());
        }
        return step.kind() == Pathfinder.MoveKind.WALK && valid(step, sight::getObserved);
    }

    static Pathfinder.Plan guard(Pathfinder.Plan path, Perception sight) {
        List<Pathfinder.Step> marked = null;
        for (int i = 0; i < path.steps().size(); i++) {
            var step = path.steps().get(i);
            if (!beside(step.to(), sight::getObserved) && (i == 0 || !beside(step.from(), sight::getObserved)))
                continue;
            if (marked == null) marked = new ArrayList<>(path.steps());
            marked.set(i, new Pathfinder.Step(step.from(), step.to(), Pathfinder.MoveKind.FIRE_LANE,
                List.of(), List.of(), step.cost()));
        }
        return marked == null ? path : new Pathfinder.Plan(List.copyOf(marked), path.complete(), path.bestNode(),
            path.observedTravel());
    }

    // Correct only across the lane, never back toward an already passed
    // flame. A neutral tick lets lateral drift subside before release.
    static Vec3d steer(Pathfinder.Step step, Vec3d pos, Vec3d velocity, float yaw) {
        int dx = step.to().getX() - step.from().getX(), dz = step.to().getZ() - step.from().getZ();
        double cross = (pos.x - step.to().getX() - .5) * dz - (pos.z - step.to().getZ() - .5) * dx;
        double drift = velocity.x * dz - velocity.z * dx;
        if (Math.abs(MathHelper.wrapDegrees(yaw - RouteExecutor.landingYaw(step))) > 4) return pos;
        if (Math.abs(cross) > .09) return pos.add(-cross * dz, 0, cross * dx);
        if (Math.abs(drift) > .02) return pos;
        return RouteExecutor.landingStride(step, pos);
    }
}
