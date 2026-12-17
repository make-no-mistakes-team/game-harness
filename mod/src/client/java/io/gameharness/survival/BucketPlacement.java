package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A pour order can name a support or the destination. Never let a transient crosshair face choose the cell. */
final class BucketPlacement {
    private static final Direction[] FACES = {Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, Direction.DOWN};

    static boolean accepts(Item bucket, BlockState cell) {
        // A water bucket can promote a flowing sheet to a source. This does not make it scoopable.
        return cell != null && cell.isReplaceable() && !Perception.isHazardBlock(cell)
            && (cell.getFluidState().isEmpty() || bucket == Items.WATER_BUCKET
                && cell.isOf(Blocks.WATER) && !cell.getFluidState().isStill());
    }

    static Motor.PlacementHit find(Perception sight, Item bucket, BlockPos requested,
                                   Function<BlockPos, Motor.PlacementHit> ray) {
        var state = sight.getObserved(requested);
        if (accepts(bucket, state)) return face(sight, requested, ray);
        if (!Perception.isSolidSupport(state)) return null;
        for (Direction side : FACES) {
            var cell = requested.offset(side);
            if (!accepts(bucket, sight.getObserved(cell))) continue;
            var hit = face(sight, cell, ray);
            if (hit != null && hit.support().equals(requested)) return hit;
        }
        return null;
    }

    private static Motor.PlacementHit face(Perception sight, BlockPos cell, Function<BlockPos, Motor.PlacementHit> ray) {
        var hit = ray.apply(cell);
        return hit != null && hit.support().offset(hit.face()).equals(cell)
            && Perception.isSolidSupport(sight.getObserved(hit.support())) ? hit : null;
    }
}
