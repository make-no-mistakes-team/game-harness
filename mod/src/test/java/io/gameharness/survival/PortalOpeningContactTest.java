package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.block.WallTorchBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.EmptyBlockView;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PortalOpeningContactTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static final PortalCaster.ShoreSite SITE =
        new PortalCaster.ShoreSite(new BlockPos(-2, 63, 0), Direction.EAST, Direction.SOUTH);
    private static final BlockPos TORCH = SITE.a1().up();

    @Test void aTorchOnTheThresholdCanBeWalkedPastButMustBeClearedBeforePouring() {
        var sight = new Perception(null, false);
        for (int x = -3; x <= 2; x++) for (int z = -2; z <= 1; z++) {
            var floor = new BlockPos(x, 63, z);
            sight.recordObserved(floor, Blocks.DEEPSLATE.getDefaultState(), false);
            for (int y = 1; y <= 3; y++) sight.recordObserved(floor.up(y), Blocks.AIR.getDefaultState(), false);
        }
        var probe = PortalCaster.observedProbe(sight);
        sight.recordObserved(TORCH, Blocks.TORCH.getDefaultState(), false);
        var work = PortalWorksite.basin(probe, SITE, null);
        assertNotNull(work);
        assertTrue(work.clear().contains(TORCH));
        assertFalse(probe.isPassableAir(TORCH));
        var walks = PortalWorksite.walks(probe, TORCH.west(), 4);
        assertTrue(walks.containsKey(TORCH));
        var search = new PortalOpening();
        var cut = search.next(probe, walks, work.clear(), true);
        assertNotNull(cut);
        assertEquals(TORCH, cut.target());
        assertTrue(cut.cut());
        assertNotEquals(TORCH, cut.stand());
        assertEquals(1, walks.get(TORCH).distance());
        assertNotNull(Motor.outlineAim(TORCH, Vec3d.ofBottomCenter(cut.stand()).add(0, 1.27, 0),
            sight.getObserved(TORCH), point -> true));
        sight.recordObserved(TORCH, Blocks.AIR.getDefaultState(), false);
        assertFalse(PortalWorksite.basin(probe, SITE, null).clear().contains(TORCH));
    }

    @Test void onlyAnActualFirstHitOnTheWitnessedOutlinePermitsAim() {
        for (var side : Direction.Type.HORIZONTAL) {
            var eye = Vec3d.ofCenter(TORCH).add(Vec3d.of(side.getVector()).multiply(1.3)).add(.04, .77, -.06);
            for (var state : List.of(Blocks.TORCH.getDefaultState(),
                    Blocks.WALL_TORCH.getDefaultState().with(WallTorchBlock.FACING, side))) {
                var outline = state.getOutlineShape(EmptyBlockView.INSTANCE, TORCH);
                Vec3d aim = Motor.outlineAim(TORCH, eye, state,
                    p -> outline.raycast(eye, p, TORCH) != null);
                assertNotNull(aim);
                assertEquals(TORCH, BlockPos.ofFloored(aim));
                assertTrue(outline.getBoundingBox().offset(TORCH).contains(aim));
                var behindWall = eye.add(Vec3d.of(side.getVector()).multiply(1.2));
                assertNull(Motor.outlineAim(TORCH, behindWall, state, p ->
                    VoxelShapes.fullCube().raycast(behindWall, p, TORCH.offset(side)) == null));
                assertNull(Motor.outlineAim(TORCH, eye.add(0, 5, 0), state, p -> true));
            }
            assertNull(Motor.outlineAim(TORCH, eye, null, p -> true));
            assertNull(Motor.outlineAim(TORCH, eye, Blocks.LAVA.getDefaultState(), p -> true));
            assertNull(Motor.outlineAim(TORCH, eye, Blocks.AIR.getDefaultState(), p -> true));
        }
    }

    @Test void floorInspectionUsesDistinctRaysAndCannotSpendAnotherMiningTimeout() {
        var opening = new PortalOpening();
        var floor = TORCH.down(2);
        var stand = TORCH.west();
        var view = new PortalOpening.Step(stand, floor, false);
        opening.begin(view, 100);
        assertFalse(opening.stalled(135, 0), "the walk to the view isn't a stationary pause");
        var rays = new java.util.HashSet<Vec3d>();
        while (!opening.inspected() && rays.size() < 5) {
            var point = PortalOpening.floorView(stand, floor, opening.views());
            assertEquals(floor, BlockPos.ofFloored(point));
            assertTrue(rays.add(point));
            opening.sample();
        }
        assertTrue(opening.inspected());
        assertEquals(3, rays.size());
        opening.finish(false);
        assertFalse(opening.available(view));
        var alternate = new PortalOpening.Step(TORCH.east(), floor, false);
        assertTrue(opening.available(alternate));
        opening.begin(alternate, 150);
        opening.finish(false);
        assertTrue(opening.available(new PortalOpening.Step(TORCH.north(), floor, false)),
            "two misses do not test a different face");
        opening.begin(new PortalOpening.Step(stand, TORCH, true), 160);
        opening.finish(true);
        assertTrue(opening.available(view), "an actual cut across the old ray permits another look");
    }

    @Test void productiveMiningMayTakeLongerThanATurnAndInterruptionDropsOnlyTheIntent() {
        var opening = new PortalOpening();
        var cut = new PortalOpening.Step(TORCH.west(), TORCH, true);
        opening.begin(cut, 0);
        for (int tick = 0; tick < 65; tick++) assertFalse(opening.stalled(tick, tick * .01f));
        assertTrue(opening.stalled(89, .64f), "unchanged damage must not keep the same attempt alive");
        opening.release();
        assertNull(opening.active());
        assertTrue(opening.available(cut));
        opening.begin(cut, 110);
        assertFalse(opening.stalled(110, 0));
        assertTrue(opening.stalled(134, 0));
        opening.finish(false);
        assertFalse(opening.available(cut));
    }

    @Test void afterRemovingACapItsUnseenFloorNeedsAnActualViewBeforePlacement() {
        var sight = new Perception(null, false);
        var floor = SITE.a1();
        for (int x = -3; x <= 2; x++) for (int z = -2; z <= 1; z++) {
            var p = new BlockPos(x, 63, z);
            if (!p.equals(floor)) sight.recordObserved(p, Blocks.STONE.getDefaultState(), false);
            for (int y = 1; y <= 3; y++) sight.recordObserved(p.up(y), Blocks.AIR.getDefaultState(), false);
        }
        var probe = PortalCaster.observedProbe(sight);
        var covered = new java.util.ArrayList<BlockPos>();
        var draft = PortalWorksite.basin(probe, SITE, covered);
        assertNotNull(draft);
        assertEquals(List.of(floor), covered);
        assertFalse(draft.fill().contains(floor));
        assertNull(PortalWorksite.basin(probe, SITE, null));
        var search = new PortalOpening();
        var walks = PortalWorksite.walks(probe, TORCH.west(), 5);
        var step = search.next(probe, walks, covered, false);
        assertNotNull(step);
        assertFalse(step.cut());
        sight.recordObserved(TORCH, Blocks.DEEPSLATE.getDefaultState(), false);
        assertNull(search.next(probe, walks, covered, false), "the first solid surface blocks the covered floor");
        sight.recordObserved(TORCH, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(floor, Blocks.STONE.getDefaultState(), false);
        assertNotNull(PortalWorksite.basin(probe, SITE, null));
        sight.recordObserved(floor, Blocks.LAVA.getDefaultState(), false);
        assertNull(PortalWorksite.basin(probe, SITE, new java.util.ArrayList<>()));
    }

    @Test void invalidatedWalksLeaveTheThirdTorchContactAvailable() {
        var sight = new Perception(null, false);
        var probe = PortalCaster.observedProbe(sight);
        sight.recordObserved(TORCH, Blocks.TORCH.getDefaultState(), false);
        sight.recordObserved(TORCH.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(TORCH.up(), Blocks.AIR.getDefaultState(), false);
        var search = new PortalOpening();
        for (var side : Direction.Type.HORIZONTAL) {
            var p = TORCH.offset(side);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
        }
        var from = TORCH.south();
        var walks = PortalWorksite.walks(probe, from, 4);
        var original = new PortalOpening.Step(from, TORCH, true);
        search.begin(original, 1);
        search.finish(false);
        var failed = new java.util.HashSet<BlockPos>();
        for (int tick = 2; tick <= 3; tick++) {
            var step = search.next(probe, walks, List.of(TORCH), true);
            assertNotNull(step);
            assertTrue(failed.add(step.stand()));
            search.begin(step, tick);
            search.walkFailed();
            assertTrue(search.available(step), "no ray was attempted during a failed walk");
        }
        var third = search.next(probe, walks, List.of(TORCH), true);
        assertNotNull(third);
        assertFalse(failed.contains(third.stand()));
        assertNotEquals(from, third.stand());
        var eye = Vec3d.ofBottomCenter(third.stand()).add(0, 1.27, 0);
        var shape = sight.getObserved(TORCH).getOutlineShape(EmptyBlockView.INSTANCE, TORCH);
        assertNotNull(Motor.outlineAim(TORCH, eye, sight.getObserved(TORCH),
            p -> shape.raycast(eye, p, TORCH) != null));
    }
}
