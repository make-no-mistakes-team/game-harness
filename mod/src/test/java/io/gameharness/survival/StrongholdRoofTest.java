package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class StrongholdRoofTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void inspectFromIndependentGroundAfterFollowingTheKnownPassage() {
        for (var side : Direction.Type.HORIZONTAL) {
            var sight = new Perception(null, false);
            sight.enterDimension(World.OVERWORLD);
            var origin = new BlockPos(10, 28, 19);
            for (int i = 0; i <= 5; i++) {
                var feet = origin.offset(side, i);
                sight.recordObserved(feet.down(), (i < 4 ? Blocks.STONE : Blocks.MOSSY_STONE_BRICKS).getDefaultState(), false);
                sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
                sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
            }
            var rim = origin.offset(side, 3);
            var hole = origin.offset(side, 4);
            var trail = new RoomTrail();
            assertTrue(StrongholdRoof.witnessed(sight, origin, 0));
            assertFalse(StrongholdRoof.witnessed(sight, origin, 8));
            var leg = trail.approach(origin, sight, p -> StrongholdRoof.candidate(p, sight, b -> true) != null);
            assertEquals(rim, leg.destination());
            assertEquals(hole, StrongholdRoof.candidate(rim, sight, p -> !p.equals(rim.down())));
            assertNull(StrongholdRoof.candidate(rim, sight, p -> false));
            sight.recordObserved(hole.up(), Blocks.IRON_DOOR.getDefaultState(), false);
            assertNull(StrongholdRoof.candidate(rim, sight, p -> true));
        }
    }

    @Test void noDropWithoutTheEntireColumnAndAReachableFloor() {
        var top = BlockPos.ORIGIN;
        var cells = new HashMap<BlockPos, BlockState>();
        for (int depth = 1; depth <= 7; depth++) {
            var floor = top.down(depth);
            cells.put(floor, Blocks.STONE_BRICKS.getDefaultState());
            assertEquals(depth >= 3 && depth <= 6 ? floor.up() : null, StrongholdRoof.floorBelow(top, cells::get));
            cells.put(floor, Blocks.AIR.getDefaultState());
        }
        cells.put(top.down(6), Blocks.STONE.getDefaultState());
        for (var bad : new net.minecraft.block.Block[]{Blocks.WATER, Blocks.LAVA, Blocks.END_PORTAL, Blocks.MAGMA_BLOCK}) {
            cells.put(top.down(2), bad.getDefaultState());
            assertNull(StrongholdRoof.floorBelow(top, cells::get));
        }
        cells.remove(top.down(2));
        assertNull(StrongholdRoof.floorBelow(top, cells::get));
    }
}
