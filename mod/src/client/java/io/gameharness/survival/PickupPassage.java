package io.gameharness.survival;

import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.item.Item;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A high lip above a witnessed item or a planned cut. Only clear the approach
 * column. A valuable drop does not justify mining the tread or a blind shaft. */
final class PickupPassage {
    private PickupPassage() {}

    static boolean adjacent(BlockPos feet, BlockPos pocket) {
        return feet.getY() == pocket.getY() + 2 && feet.getManhattanDistance(pocket.up(2)) == 1;
    }

    static boolean open(Perception sight, BlockPos pocket) {
        for (int dy = 1; dy <= 3; dy++) if (!Pathfinder.dry(sight.getObserved(pocket.up(dy)))) return false;
        return true;
    }

    static boolean exit(Perception sight, BlockPos pocket, Predicate<BlockPos> clear) {
        for (var side : Direction.Type.HORIZONTAL) {
            var stair = pocket.offset(side).up();
            if (ObsidianCut.landing(sight, stair) && Pathfinder.dry(sight.getObserved(stair)) && clear.test(stair)) return true;
        }
        return false;
    }

    // One ordinary stone/soil block between the player and a short drop. An
    // opening can reveal the side stair, so require the stair before stepping
    // or breaking the ore, but not before clearing the obstructing face.
    static BlockPos blocker(Perception sight, BlockPos feet, BlockPos pocket) {
        if (!adjacent(feet, pocket) || !Pathfinder.dry(sight.getObserved(pocket.up()))
                || sight.isNearKnownLava(pocket.getX(), pocket.getY(), pocket.getZ())) return null;
        BlockPos candidate = null;
        for (int dy = 3; dy >= 2; dy--) {
            BlockPos p = pocket.up(dy);
            var wall = sight.getObserved(p);
            if (Pathfinder.dry(wall)) continue;
            if (candidate != null || wall == null || !TaskRunner.disposableWall(wall)) return null;
            candidate = p;
        }
        return candidate;
    }

    static boolean stable(Perception sight, Function<BlockPos, BlockState> live, BlockPos wall) {
        if (!ObsidianCut.unchanged(sight, live, wall)) return false;
        var cap = live.apply(wall.up());
        if (cap == null || cap.getBlock() instanceof FallingBlock || cap.isOf(Blocks.POINTED_DRIPSTONE)
                || cap.hasBlockEntity() || Pathfinder.protectedBlock(cap)) return false;
        for (Direction side : Direction.values()) {
            var next = live.apply(wall.offset(side));
            if (next == null || !next.getFluidState().isEmpty() || Perception.isHazardBlock(next)) return false;
        }
        return true;
    }

    record Refusal(BlockPos from, int tick) {
        boolean holds(BlockPos feet, int now) {
            return now - tick < 160 && feet.getSquaredDistance(from) <= 1;
        }
    }

    /** Briefly remember a visible item when looking up to strike the lip. */
    record Sighting(int id, Item item, BlockPos at, int before, int tick) {
        boolean valid(int now, BlockPos feet, int stock) {
            return stock <= before && now >= tick && now - tick < 45 && adjacent(feet, at);
        }

        boolean matches(int currentId, Item current, BlockPos position) {
            return currentId == id && item == current && at.equals(position);
        }
    }
}
