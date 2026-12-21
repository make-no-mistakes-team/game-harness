package io.gameharness.survival;

import static io.gameharness.survival.ObsidianCut.Protection.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class ObsidianCutTest {
    private static final BlockPos CUT = BlockPos.ORIGIN;
    private final Perception sight = new Perception(null, false);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static void see(ObsidianCut work, Item drop, int id, Vec3d at, int tick) {
        work.observe(drop, id, at, Box.of(at.add(0, .125, 0), .25, .25, .25), tick);
    }

    private void tread(BlockPos feet, boolean wet) {
        sight.recordObserved(feet.down(), Blocks.OBSIDIAN.getDefaultState(), false);
        sight.recordObserved(feet, wet ? Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4)
            : Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
    }

    private void sheet() {
        tread(CUT.up(), true);
        for (var side : Direction.Type.HORIZONTAL) tread(CUT.offset(side).up(), true);
        sight.recordObserved(CUT.down(), Blocks.LAVA.getDefaultState(), false);
    }

    @Test void recoverOnlyTheSourcePouredForThisSheetAfterChoosingAnAdjacentCut() {
        assertTrue(ObsidianCut.sameCover(CUT, CUT.up().west(), true));
        assertFalse(ObsidianCut.sameCover(CUT, CUT.up().west(), false));
        assertFalse(ObsidianCut.sameCover(CUT, CUT.up().west(3), true));
        assertFalse(ObsidianCut.sameCover(CUT, CUT.up(2), true));
        assertFalse(ObsidianCut.sameCover(CUT, null, true));
    }

    @Test void liftTheCoolingWaterBeforeWadingOnlyAfterSeeingASealedFloor() {
        sheet();
        sight.recordObserved(CUT, Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 8), false);
        assertFalse(ObsidianCut.sealedCut(sight, CUT, sight::getObserved));
        sight.recordObserved(CUT.down(), Blocks.OBSIDIAN.getDefaultState(), false);
        assertTrue(ObsidianCut.sealedCut(sight, CUT, sight::getObserved));
        for (var p : java.util.List.of(CUT.east(), CUT.north(), CUT.west(), CUT.south(), CUT.down()))
            assertFalse(ObsidianCut.sealedCut(sight, CUT, cell -> p.equals(cell)
                ? Blocks.LAVA.getDefaultState() : sight.getObserved(cell)));
        sight.recordObserved(CUT.east(), Blocks.AIR.getDefaultState(), false);
        assertFalse(ObsidianCut.sealedCut(sight, CUT, sight::getObserved));
    }

    @Test void approachAcrossTheSheetNeedsLivingSupportAndAnIndependentDryReturn() {
        sheet();
        var ledge = CUT.west(3).up();
        var wet = CUT.west(2).up();
        var feet = CUT.west().up();
        assertFalse(ObsidianCut.wetStance(sight, CUT, feet, p -> true));
        tread(ledge, false);
        tread(wet, true);
        assertEquals(wet, ObsidianCut.sheetStep(sight, ledge, CUT, false, p -> true));
        assertEquals(feet, ObsidianCut.sheetStep(sight, wet, CUT, false, p -> true));
        assertEquals(wet, ObsidianCut.sheetStep(sight, feet, CUT, true, p -> true));
        assertTrue(ObsidianCut.wetStance(sight, CUT, feet, p -> true));
        assertFalse(ObsidianCut.wetStance(sight, CUT, feet, p -> !p.equals(wet)));
        assertFalse(ObsidianCut.wetStance(sight, CUT, CUT.up(), p -> true));
        sight.recordObserved(wet.up(), Blocks.WATER.getDefaultState(), false);
        assertFalse(ObsidianCut.wetStance(sight, CUT, feet, p -> true));
        tread(wet, true);
        sight.recordObserved(wet.down(), Blocks.LAVA.getDefaultState(), false);
        assertNull(ObsidianCut.sheetStep(sight, ledge, CUT, false, p -> true));
        assertFalse(ObsidianCut.wetStance(sight, CUT, feet, p -> true));
    }

    @Test void aRaisedBankCanOfferAnExitOnlyWithHeadroomAndARealLanding() {
        sheet();
        var feet = CUT.west().up();
        var shelf = feet.west().up();
        tread(shelf, false);
        assertNull(ObsidianCut.sheetStep(sight, feet, CUT, true, p -> true));
        sight.recordObserved(feet.up(2), Blocks.AIR.getDefaultState(), false);
        assertEquals(shelf, ObsidianCut.sheetStep(sight, feet, CUT, true, p -> true));
        assertNull(ObsidianCut.sheetStep(sight, feet, CUT, true, p -> !p.equals(shelf)));
    }

    @Test void aTwoHighPickupNeedsObservedClearanceOnApproachAndAnExitAfterTheCut() {
        var feet = CUT.south().up(2);
        var side = feet.west().down();
        tread(feet, false);
        tread(side, false);
        tread(CUT.up(), false);
        assertFalse(ObsidianCut.stance(sight, CUT, feet, false, false));
        sight.recordObserved(side.up(2), Blocks.AIR.getDefaultState(), false);
        assertTrue(ObsidianCut.stance(sight, CUT, feet, false, false));
        assertEquals(side, ObsidianCut.pickupStep(sight, feet, Vec3d.ofCenter(CUT)));
        sight.recordObserved(CUT, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(CUT.up(3), Blocks.AIR.getDefaultState(), false);
        assertFalse(ObsidianCut.canDescendToCut(sight, feet, CUT, p -> true, p -> true));
        sight.recordObserved(CUT.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        assertFalse(ObsidianCut.canDescendToCut(sight, feet, CUT, p -> true, p -> true));
        var exit = CUT.west().up();
        tread(exit, false);
        assertTrue(ObsidianCut.canDescendToCut(sight, feet, CUT, p -> true, p -> true));
        assertFalse(ObsidianCut.canDescendToCut(sight, feet, CUT, p -> !p.equals(exit), p -> true));
        assertFalse(ObsidianCut.canDescendToCut(sight, feet, CUT, p -> true, p -> !p.equals(CUT.up(3))));
        sight.recordObserved(CUT.down(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(ObsidianCut.canDescendToCut(sight, feet, CUT, p -> true, p -> true));
    }

    @Test void aOneBlockPocketCanBeEnteredFromItsOwnDryExitEvenWithFeetAlreadyOverTheLip() {
        var rim = CUT.south().up();
        tread(rim, false);
        tread(CUT, false);
        assertFalse(ObsidianCut.canDescendToCut(sight, rim, CUT, p -> true, p -> true));
        sight.recordObserved(CUT.up(2), Blocks.AIR.getDefaultState(), false);
        assertTrue(ObsidianCut.canDescendToCut(sight, rim, CUT, p -> true, p -> true));
        assertTrue(ObsidianCut.canDescendToCut(sight, CUT.up(), CUT, p -> true, p -> true));
        assertFalse(ObsidianCut.canDescendToCut(sight, CUT.up(), CUT, p -> !p.equals(rim), p -> true));
        assertFalse(ObsidianCut.canDescendToCut(sight, rim, CUT, p -> true, p -> !p.equals(CUT.up(2))));
        assertFalse(ObsidianCut.canDescendToCut(sight, rim.south(), CUT, p -> true, p -> true));
        assertFalse(ObsidianCut.canDescendToCut(sight, rim, CUT, p -> !p.equals(CUT), p -> true));
        sight.recordObserved(CUT.down(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(ObsidianCut.canDescendToCut(sight, rim, CUT, p -> true, p -> true));
    }

    @Test void aLostSealFallingWaterOrProjectedDriftCancelsTheHold() {
        sheet();
        var feet = CUT.west().up();
        tread(feet.west(), false);
        assertTrue(ObsidianCut.liveCover(sight, sight::getObserved, CUT));
        assertFalse(ObsidianCut.liveCover(sight,
            p -> p.equals(CUT.up()) ? Blocks.AIR.getDefaultState() : sight.getObserved(p), CUT));
        assertFalse(ObsidianCut.liveCover(sight,
            p -> p.equals(CUT.east()) ? Blocks.LAVA.getDefaultState() : sight.getObserved(p), CUT));
        var center = Vec3d.ofBottomCenter(feet);
        assertTrue(ObsidianCut.balanced(feet, center, Vec3d.ZERO));
        assertFalse(ObsidianCut.balanced(feet, center.add(.15, 0, 0), new Vec3d(.05, 0, 0)));
        assertFalse(ObsidianCut.balanced(feet, center, new Vec3d(0, 0, .15)));
        sight.recordObserved(feet, Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 8), false);
        assertFalse(ObsidianCut.wetStance(sight, CUT, feet, p -> true));
    }

    @Test void aPreviousWaterFilledCutNeedsWitnessedFloorsAndClosedOuterWalls() {
        sheet();
        var hole = CUT.north();
        sight.recordObserved(hole, Blocks.WATER.getDefaultState(), false);
        assertEquals(UNSAFE, ObsidianCut.protection(sight, CUT));
        sight.recordObserved(CUT.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(hole.down(), Blocks.OBSIDIAN.getDefaultState(), false);
        assertEquals(UNSAFE, ObsidianCut.protection(sight, CUT));
        for (var p : java.util.List.of(hole.west(), hole.east(), hole.north()))
            sight.recordObserved(p, Blocks.STONE.getDefaultState(), false);
        assertEquals(CUT_READY, ObsidianCut.protection(sight, CUT));
        assertFalse(ObsidianCut.liveCover(sight,
            p -> p.equals(hole.down()) ? Blocks.AIR.getDefaultState() : sight.getObserved(p), CUT));
        sight.recordObserved(hole.north(), Blocks.WATER.getDefaultState(), false);
        assertEquals(UNSAFE, ObsidianCut.protection(sight, CUT));
    }

    @Test void repeatedOrdersDoNotReopenTheSameFailedLedgeUntilTheApproachOrCoverChanges() {
        var cut = new ObsidianCut();
        var lip = CUT.south(7).up();
        cut.reject(CUT, lip, POUR, 120);
        cut.endTask(0, 121);
        assertTrue(cut.exhausted(CUT, lip, POUR, 200));
        assertTrue(cut.exhausted(CUT.west(), lip.east(), POUR, 300));
        assertFalse(cut.exhausted(CUT, lip, CUT_READY, 300));
        assertFalse(cut.exhausted(CUT, lip.west(5), POUR, 300));
        cut.reset();
        assertFalse(cut.exhausted(CUT, lip, POUR, 301));
    }

    @Test void approachAtSevenBlocksCanAdvanceToAnotherLedgeWithoutTouchingTheFrame() {
        var from = CUT.south(7).up();
        var frame = from.north().up();
        for (int i = 0; i <= 4; i++) tread(from.north(i), false);
        var goal = ObsidianCut.bounded(ObsidianCut.approach(sight, new MiningFace.Pursuit(), from, CUT, false),
            from, CUT, frame::equals);
        var path = new Pathfinder();
        var plan = path.search(sight, null, from, goal, Pathfinder.Options.access(0));
        assertTrue(plan.complete());
        assertTrue(plan.bestNode().getSquaredDistance(CUT) < from.getSquaredDistance(CUT));
        assertFalse(goal.acceptsPartial(from.getX(), from.getY(), from.getZ() + 1));
        sight.recordObserved(frame, Blocks.DIRT.getDefaultState(), false);
        assertTrue(path.search(sight, null, from, goal, Pathfinder.Options.access(0)).isEmpty());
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
        sight.recordObserved(CUT.west().up(3), Blocks.AIR.getDefaultState(), false);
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
        sight.recordObserved(contact.up(2), Blocks.AIR.getDefaultState(), false);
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
        see(work, Items.CRYING_OBSIDIAN, 9, Vec3d.ofCenter(CUT.up()), 32);
        assertEquals(Vec3d.ofCenter(CUT), work.aim());
        var drift = Vec3d.ofCenter(CUT.east().up());
        see(work, Items.OBSIDIAN, 7, drift, 32);
        assertEquals(drift, work.aim());
        assertFalse(work.committed(200));
        assertFalse(work.collected(2));
        assertTrue(work.collected(3));
        work.clear();
        assertFalse(work.pending());
    }

    @Test void trackAnIdentifiedDropAcrossAWaterEscapeWithoutFollowingADifferentStack() {
        var cut = new ObsidianCut();
        cut.begin(CUT, Items.OBSIDIAN, 0, 5);
        cut.confirm(CUT, 10);
        assertTrue(cut.stillInCut());
        var rim = Vec3d.ofCenter(CUT.up());
        var shore = rim.add(7, 0, 0);
        see(cut, Items.OBSIDIAN, 7, shore, 11);
        assertEquals(Vec3d.ofCenter(CUT), cut.aim(), "an unrelated item on shore cannot establish the claim");
        see(cut, Items.OBSIDIAN, 9, rim, 12);
        see(cut, Items.OBSIDIAN, 9, shore, 22);
        assertEquals(shore, cut.aim(), "the same item can drift past the original contact radius");
        assertFalse(cut.stillInCut(), "do not open the original pocket for a floating drop");
        see(cut, Items.OBSIDIAN, 7, shore.add(1, 0, 0), 23);
        see(cut, Items.OBSIDIAN, 9, shore.add(9, 0, 0), 24);
        assertEquals(shore, cut.aim());
        assertFalse(cut.collected(0));
        assertTrue(cut.collected(1));
        assertFalse(cut.committed(200));
    }

    @Test void onlyAConfirmedWaterPickupAllowsOneBoundedRunoffPeriod() {
        var cut = new ObsidianCut();
        cut.begin(CUT, Items.OBSIDIAN, 0, 10);
        cut.confirm(CUT, 15);
        var flow = Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4);
        assertFalse(cut.draining(20, flow));
        assertFalse(cut.committed(106));
        cut.reclaimed(25);
        assertTrue(cut.draining(30, flow));
        assertFalse(cut.draining(31, Blocks.AIR.getDefaultState()));
        cut.reclaimed(60);
        assertFalse(cut.draining(66, flow));
        assertTrue(cut.committed(106));
        assertFalse(cut.committed(146));
        cut.clear();
        assertFalse(cut.draining(35, flow));
    }

    private BlockPos follow(ObsidianCut cut, BlockPos feet, int tick, int have,
                            boolean ashore, BlockPos changed) {
        var pos = Vec3d.ofBottomCenter(feet);
        var body = Box.of(pos.add(0, .9, 0), .6, 1.8, .6);
        java.util.function.Predicate<BlockPos> current = p -> ObsidianCut.unchanged(sight,
            q -> q.equals(changed) ? Blocks.LAVA.getDefaultState() : sight.getObserved(q), p);
        return cut.followDrift(sight, pos, body, tick, have, ashore,
            p -> current.test(p) && current.test(p.down()) && current.test(p.up()), current);
    }

    @Test void aDropSweptEightBlocksDuringShoreEscapeCanBePaidAfterASidewaysDetour() {
        var work = new ObsidianCut();
        work.begin(CUT, Items.OBSIDIAN, 2, 5);
        work.confirm(CUT, 10);
        var rim = CUT.west().up();
        tread(rim, false);
        var lip = rim.north(2);
        var waterline = lip.north().down();
        ShoreExit.Probe beach = p -> p.getY() > CUT.getY() ? ShoreExit.Cell.OPEN
            : p.getZ() >= lip.getZ() ? ShoreExit.Cell.SOLID : ShoreExit.Cell.WATER;
        var escape = new ShoreExit();
        var wet = Vec3d.ofCenter(waterline);
        assertEquals(lip, escape.tick(wet, true, false, 11, Math.PI / 2, beach).target());
        var floating = Vec3d.ofCenter(CUT.up());
        for (int i = 0; i <= 8; i++) {
            see(work, Items.OBSIDIAN, 8, floating.add(i, 0, 0), 11 + i);
            assertTrue(escape.active());
            assertNull(follow(work, rim, 11 + i, 2, !escape.active(), null));
        }
        escape.tick(Vec3d.ofBottomCenter(lip), false, true, 20, 0, beach);
        escape.tick(Vec3d.ofBottomCenter(lip.south()), false, true, 21, 0, beach);
        escape.tick(Vec3d.ofBottomCenter(rim), false, true, 22, 0, beach);
        assertFalse(escape.active());
        assertFalse(work.stillInCut());
        work.reclaimed(23);
        var drop = Vec3d.ofBottomCenter(CUT.east(8).up());
        var gap = rim.south().east(3);
        for (int i = 0; i <= 8; i++) tread(rim.south().east(i), i == 3);
        sight.recordObserved(CUT, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(CUT.up(), Blocks.WATER.getDefaultState(), false);
        for (int tick = 24; tick <= 65; tick++) {
            see(work, Items.OBSIDIAN, 8, drop, tick);
            see(work, Items.OBSIDIAN, 9, floating, tick);
            assertNull(follow(work, rim, tick, 2, true, null), "elapsed time does not dry a channel");
            assertEquals(drop, work.aim());
        }
        sight.recordObserved(gap, Blocks.AIR.getDefaultState(), false);
        assertEquals(rim, ObsidianCut.pickupStep(sight, rim, drop), "a strictly closer step stalls here");
        var here = rim;
        for (int i = 0; i <= 8; i++) {
            int tick = 66 + 5 * i;
            see(work, Items.OBSIDIAN, 8, drop, tick);
            var next = follow(work, here, tick, 2, true, null);
            assertEquals(rim.south().east(i), next);
            assertTrue(Pathfinder.dry(sight.getObserved(next)));
            assertFalse(work.collected(2));
            here = next;
        }
        assertEquals(here, follow(work, here, 110, 2, true, null));
        assertTrue(work.collected(3));
        assertNull(follow(work, here, 111, 3, true, null));
        work.endTask(3, 112);
        assertFalse(work.missedNearby(CUT, Items.OBSIDIAN, 3, 113));
    }

    @Test void aChangedTreadOrOldSightingStopsTheWalkAndCannotResetTheDeadline() {
        var work = new ObsidianCut();
        work.begin(CUT, Items.CRYING_OBSIDIAN, 0, 1);
        work.confirm(CUT, 2);
        var rim = CUT.north().up();
        for (int i = 0; i < 6; i++) tread(rim.east(i), false);
        see(work, Items.CRYING_OBSIDIAN, 7, Vec3d.ofCenter(CUT.up()), 3);
        var drop = Vec3d.ofBottomCenter(rim.east(5));
        see(work, Items.CRYING_OBSIDIAN, 7, drop, 10);
        assertEquals(rim.east(), follow(work, rim, 11, 0, true, null));
        var first = rim.east();
        assertNull(follow(work, first, 12, 0, true, first.east().down()));
        assertNull(follow(work, first, 13, 0, true, first.east().up()));
        sight.recordObserved(first.east().north(), Blocks.LAVA.getDefaultState(), false);
        assertNull(follow(work, first, 14, 0, true, null));
        sight.recordObserved(first.east().north(), Blocks.STONE.getDefaultState(), false);
        assertEquals(first.east(), follow(work, first, 15, 0, true, null));
        see(work, Items.OBSIDIAN, 7, drop, 30);
        see(work, Items.CRYING_OBSIDIAN, 8, drop, 31);
        assertNull(follow(work, first, 32, 0, true, null));
        for (int tick = 33; tick < 105; tick++) {
            work.confirm(CUT, tick);
            if (tick == 93) work.reclaimed(tick);
            see(work, Items.CRYING_OBSIDIAN, 7, drop, tick);
            if (tick <= 92) assertEquals(first.east(), follow(work, first, tick, 0, true, null));
            else assertNull(follow(work, first, tick, 0, true, null));
        }
        work.endTask(0, 106);
        assertTrue(work.missedNearby(CUT, Items.CRYING_OBSIDIAN, 0, 107));
    }

    @Test void finishTheSideStepBeforeTurningAcrossTheFlow() {
        var corner = CUT.east().north().up();
        var center = Vec3d.ofBottomCenter(corner);
        assertEquals(center, ObsidianCut.walkPoint(center.add(0, 0, .45), corner.east()));
        assertEquals(center, ObsidianCut.walkPoint(center.add(.42, 0, 0), corner.south().down()));
        assertEquals(Vec3d.ofBottomCenter(corner.east()), ObsidianCut.walkPoint(center.add(0, 0, .08), corner.east()));
        assertEquals(Vec3d.ofBottomCenter(corner.south().down()), ObsidianCut.walkPoint(center, corner.south().down()));
    }

    @Test void completeTheWitnessedStepWhileTheTrailingFootIsStillOnTheLedge() {
        for (var dir : Direction.Type.HORIZONTAL) {
            var work = new ObsidianCut();
            work.begin(CUT, Items.OBSIDIAN, 2, 1);
            work.confirm(CUT, 2);
            work.reclaimed(3);
            var rim = CUT.offset(dir.rotateYClockwise()).up(2);
            var step = rim.offset(dir).down();
            var drop = step.offset(dir.rotateYCounterclockwise(), 3);
            tread(rim, false);
            for (int i = 0; i <= 3; i++) tread(step.offset(dir.rotateYCounterclockwise(), i), false);
            sight.recordObserved(step.up(2), Blocks.AIR.getDefaultState(), false);
            see(work, Items.OBSIDIAN, 7, Vec3d.ofCenter(CUT.up()), 4);
            see(work, Items.OBSIDIAN, 7, Vec3d.ofBottomCenter(drop), 5);
            assertEquals(step, follow(work, rim, 6, 2, true, null));
            var edge = Vec3d.ofBottomCenter(rim).add(.68 * dir.getOffsetX(), 0, .68 * dir.getOffsetZ());
            var body = Box.of(edge.add(0, .9, 0), .6, 1.8, .6);
            assertEquals(step.up(), BlockPos.ofFloored(edge));
            assertEquals(step, work.followDrift(sight, edge, body, 9, 2, true, p -> true, p -> true));
            assertNull(work.followDrift(sight, edge, body, 10, 2, true, p -> !step.equals(p), p -> true));
            assertNull(work.followDrift(sight, edge, body, 11, 2, true, p -> !rim.equals(p), p -> true));
            assertNull(work.followDrift(sight, edge, body, 12, 2, true, p -> true, p -> !step.up(2).equals(p)));
            assertNull(work.followDrift(sight, edge, body, 13, 2, false, p -> true, p -> true));
            assertNull(work.followDrift(sight, edge, body, 14, 3, true, p -> true, p -> true));
            assertNull(work.followDrift(sight, edge, body, 40, 2, true, p -> true, p -> true));
            sight.resetForLife();
        }
    }

    @Test void reobservingTheSameStackAfterAnInterruptionCanResumeTheWitnessedStep() {
        var work = new ObsidianCut();
        work.begin(CUT, Items.OBSIDIAN, 2, 1);
        work.confirm(CUT, 2);
        work.reclaimed(3);
        var rim = CUT.west().up(2);
        var landing = rim.south().down();
        var drop = landing.east(3);
        tread(rim, false);
        for (int i = 0; i <= 3; i++) tread(landing.east(i), false);
        sight.recordObserved(landing.up(2), Blocks.AIR.getDefaultState(), false);
        see(work, Items.OBSIDIAN, 7, Vec3d.ofCenter(CUT.up()), 4);
        see(work, Items.OBSIDIAN, 7, Vec3d.ofBottomCenter(drop), 5);
        assertEquals(landing, follow(work, rim, 6, 2, true, null));
        var edge = Vec3d.ofBottomCenter(rim).add(0, 0, .7);
        var body = Box.of(edge.add(0, .9, 0), .6, 1.8, .6);
        assertNull(work.followDrift(sight, edge, body, 26, 2, true, p -> true, p -> true));
        see(work, Items.OBSIDIAN, 9, Vec3d.ofBottomCenter(drop), 27);
        assertNull(work.followDrift(sight, edge, body, 27, 2, true, p -> true, p -> true));
        see(work, Items.OBSIDIAN, 7, Vec3d.ofBottomCenter(drop), 28);
        assertEquals(landing, work.followDrift(sight, edge, body, 28, 2, true, p -> true, p -> true));
    }

    @Test void neverUseTheOldOpeningOrLoseTheDryExitForADriftingStack() {
        var work = new ObsidianCut();
        work.begin(CUT, Items.OBSIDIAN, 0, 1);
        work.confirm(CUT, 2);
        var rim = CUT.west().up();
        tread(rim, false);
        tread(CUT.up(), false);
        for (int x = 1; x <= 4; x++) tread(CUT.east(x).up(), false);
        see(work, Items.OBSIDIAN, 7, Vec3d.ofCenter(CUT.up()), 3);
        see(work, Items.OBSIDIAN, 7, Vec3d.ofCenter(CUT.east(4).up()), 4);
        assertNull(follow(work, rim, 5, 0, true, null), "stale solid support at the cut cannot authorize a crossing");
        var side = rim.south().down();
        for (int x = 0; x <= 5; x++) tread(side.east(x), false);
        assertNull(follow(work, rim, 6, 0, true, null));
        sight.recordObserved(side.up(2), Blocks.AIR.getDefaultState(), false);
        assertEquals(side, follow(work, rim, 7, 0, true, null));
        assertNull(follow(work, rim, 8, 0, true, side.up(2)));
        assertNull(follow(work, rim, 9, 0, true, rim.down()));
        see(work, Items.OBSIDIAN, 7, Vec3d.ofCenter(CUT.east(12).up()), 10);
        assertNull(follow(work, rim, 11, 0, true, null));
        assertFalse(work.stillInCut());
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
