package io.gameharness.survival;

import java.util.HashMap;
import java.util.List;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.HuntPocket.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

final class HuntPocketTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos entry = new BlockPos(-8, 63, 27);
    private final HashMap<BlockPos, BlockState> seen = new HashMap<>();

    private void wall(Direction inward) {
        seen.clear();
        for (int i = 0; i <= 3; i++) for (int side = -1; side <= 1; side++) {
            var column = entry.offset(inward, i).offset(inward.rotateYClockwise(), side);
            for (int y = -1; y <= 2; y++)
                seen.put(column.up(y), (i > 0 || y < 0 ? Blocks.NETHERRACK : Blocks.AIR).getDefaultState());
        }
    }

    private HuntPocket start(Direction inward) {
        return HuntPocket.start(entry, Vec3d.ofBottomCenter(entry.offset(inward, -9)), seen::get, p -> true, 10);
    }

    private HuntPocket.Action next(HuntPocket pocket, BlockPos feet) {
        return pocket.next(feet, Vec3d.ofBottomCenter(feet), seen::get, p -> true);
    }

    @Test void turnBackToTheSightingOnlyFromAConfirmedLowRoom() {
        for (var inward : Direction.Type.HORIZONTAL) {
            wall(inward);
            var pocket = start(inward);
            assertNotNull(pocket);
            BlockPos feet = entry;
            for (int i = 0; i < 2; i++) {
                var cell = feet.offset(inward);
                for (var at : List.of(cell.up(), cell)) {
                    assertEquals(new HuntPocket.Action(CUT, at), next(pocket, feet));
                    assertEquals(CUT, next(pocket, feet).kind(), "a swing alone does not clear a cell");
                    seen.put(at, Blocks.AIR.getDefaultState());
                }
                assertEquals(new HuntPocket.Action(STEP, cell), next(pocket, feet));
                feet = cell;
            }
            assertEquals(CHECK, next(pocket, feet).kind());
            assertEquals(entry.offset(inward, -9), BlockPos.ofFloored(pocket.look()));
            pocket.checking(81);
            pocket.checking(102);
            assertFalse(pocket.current(107), "repeated inspection cannot keep a lost target alive");
            seen.put(entry.offset(inward), Blocks.LAVA.getDefaultState());
            assertNull(next(pocket, feet));
        }
    }

    @Test void refuseAnUnseenFloorFluidOrObstructionBeforeWalking() {
        var dir = Direction.WEST;
        var step = entry.west();
        for (var obstacle : List.of(Blocks.MAGMA_BLOCK, Blocks.LAVA, Blocks.AIR)) {
            wall(dir);
            seen.put(step.down(), obstacle.getDefaultState());
            assertNull(start(dir));
        }
        wall(dir);
        var pocket = start(dir);
        seen.put(step.up(), Blocks.AIR.getDefaultState());
        seen.put(step.west().up(), Blocks.LAVA.getDefaultState());
        assertNull(next(pocket, entry));
        wall(dir);
        seen.put(step.up(2), Blocks.GRAVEL.getDefaultState());
        assertNull(next(pocket, entry));
        wall(dir);
        seen.put(step, Blocks.CHEST.getDefaultState());
        assertNull(next(pocket, entry));
        wall(dir);
        seen.remove(step.down());
        assertNull(next(pocket, entry));
        wall(dir);
        assertNull(next(pocket, entry.north()));
        assertNull(HuntPocket.start(entry, Vec3d.ofBottomCenter(entry.east(8)), seen::get, p -> !step.equals(p), 0));
        assertNull(HuntPocket.start(entry, Vec3d.ofBottomCenter(entry.east(2)), seen::get, p -> true, 0));
        assertFalse(pocket.current(135));
    }
}
