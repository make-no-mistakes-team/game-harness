package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class StridePassageTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final Perception sight = new Perception(null, false);
    private final BlockPos start = new BlockPos(-11, 64, -11);

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    @BeforeEach void land() {
        for (int x = -2; x <= 8; x++) for (int z = -3; z <= 3; z++) {
            var p = start.add(x, 0, z);
            see(p.down(), Blocks.SAND);
            for (int i = 0; i < 4; ++i) see(p.up(i), Blocks.AIR);
        }
    }

    @Test void afterLosingTheQuarryAFreeCentrePointDoesNotClearTheOutsideShoulder() {
        see(start.east(), Blocks.DARK_OAK_LOG);
        see(start.east().up(), Blocks.DARK_OAK_LOG);
        // A 40 degree turn misses the adjacent tree with the middle ray,
        // but the 0.6 wide body is still pinned against its west face.
        Vec3d feet = Vec3d.ofBottomCenter(start).add(.2, 0, .1);
        assertTrue(TaskRunner.isHeadingIntoWaterOrWall(sight, feet, null, Math.toRadians(40)));
        assertFalse(TaskRunner.isHeadingIntoWaterOrWall(sight, feet, null, Math.PI/2));
    }

    @Test void headHeightAloneCanBlockThePlayer() {
        see(start.east().up(), Blocks.BROWN_MUSHROOM_BLOCK);
        assertTrue(TaskRunner.isHeadingIntoWaterOrWall(sight, Vec3d.ofBottomCenter(start), null, 0));
        see(start.east().up(), Blocks.AIR);
        assertFalse(TaskRunner.isHeadingIntoWaterOrWall(sight, Vec3d.ofBottomCenter(start), null, 0));
    }

    @Test void aSingleStepNeedsBothClearCellsAndAFreeLaunch() {
        Vec3d feet = Vec3d.ofBottomCenter(start);
        see(start.east(), Blocks.GRASS_BLOCK);
        assertFalse(TaskRunner.isHeadingIntoWaterOrWall(sight, feet, null, 0));
        see(start.east().up(2), Blocks.STONE);
        assertTrue(TaskRunner.isHeadingIntoWaterOrWall(sight, feet, null, 0));
        see(start.east().up(2), Blocks.AIR);
        see(start.up(2), Blocks.STONE);
        assertTrue(TaskRunner.isHeadingIntoWaterOrWall(sight, feet, null, 0));
    }

    @Test void pursueThroughTheVisibleOpeningWithoutRestartingTheDetour() {
        Vec3d pos = Vec3d.ofBottomCenter(start), target = pos.add(6, 0, .6);
        for (boolean visible : new boolean[]{true, false})
            for (boolean onGround : new boolean[]{true, false})
                for (boolean detour : new boolean[]{true, false})
                    assertEquals(visible && onGround && !detour,
                        StridePassage.directPursuit(sight, pos, target, visible, onGround, false, detour));
        see(start.east(2), Blocks.OAK_LOG);
        see(start.east(2).up(), Blocks.OAK_LOG);
        assertFalse(StridePassage.directPursuit(sight, pos, target, true, true, false, false));
        var plan = new Pathfinder().search(sight, null, start, Pathfinder.Goal.near(start.east(6), 1.6),
            TerrainPassage.WALK);
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertTrue(plan.steps().stream().anyMatch(s -> s.to().getZ() != start.getZ()));
    }
}
