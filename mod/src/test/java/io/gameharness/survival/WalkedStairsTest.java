package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class WalkedStairsTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos bottom = new BlockPos(-61, -53, 105);
    private final Perception sight = new Perception(null, false);
    private final TravelProgress progress = new TravelProgress();
    private final Pathfinder paths = new Pathfinder();

    private void tread(BlockPos p) {
        sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i <= 2; i++) sight.recordObserved(p.up(i), Blocks.AIR.getDefaultState(), false);
    }

    private List<BlockPos> switchback() {
        var stairs = new ArrayList<BlockPos>();
        for (int h = 0; h <= 133; h++) {
            var p = bottom.up(h).east(Math.min(50, h)).south(Math.min(27, Math.max(0, h - 50)))
                .west(Math.max(0, h - 77));
            tread(p);
            stairs.add(p);
        }
        return stairs;
    }

    private void walk(BlockPos p, int tick) {
        sight.recordTread(p);
        progress.observe(p, true, tick, tick, false);
    }

    @Test void aLongLevelTunnelLeadsBackToThePortalAfterTheFirstTurnAgesOut() {
        sight.enterDimension(World.NETHER);
        var gate = new BlockPos(-27, 62, 16);
        int tick = 0;
        // The last gallery doubles back. Initially the safe return must
        // *increase* the direct distance from the gate.
        var level = new ArrayList<BlockPos>();
        for (int i = 0; i <= 350; i++) level.add(gate.east(i));
        for (int i = 1; i <= 55; i++) level.add(gate.east(350).south(i));
        for (int i = 1; i <= 180; i++) level.add(gate.east(350 - i).south(55));
        for (var p : level) {
            tread(p);
            walk(p, ++tick);
        }
        var feet = level.getLast();
        sight.trimOldMemory(feet, tick + 1000);
        assertNotNull(sight.getObserved(gate.down()));
        progress.begin(feet, gate, tick);
        for (int n = 0; n < 65 && feet.getSquaredDistance(gate) > 4; n++) {
            var back = progress.returnToward(sight, feet, gate, 2, ++tick);
            assertNotNull(back);
            var leg = back.plan(paths, sight, null, feet, 0, tick);
            assertNotNull(leg);
            if (n == 0) assertTrue(leg.bestNode().getX() > feet.getX());
            for (var step : leg.steps()) {
                assertTrue(step.toBreak().isEmpty() && step.toPlace().isEmpty());
                feet = step.to();
                walk(feet, ++tick);
            }
        }
        assertTrue(feet.getSquaredDistance(gate) <= 4);
    }

    @Test void aKnownTunnelDoesNotAuthorizeBlindMovementAfterDamageOrTransfer() {
        sight.enterDimension(World.NETHER);
        var start = bottom.up(110);
        for (int i = 0; i <= 30; i++) {
            tread(start.north(i));
            walk(start.north(i), i);
        }
        var feet = start.north(30);
        progress.begin(feet, start, 31);
        var back = progress.returnToward(sight, feet, start, 1, 32);
        assertNotNull(back);
        sight.recordObserved(feet.south().down(), Blocks.LAVA.getDefaultState(), false);
        assertNull(back.plan(paths, sight, null, feet, 0, 33));
        progress.leaveTrail(34);
        assertNull(progress.returnToward(sight, feet, start, 1, 35));
        sight.enterDimension(World.OVERWORLD);
        progress.begin(feet, start, 36);
        assertNull(progress.returnToward(sight, feet, start, 1, 37));
    }

    private BlockPos sand(BlockPos stand) {
        tread(stand);
        sight.recordObserved(stand.down(), Blocks.SOUL_SAND.getDefaultState(), false);
        return sight.walkingFeet(stand.down(), stand.getY() - .125, true);
    }

    @Test void directionSummaryDistinguishesLevelSandFromAStepAndAnExposedLavaFloor() {
        var feet = sand(bottom);
        sand(bottom.east());
        sand(bottom.north().up());
        sight.recordObserved(bottom.west(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(bottom.west().down(), Blocks.LAVA.getDefaultState(), false);
        assertEquals("open", sight.summarizeDirection(feet, Direction.EAST));
        assertEquals("step_up", sight.summarizeDirection(feet, Direction.NORTH));
        assertEquals("lava_drop", sight.summarizeDirection(feet, Direction.WEST));
        assertEquals("unseen", sight.summarizeDirection(feet, Direction.SOUTH));
    }

    @Test void acrossASoulSandValleyTheReturnWalksLevelGroundThenClimbsTheRealRise() {
        sight.enterDimension(World.NETHER);
        var target = bottom.up(90);
        int tick = 0;
        // The landmark lies below the valley, but the way back starts uphill.
        // The nearest solid full block is outside a return leg's search radius.
        for (int i = 0; i <= 16; ++i) {
            var p = target.east(i).up(i);
            tread(p);
            walk(p, ++tick);
        }
        var rim = target.east(16).up(16);
        for (int i = 1; i <= 55; ++i) walk(sand(rim.east(i).down(Math.min(6, i))), ++tick);
        var start = rim.east(55).down(6);
        BlockPos feet = sand(start);
        progress.begin(feet, target, tick);
        boolean climbed = false;
        for (int leg = 0; leg < 12 && feet.getSquaredDistance(target) > 1; ++leg) {
            var back = progress.returnToward(sight, feet, target, 1, ++tick);
            assertNotNull(back, "lost the trail on a partial block at " + feet);
            var plan = back.plan(paths, sight, null, feet, 0, tick);
            assertNotNull(plan);
            for (var step : plan.steps()) {
                assertEquals(feet, step.from());
                assertTrue(step.toBreak().isEmpty() && step.toPlace().isEmpty());
                assertEquals(feet.getX() - 1, step.to().getX(), "the next leg must not turn back");
                if (step.kind() == Pathfinder.MoveKind.STEP_UP) {
                    assertTrue(feet.getX() <= rim.getX() + 6, "jump on level sand");
                    climbed = true;
                }
                feet = step.to().getX() > rim.getX() ? sand(step.to()) : step.to();
                walk(feet, ++tick);
                assertFalse(progress.looping());
            }
        }
        assertTrue(climbed);
        assertTrue(feet.getSquaredDistance(target) <= 1);
    }

    @Test void afterARepeatedApproachRepairCanWalkOutOfAPartialHeightPocket() {
        var spot = bottom.east(60).up(10);
        for (int i = 0; i <= 8; ++i) sand(spot.west(i));
        var feet = sand(spot);
        progress.begin(feet, bottom, 0);
        for (int t = 0; t <= 14; t++) progress.observe(feet.west(t % 2), true, t, t, false);
        assertTrue(progress.looping());
        var repair = progress.repairRoute(paths, sight, null, feet, 3, 0);
        assertNotNull(repair);
        assertTrue(repair.complete() && repair.observedTravel());
        assertTrue(repair.steps().stream().allMatch(s -> s.kind() == Pathfinder.MoveKind.WALK));
        for (var step : repair.steps()) progress.observe(step.to(), true, 50, 50, false);
        assertFalse(progress.looping());
    }

    private BlockPos descendFromRim() {
        var rim = bottom.east(15).up(15);
        for (int i = 0; i <= 15; ++i) {
            var p = bottom.east(i).up(i);
            tread(p);
            sight.recordTread(p);
        }
        var lower = sand(rim.east().down(3));
        sight.recordTread(lower);
        return lower;
    }

    @Test void reverseAWalkedDropOnlyWithEnoughBlocksAndObservedRoomToReachTheOldLip() {
        var feet = descendFromRim();
        var lip = feet.west().up(3);
        progress.begin(feet, bottom, 1);
        var back = progress.returnToward(sight, feet, bottom, 1, 1);
        assertNull(back.plan(paths, sight, null, feet, 8, 1), "unknown overhead cells");
        assertEquals(feet.up(4), back.focus(), "look up to check the missing clearance");
        sight.recordObserved(feet.up(3), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(4), Blocks.AIR.getDefaultState(), false);
        assertNull(back.plan(paths, sight, null, feet, 1, 20), "cannot strand us halfway");
        var rise = back.plan(paths, sight, null, feet, 2, 40);
        assertNotNull(rise);
        assertTrue(rise.observedTravel() && rise.complete());
        assertEquals(lip, rise.bestNode());
        assertEquals(List.of(feet, feet.up()), rise.steps().stream().flatMap(s -> s.toPlace().stream()).toList());
        int tick = 40;
        for (var step : rise.steps()) {
            assertTrue(step.toBreak().isEmpty());
            for (var place : step.toPlace()) sight.recordObserved(place, Blocks.COBBLESTONE.getDefaultState(), false);
            walk(step.to(), ++tick);
        }
        var next = back.plan(paths, sight, null, lip, 0, ++tick);
        assertNotNull(next);
        assertTrue(next.bestNode().getSquaredDistance(bottom) < lip.getSquaredDistance(bottom));
    }

    @Test void aRememberedDropDoesNotPermitClimbingBesideLavaOrIntoABlockedExit() {
        var feet = descendFromRim();
        var lip = feet.west().up(3);
        sight.recordObserved(feet.up(3), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(4), Blocks.AIR.getDefaultState(), false);
        progress.begin(feet, bottom, 1);
        var back = progress.returnToward(sight, feet, bottom, 1, 1);
        sight.recordObserved(feet.up(2).north(), Blocks.LAVA.getDefaultState(), false);
        assertNull(back.plan(paths, sight, null, feet, 4, 1));
        sight.recordObserved(feet.up(2).north(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(lip.up(), Blocks.DIRT.getDefaultState(), false);
        assertNull(back.plan(paths, sight, null, feet, 4, 20));
        sight.recordObserved(lip.up(), Blocks.WATER.getDefaultState(), false);
        assertNull(back.plan(paths, sight, null, feet, 4, 40));
        assertTrue(back.stopped());
    }

    @Test void aFightThatMovesUsToANewLandingDiscardsOnlyTheInterruptedLeg() {
        var stairs = switchback();
        stairs.forEach(sight::recordTread);
        var top = stairs.getLast();
        for (int i = 1; i <= 8; ++i) sight.recordTread(sand(top.north(i)));
        var start = top.north(8);
        progress.begin(start, bottom, 1);
        progress.observe(start, true, 1, 0, false);
        var back = progress.returnToward(sight, start, bottom, 1, 1);
        var first = back.plan(paths, sight, null, start, 0, 1);
        assertNotNull(first);
        assertFalse(progress.displacedReturn(first, start));
        var displaced = sand(top.north(4));
        assertTrue(progress.displacedReturn(first, displaced));
        assertFalse(progress.displacedReturn(null, displaced));
        // A newly exposed hazard behind us must not cause a return to the
        // old step, or a shortcut through unobserved ground.
        sight.recordObserved(displaced.north(), Blocks.LAVA.getDefaultState(), false);
        progress.observe(displaced, true, 123, 2, false);
        assertSame(back, progress.returnToward(sight, displaced, bottom, 1, 123));
        var resumed = back.plan(paths, sight, null, displaced, 0, 123);
        assertNotNull(resumed);
        assertEquals(displaced, resumed.steps().getFirst().from());
        assertEquals(displaced.south(), resumed.steps().getFirst().to());
        assertFalse(back.owns(first));
        sight.recordObserved(displaced.south(), Blocks.LAVA.getDefaultState(), false);
        assertNull(back.plan(paths, sight, null, displaced, 6, 124));
    }

    @Test void onlyProjectWhenStandingAtTheObservedCollisionTopWithADryBodyColumn() {
        var at = bottom.down();
        assertEquals(at, sight.walkingFeet(at, at.getY() + .875, true));
        tread(bottom);
        assertEquals(at, sight.walkingFeet(at, at.getY() + .875, true), "embedded in stone");
        sight.recordObserved(at, Blocks.MUD.getDefaultState(), false);
        assertEquals(at, sight.walkingFeet(at, at.getY() + .875, false), "airborne");
        assertEquals(at, sight.walkingFeet(at, at.getY() + .5, true), "different support height");
        assertEquals(bottom, sight.walkingFeet(at, at.getY() + .875, true));
        for (var hazard : List.of(Blocks.LAVA, Blocks.WATER, Blocks.STONE)) {
            sight.recordObserved(bottom.up(), hazard.getDefaultState(), false);
            assertEquals(at, sight.walkingFeet(at, at.getY() + .875, true));
        }
    }

    private void die() {
        progress.reset();
        sight.resetForLife();
    }

    private void completeWithNoCuts(BlockPos start, BlockPos target, int tick) {
        var from = start;
        progress.begin(from, target, tick);
        progress.observe(from, true, tick, 0, false);
        for (int legs = 0; legs < 40 && !from.equals(target); legs++) {
            var back = progress.returnToward(sight, from, target, 1, ++tick);
            assertNotNull(back, "lost the previous flight at " + from);
            var plan = back.plan(paths, sight, null, from, 0, tick);
            assertNotNull(plan, "no verified next leg from " + from);
            assertTrue(back.owns(plan));
            assertTrue(plan.steps().size() <= 16 && !plan.isEmpty());
            assertTrue(plan.observedTravel());
            for (var step : plan.steps()) {
                assertEquals(from, step.from());
                assertTrue(step.toBreak().isEmpty() && step.toPlace().isEmpty());
                assertTrue(LavaSurvey.tread(sight, step.to()));
                from = step.to();
                walk(from, ++tick);
            }
            if (from.getSquaredDistance(target) <= 1) return;
        }
        assertEquals(target, from);
    }

    @Test void afterADeathAndAFoodDetourTheReturnRejoinsAndFollowsATurnedFlight() {
        sight.enterDimension(World.OVERWORLD);
        var stairs = switchback();
        int tick = 0;
        for (var p : stairs.reversed()) walk(p, ++tick);
        for (var p : stairs) walk(p, ++tick);
        var old = bottom.west(10);
        tread(old);
        die();
        // A whole later life can outlast the short route hint and the block
        // map pruning threshold. Old ore or arbitrary air isn't pinned by this.
        for (int i = 0; i < 1700; i++) {
            var p = bottom.up(100).south(300 + i);
            tread(p);
            walk(p, ++tick);
        }
        die();
        sight.trimOldMemory(bottom.up(300), tick + 1000);
        assertNull(sight.getObserved(old));
        assertTrue(LavaSurvey.tread(sight, bottom));
        BlockPos top = stairs.getLast();
        for (int i = 0; i <= 27; i++) {
            var p = top.north(i).down(Math.min(6, i));
            tread(p);
            walk(p, ++tick);
        }
        var from = top.north(27).down(6);
        assertNull(progress.descentRoute(paths, sight, null, from, bottom, 1, tick));
        completeWithNoCuts(from, bottom, tick);
    }

    @Test void aMissingConnectionCanBeInspectedAndRejoinedOnlyAfterANewObservation() {
        var stairs = switchback();
        stairs.forEach(sight::recordTread);
        die();
        var top = stairs.getLast();
        var from = top.north(17);
        for (int i = 5; i <= 17; i++) tread(top.north(i));
        progress.begin(from, bottom, 10);
        var back = progress.returnToward(sight, from, bottom, 2, 10);
        var partial = back.plan(paths, sight, null, from, 0, 10);
        assertNotNull(partial);
        assertEquals(top.north(5), partial.bestNode());
        assertNull(back.plan(paths, sight, null, partial.bestNode(), 0, 110));
        assertTrue(back.looking(111));
        assertFalse(back.stopped());
        for (int i = 1; i < 5; i++) tread(top.north(i));
        var leg = back.plan(paths, sight, null, partial.bestNode(), 0, 123);
        assertNotNull(leg);
        assertEquals(top, leg.bestNode());
        assertTrue(leg.steps().stream().allMatch(s -> s.toBreak().isEmpty()));
    }

    @Test void aFloodedOrLostTreadDoesNotAuthorizeBlindExcavationAndFailuresAreBounded() {
        for (var block : List.of(Blocks.WATER, Blocks.LAVA, Blocks.BEDROCK, Blocks.DIAMOND_ORE)) {
            var stairs = switchback();
            stairs.forEach(sight::recordTread);
            die();
            var top = stairs.getLast();
            sight.recordObserved(stairs.get(132), block.getDefaultState(), false);
            progress.begin(top, bottom, 1);
            var back = progress.returnToward(sight, top, bottom, 2, 1);
            for (int tick = 1; tick <= 41; tick += 20) {
                assertNull(back.plan(paths, sight, null, top, 5, tick));
            }
            assertTrue(back.stopped());
        }
    }

    @Test void newLifeAndDimensionDiscardAuthorityAndNewDigOrdersCannotUseOldFootCoordinates() {
        sight.enterDimension(World.OVERWORLD);
        var stairs = switchback();
        stairs.forEach(sight::recordTread);
        var top = stairs.getLast();
        die();
        progress.begin(top, null, 2);
        assertNull(progress.returnToward(sight, top, bottom, 1, 2));
        progress.begin(top, bottom.east(9), 3);
        assertNull(progress.returnToward(sight, top, bottom.east(9), 1, 3));
        progress.begin(top, bottom, 4);
        var before = progress.returnToward(sight, top, bottom, 1, 4);
        assertNotNull(before);
        sight.enterDimension(World.NETHER);
        assertNull(progress.returnToward(sight, top, bottom, 1, 5));
        progress.begin(top, bottom, 6);
        assertNull(progress.returnToward(sight, top, bottom, 1, 6));
        sight.enterDimension(World.OVERWORLD);
        progress.begin(top, bottom, 7);
        var after = progress.returnToward(sight, top, bottom, 1, 7);
        assertNotNull(after);
        assertNotSame(before, after);
    }

    @Test void anUnvisitedLandingOrTeleportCannotJoinTwoFlights() {
        var stairs = switchback();
        for (var p : stairs.subList(0, 45)) sight.recordTread(p);
        for (var p : stairs.subList(80, 134)) sight.recordTread(p);
        die();
        var from = stairs.getLast();
        progress.begin(from, bottom, 10);
        assertNull(progress.returnToward(sight, from, bottom, 2, 10));
    }

    @Test void overlapJoinsTheTwoEndsOfALongFlightAcrossTheHistoryWindow() {
        // Position the bottom just before the retained overlap, then
        // put the upper landing in the next window. Neither window stores
        // both ends and no direct jump across the gallery is possible.
        for (int i = 205; i >= 1; i--) {
            var p = bottom.north(i);
            tread(p);
            sight.recordTread(p);
        }
        BlockPos top = bottom;
        for (int i = 0; i <= 269; i++) {
            top = bottom.east(i).up(Math.min(i, 60) + Math.max(0, i - 213));
            tread(top);
            sight.recordTread(top);
        }
        die();
        completeWithNoCuts(top, bottom, 1200);
    }

    @Test void aShortKnownHeadClearanceCanRejoinWithoutRecuttingTheFlight() {
        var stairs = switchback();
        stairs.forEach(sight::recordTread);
        die();
        var top = stairs.getLast();
        var from = top.north(6);
        for (int i = 1; i <= 6; i++) tread(top.north(i));
        var cap = top.north(3).up();
        sight.recordObserved(cap, Blocks.DIRT.getDefaultState(), false);
        progress.begin(from, bottom, 1);
        var back = progress.returnToward(sight, from, bottom, 2, 1);
        var plan = back.plan(paths, sight, null, from, 0, 1);
        assertNotNull(plan);
        assertEquals(top, plan.bestNode());
        assertEquals(List.of(cap), plan.steps().stream().flatMap(s -> s.toBreak().stream()).toList());
        // Now the observed lip has changed. A subsequent replan must not
        // approve the old cut next to an exposed inlet.
        sight.recordObserved(cap.east(), Blocks.WATER.getDefaultState(), false);
        back.failed(5);
        var second = back.plan(paths, sight, null, from, 0, 18);
        assertTrue(second == null || second.steps().stream().allMatch(s -> s.toBreak().isEmpty()));
    }

    @Test void aChangedRouteOrASideStepReplansFromTheCurrentFooting() {
        var stairs = switchback();
        stairs.forEach(sight::recordTread);
        die();
        var top = stairs.getLast();
        progress.begin(top, bottom, 1);
        var back = progress.returnToward(sight, top, bottom, 2, 1);
        var first = back.plan(paths, sight, null, top, 0, 1);
        assertNotNull(first);
        var displaced = stairs.get(128).south();
        tread(displaced);
        back.failed(12);
        assertFalse(back.owns(first));
        var resumed = back.plan(paths, sight, null, displaced, 0, 40);
        assertNotNull(resumed);
        assertEquals(displaced, resumed.steps().getFirst().from());
        assertTrue(resumed.steps().stream().allMatch(step -> step.toPlace().isEmpty() && step.toBreak().isEmpty()));
        progress.begin(displaced, top, 55);
        assertNull(progress.returnToward(sight, displaced, bottom, 2, 56));
    }
}
