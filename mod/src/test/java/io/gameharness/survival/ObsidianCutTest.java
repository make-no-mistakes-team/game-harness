package io.gameharness.survival;

import static io.gameharness.survival.ObsidianCut.Protection.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class ObsidianCutTest {
    private static final BlockPos CUT = BlockPos.ORIGIN;
    private final Perception sight = new Perception(null, false);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos feet, boolean wet) {
        sight.recordObserved(feet.down(), Blocks.OBSIDIAN.getDefaultState(), false);
        sight.recordObserved(feet, wet ? Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4)
            : Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
    }

    @Test void protectAnUnknownLakeFloorBeforeBreakingButNeverOpenASideInlet() {
        tread(CUT.up(), false);
        for (var side : Direction.Type.HORIZONTAL) tread(CUT.offset(side).up(), true);
        sight.recordObserved(CUT.east(3), Blocks.LAVA.getDefaultState(), false);
        assertEquals(POUR, ObsidianCut.protection(sight, CUT));
        sight.recordObserved(CUT.down(), Blocks.LAVA.getDefaultState(), false);
        assertEquals(POUR, ObsidianCut.protection(sight, CUT));
        tread(CUT.up(), true);
        assertEquals(CUT_READY, ObsidianCut.protection(sight, CUT));
        sight.recordObserved(CUT.north(), Blocks.LAVA.getDefaultState(), false);
        assertEquals(UNSAFE, ObsidianCut.protection(sight, CUT));
        sight.recordObserved(CUT.north(), Blocks.OBSIDIAN.getDefaultState(), false);
        sight.recordObserved(CUT.down(), Blocks.AIR.getDefaultState(), false);
        assertEquals(UNSAFE, ObsidianCut.protection(sight, CUT));
        sight.recordObserved(CUT.down(), Blocks.STONE.getDefaultState(), false);
        tread(CUT.up(), false);
        assertEquals(CUT_READY, ObsidianCut.protection(sight, CUT));
    }

    @Test void aFlowingSheetIsNotProofOfContainmentAtALakeOutlet() {
        tread(CUT.up(), true);
        for (var side : Direction.Type.HORIZONTAL) {
            if (side != Direction.NORTH) tread(CUT.offset(side).up(), true);
        }
        assertEquals(INSPECT, ObsidianCut.protection(sight, CUT));
        assertEquals(CUT.north(), ObsidianCut.inspectionCell(sight, CUT));
        sight.recordObserved(CUT.north(), Blocks.WATER.getDefaultState(), false);
        assertEquals(UNSAFE, ObsidianCut.protection(sight, CUT));
        tread(CUT.north().up(), true);
        assertEquals(CUT_READY, ObsidianCut.protection(sight, CUT));
    }

    @Test void approachADistantSightingInObservedSegmentsInsteadOfDemandingALocalFace() {
        var start = CUT.west(51);
        tread(CUT.up(), true);
        for (int i = 0; i <= 4; i++) tread(start.east(i), false);
        var goal = ObsidianCut.approach(sight, new MiningFace.Pursuit(), start, CUT, false);
        var plan = new Pathfinder().search(sight, null, start, goal, Pathfinder.Options.travel(0, false));
        assertTrue(plan.complete());
        assertEquals(start.east(3), plan.bestNode());
        assertFalse(ObsidianCut.stance(sight, CUT, plan.bestNode(), false, false));
    }

    @Test void useARealPillarToKeepTheOnlyDryStanceAboveThePour() {
        var start = CUT.west(2).up();
        tread(CUT.up(), false);
        tread(CUT.west().up(), false);
        tread(start, false);
        sight.recordObserved(start.up(2), Blocks.AIR.getDefaultState(), false);
        var goal = ObsidianCut.approach(sight, new MiningFace.Pursuit(), start, CUT, true);
        var path = new Pathfinder();
        assertFalse(path.search(sight, null, start, goal, Pathfinder.Options.access(0)).complete());
        var plan = path.search(sight, null, start, goal, Pathfinder.Options.access(1));
        assertTrue(plan.complete());
        assertEquals(start.up(), plan.bestNode());
        assertEquals(Pathfinder.MoveKind.PILLAR, plan.steps().getFirst().kind());
    }

    @Test void aDryRimNeedsAnActualPickupStepAndAProjectedPillarIsNotFooting() {
        var rim = CUT.west(2).up();
        var contact = CUT.west().up();
        tread(CUT.up(), true);
        tread(rim, false);
        assertFalse(ObsidianCut.stance(sight, CUT, rim, false, false));
        tread(contact, true);
        assertTrue(ObsidianCut.stance(sight, CUT, rim, false, false));
        assertFalse(ObsidianCut.stance(sight, CUT, contact, false, false));
        assertFalse(ObsidianCut.stance(sight, CUT, rim, true, false));
        sight.recordObserved(rim.up(2), Blocks.AIR.getDefaultState(), false);
        assertTrue(ObsidianCut.stance(sight, CUT, rim.up(), true, true));
        assertFalse(ObsidianCut.stance(sight, CUT, rim.up(), true, false));
        assertFalse(ObsidianCut.stance(sight, CUT, CUT.up(), false, true));
        sight.recordObserved(contact.down(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(ObsidianCut.stance(sight, CUT, rim, false, false));
    }

    @Test void followTheFloatingDropWithoutSteppingIntoTheUnseenOpeningOrADeepChannel() {
        var feet = CUT.west(2).up();
        var contact = CUT.west().up();
        tread(feet, false);
        tread(contact, true);
        sight.recordObserved(CUT, Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(CUT.up(), Blocks.WATER.getDefaultState(), false);
        var aim = Vec3d.ofCenter(CUT.up());
        assertEquals(contact, ObsidianCut.pickupStep(sight, feet, aim));
        assertEquals(contact, ObsidianCut.pickupStep(sight, contact, aim));
        sight.recordObserved(contact.up(), Blocks.WATER.getDefaultState(), false);
        assertEquals(feet, ObsidianCut.pickupStep(sight, feet, aim));
        tread(contact, true);
        sight.recordObserved(contact.north().down(), Blocks.LAVA.getDefaultState(), false);
        sight.recordObserved(contact.north(), Blocks.AIR.getDefaultState(), false);
        assertEquals(feet, ObsidianCut.pickupStep(sight, feet, aim));
    }

    @Test void aConfirmedCutCannotStartAnotherUntilItsOwnInventoryGain() {
        var work = new ObsidianCut();
        work.begin(CUT, Items.OBSIDIAN, 2, 5);
        work.confirm(CUT.east(), 5);
        assertFalse(work.pending());
        work.confirm(CUT, 15);
        assertTrue(work.pending());
        assertTrue(work.committed(32));
        assertFalse(work.collected(2));
        work.observe(Items.CRYING_OBSIDIAN, 9, Vec3d.ofCenter(CUT.up()));
        assertEquals(Vec3d.ofCenter(CUT), work.aim());
        var drift = Vec3d.ofCenter(CUT.east().up());
        work.observe(Items.OBSIDIAN, 7, drift);
        assertEquals(drift, work.aim());
        assertFalse(work.committed(200));
        assertFalse(work.collected(2));
        assertTrue(work.collected(3));
        work.clear();
        assertFalse(work.pending());
    }

    @Test void retreatPreservesAnUnpaidCutButALatePickupOrANewLifeCanReleaseIt() {
        var work = new ObsidianCut();
        work.begin(CUT, Items.OBSIDIAN, 3, 10);
        work.confirm(CUT, 9);
        assertFalse(work.pending());
        work.confirm(CUT, 12);
        assertFalse(work.committed(120));
        work.endTask(3, 120);
        assertTrue(work.missedNearby(CUT.east(2), Items.OBSIDIAN, 3, 130));
        assertFalse(work.missedNearby(CUT.east(8), Items.OBSIDIAN, 3, 130));
        assertFalse(work.missedNearby(CUT, Items.OBSIDIAN, 4, 150));
        work.begin(CUT, Items.OBSIDIAN, 4, 160);
        work.confirm(CUT, 170);
        work.endTask(4, 200);
        work.reset();
        assertFalse(work.missedNearby(CUT, Items.OBSIDIAN, 0, 201));
    }

    @Test void aPourCanNameTheRimOrTheFlowOverItButNotLavaOrAnUnseenFace() {
        var cell = CUT.up();
        var hit = new Motor.PlacementHit(CUT, Direction.UP, Vec3d.ofBottomCenter(cell));
        assertNull(BucketPlacement.find(sight, Items.WATER_BUCKET, cell, p -> hit));
        tread(cell, true);
        assertEquals(hit, BucketPlacement.find(sight, Items.WATER_BUCKET, CUT, p -> hit));
        assertEquals(hit, BucketPlacement.find(sight, Items.WATER_BUCKET, cell, p -> hit));
        assertNull(BucketPlacement.find(sight, Items.LAVA_BUCKET, cell, p -> hit));
        assertNull(BucketPlacement.find(sight, Items.WATER_BUCKET, cell,
            p -> new Motor.PlacementHit(CUT.east(), Direction.UP, hit.point())));
        sight.recordObserved(cell, Blocks.LAVA.getDefaultState(), false);
        assertNull(BucketPlacement.find(sight, Items.WATER_BUCKET, cell, p -> hit));
        sight.recordObserved(cell, Blocks.WATER.getDefaultState(), false);
        assertNull(BucketPlacement.find(sight, Items.WATER_BUCKET, cell, p -> hit));
        tread(cell, false);
        assertEquals(hit, BucketPlacement.find(sight, Items.WATER_BUCKET, cell, p -> hit));
    }
}
