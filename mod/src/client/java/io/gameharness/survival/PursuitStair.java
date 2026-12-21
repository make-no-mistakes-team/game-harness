package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.FallingBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A compact turning stair beside a witnessed pit. Replan each tread from the body observations. */
record PursuitStair(BlockPos lip, Direction out, Direction side, int floorY) {
    BlockPos tread(int depth) {
        BlockPos at = lip.down(depth);
        return switch (depth % 4) {
            case 1 -> at.offset(side);
            case 2 -> at.offset(side).offset(out.getOpposite());
            case 3 -> at.offset(out.getOpposite());
            default -> at;
        };
    }

    Pathfinder.Plan next(Perception sight, ClientPlayerEntity player, BlockPos feet, int safeDrop) {
        int depth = lip.getY() - feet.getY();
        if (depth < 0 || !feet.equals(tread(depth)) || feet.getY() <= floorY) return null;
        // Leave the shaft from the same column we inspected. Let ordinary walking take over.
        if (depth % 4 == 0 && feet.getY() - floorY <= safeDrop) return null;
        var step = tread(depth + 1);
        var floor = sight.getObserved(step.down());
        if (floor != null && !Perception.isSolidSupport(floor)) return null;
        var cuts = new ArrayList<BlockPos>();
        for (int dy = 2; dy >= 0; dy--) {
            BlockPos pos = step.up(dy);
            var state = sight.getObserved(pos);
            if (state == null || !state.getFluidState().isEmpty() || Perception.isHazardBlock(state)
                    || sight.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())
                    || sight.isNearKnownFluidAboveOrSide(pos.getX(), pos.getY(), pos.getZ())) return null;
            if (Pathfinder.dry(state)) {
                if (dy == 0 && floor == null) return null;
                continue;
            }
            if (state.getBlock() instanceof FallingBlock || Pathfinder.protectedBlock(state)
                    || !Pathfinder.travelObstacle(state, player)) return null;
            cuts.add(pos);
        }
        // Observed travel checks the actual support before the first swing and again before moving.
        var move = new Pathfinder.Step(feet, step, Pathfinder.MoveKind.STAIR_DOWN, cuts, List.of(), 8);
        return new Pathfinder.Plan(List.of(move), true, step, true);
    }
}
