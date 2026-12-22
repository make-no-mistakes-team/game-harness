package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SurfaceBearingTest {
    private static final BlockPos FEET = new BlockPos(-30, 70, 10);
    private static final Vec3d START = Vec3d.ofBottomCenter(FEET);
    private static final double SOUTH = Math.PI / 2;
    private static final TaskRunner.Task SEARCH = new TaskRunner.Task("search", TaskRunner.TaskKind.EXPLORE,
        "seek:meadow", 24, FEET.south(60), true, "model");

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static void tread(Perception sight, BlockPos p, Block material) {
        sight.recordObserved(p.down(), material.getDefaultState(), false);
        for (int h = 0; h <= 3; h++) sight.recordObserved(p.up(h), Blocks.AIR.getDefaultState(), false);
    }

    private static Pathfinder.Plan onward(Perception sight, SurfaceCourse course, int blocks) {
        return TaskRunner.onwardPassage(new Pathfinder(), sight, null, new TerrainPassage(), course,
            p -> TaskRunner.terrainCell(sight.getObserved(p)), FEET, SOUTH, blocks, 100);
    }

    @Test void theOppositeEndOfTheSameBankIsNotAnOnwardCrossing() {
        var passage = new TerrainPassage();
        var end = FEET.west(25).south(7).up(2);
        var course = new SurfaceCourse();
        assertNull(passage.select(FEET, SOUTH, null, true, course, p ->
            p.equals(end.down()) ? ShoreExit.Cell.SOLID : ShoreExit.Cell.OPEN, 40));
        var journey = new ResourceExpedition();
        journey.request(SEARCH, START);
        journey.observe(START, "river");
        journey.observe(Vec3d.ofBottomCenter(end), "river");
        assertEquals(25, journey.netBlocks());
        assertEquals(7, journey.travelBlocks());
        assertFalse(journey.reached());
        journey.observe(START.add(0, 0, 24), "forest");
        assertTrue(journey.reached());
    }

    @Test void aRealSwitchbackCanCrossTheRimWithoutDiggingOrMarchingParallelToIt() {
        var sight = new Perception(null, false);
        for (int x = 0; x <= 3; x++) tread(sight, FEET.west(x), Blocks.STONE);
        for (int z = 1; z <= 9; z++) tread(sight, FEET.west(3).south(z).up(Math.min(z, 5)), Blocks.STONE);
        var course = new SurfaceCourse();
        course.confined(START);
        course.commit(START, Math.PI);
        var route = onward(sight, course, 4);
        assertNotNull(route);
        assertTrue(route.complete());
        assertEquals(FEET.west(), route.steps().getFirst().to());
        assertTrue(route.bestNode().getY() >= FEET.getY() + 3);
        assertTrue(route.bestNode().getZ() >= FEET.getZ() + 3);
        assertTrue(route.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
    }

    @Test void preferAWitnessedRunoutOnAnIceShelfAndRefuseAnUnseenGap() {
        var sight = new Perception(null, false);
        for (int x = 0; x <= 7; x++) tread(sight, FEET.east(x), Blocks.PACKED_ICE);
        for (int z = 1; z <= 9; z++) tread(sight, FEET.east(2).south(z), Blocks.PACKED_ICE);
        var course = new SurfaceCourse();
        var route = onward(sight, course, 0);
        assertNotNull(route);
        assertEquals(FEET.east(2).south(7), route.bestNode());
        sight.recordObserved(FEET.east(2).south(4).down(), Blocks.LAVA.getDefaultState(), false);
        assertNull(onward(sight, course, 6));
        var unsupported = new Perception(null, false);
        for (int z = 0; z < 10; z++) if (z != 3) tread(unsupported, FEET.south(z), Blocks.PACKED_ICE);
        assertNull(onward(unsupported, course, 6));
    }

    @Test void theSameRepeatedClimbAndDescentRemainUnproductiveAcrossChangingOrders() {
        var course = new SurfaceCourse();
        for (int t = 0; t <= 480; t++) {
            double a = t % 80;
            double offset = Math.min(a, 80 - a) * .16;
            Vec3d pos = START.add(offset, Math.floor(offset), t % 3 * .1);
            if (t % 80 == 0) course.beginLeg(new TaskRunner.Task("leg" + t, TaskRunner.TaskKind.EXPLORE,
                "seek:ridge " + t, 80, FEET.south(100), true, "model"), pos, t);
            if (t % 80 < 12) continue;
            course.observeAxis(pos, SOUTH, true, t);
        }
        assertTrue(course.stalledAxis(480));
        course.observeAxis(START.add(0, 0, 4), SOUTH, true, 481);
        assertTrue(course.stalledAxis(481), "relocation on the interruption pays no travel credit");
        for (int n = 1; n <= 40; n++) course.observeAxis(START.add(0, 0, 4 + .2 * n), SOUTH, true, 481 + n);
        assertFalse(course.drifting(521));
    }

    @Test void doNotSpendTwentySecondsReplayingTheSameTwoAndAHalfBlockBank() {
        var course = new SurfaceCourse();
        for (int tick = 0; tick <= 195; tick++) {
            double offset = .12 * Math.min(tick % 44, 44 - tick % 44);
            var pos = START.add(offset, Math.floor(offset), .04 * (tick % 2));
            if (tick % 44 == 0) course.beginLeg(new TaskRunner.Task("search" + tick, TaskRunner.TaskKind.EXPLORE,
                "seek:approach " + tick, 32, FEET.south(60), true, "model"), pos, tick);
            course.tick(pos, tick);
            course.observeAxis(pos, SOUTH, true, tick);
            if (tick == 44) assertFalse(course.drifting(tick), "one return is a legitimate route");
            if (tick == 110) {
                assertTrue(course.drifting(tick));
                assertTrue(course.revisits(FEET, tick));
                assertFalse(course.revisits(FEET.south(3), tick), "a new opening is still useful");
            }
        }
        assertTrue(course.stalledAxis(195), "the repaired leg must not walk the same pocket again");
        course.observeAxis(START, -SOUTH, true, 196);
        assertFalse(course.drifting(196));
        assertFalse(course.revisits(FEET, 196), "a deliberate trip back may reuse the same bank");
    }

    @Test void aRealSwitchbackOrAnAirborneArcDoesNotRepeatTheGroundApproach() {
        var stairs = new SurfaceCourse();
        var airborne = new SurfaceCourse();
        for (int tick = 0; tick <= 120; tick++) {
            double offset = .12 * Math.min(tick % 44, 44 - tick % 44);
            var pos = START.add(offset, tick / 12, 0);
            stairs.observeAxis(pos, SOUTH, true, tick);
            airborne.observeAxis(START.add(offset, 0, 0), SOUTH, tick % 44 == 0, tick);
            assertFalse(stairs.drifting(tick));
            assertFalse(airborne.drifting(tick));
        }
    }

    @Test void aSlowRiseAndAnExplicitReversalEachEarnAFreshApproach() {
        var course = new SurfaceCourse();
        for (int i = 0; i < 330; i++) {
            course.observeAxis(START.add(0, i / 40, 0), SOUTH, true, i);
            assertFalse(course.drifting(i));
        }
        for (int i = 330; i <= 570; i++) course.observeAxis(START.add(0, 8, 0), SOUTH, true, i);
        assertTrue(course.drifting(570));
        course.observeAxis(START.add(0, 8, 0), -SOUTH, true, 571);
        assertFalse(course.drifting(571));
    }

    @Test void aCircuitCannotBeSoldAsAUsefulRouteByTakingOneFinalStepForward() {
        var end = FEET.south(4);
        var step = new Pathfinder.Step(FEET, FEET.west(15), Pathfinder.MoveKind.WALK, List.of(), List.of(), 50);
        var back = new Pathfinder.Step(step.to(), end, Pathfinder.MoveKind.WALK, List.of(), List.of(), 50);
        assertFalse(TerrainPassage.useful(new Pathfinder.Plan(List.of(step, back), true, end, true), FEET, SOUTH));
    }

    @Test void aSmallForwardComponentCannotRenewALongSidewaysLeg() {
        var course = new SurfaceCourse();
        for (int i = 0; i <= 350; i++) {
            var pos = START.add(i * .25, 0, i * .06);
            course.observeAxis(pos, SOUTH, true, i);
        }
        assertTrue(course.stalledAxis(350));
        var journey = new ResourceExpedition();
        journey.request(SEARCH, START);
        journey.observe(START, "river");
        var flank = START.add(30, 0, 6);
        journey.observe(flank, "river");
        journey.request(new TaskRunner.Task("new", TaskRunner.TaskKind.EXPLORE, SEARCH.target(),
            24, FEET.east(30).south(100), true, "model"), flank);
        assertEquals(6, journey.travelBlocks());
        assertFalse(journey.reached());
    }

    @Test void aConstructedRiseMustHaveAnObservedExitAndEnoughStockToReachIt() {
        var sight = new Perception(null, false);
        tread(sight, FEET, Blocks.STONE);
        for (int n = 1; n <= 6; n++) tread(sight, FEET.south(n).up(2), Blocks.STONE);
        sight.recordObserved(FEET.south(), Blocks.STONE.getDefaultState(), false);
        var course = new SurfaceCourse();
        assertNull(onward(sight, course, 0));
        var plan = onward(sight, course, 1);
        assertNotNull(plan);
        assertEquals(1, plan.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        assertEquals(FEET.south(3).up(2), plan.bestNode());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty()));
        var passage = new TerrainPassage();
        passage.begin(FEET, plan.bestNode(), 1);
        assertTrue(passage.advancing(FEET.up(), 65));
        assertTrue(passage.advancing(FEET.south().up(2), 145));
        assertTrue(passage.advancing(plan.bestNode(), 185));
        passage.arrived(185);
        assertTrue(passage.avoids(FEET, 186));
        assertFalse(passage.avoids(plan.bestNode().south().up(2), 186));
        sight.recordObserved(FEET.south(2).up(3), Blocks.STONE.getDefaultState(), false);
        assertNull(onward(sight, course, 1));
    }

    @Test void doNotSpendMoreThanTheObservedSpanOrStartAnUnfundedBridge() {
        var sight = new Perception(null, false);
        for (int i = 0; i <= 9; i++) tread(sight, FEET.south(i), Blocks.PACKED_ICE);
        for (int i = 1; i <= 4; i++) sight.recordObserved(FEET.south(i).down(), Blocks.AIR.getDefaultState(), false);
        var course = new SurfaceCourse();
        assertNull(onward(sight, course, 3));
        var route = onward(sight, course, 4);
        assertNotNull(route);
        assertEquals(4, route.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        assertTrue(route.steps().getLast().toPlace().isEmpty());
        for (int i = 5; i <= 7; i++) sight.recordObserved(FEET.south(i).down(), Blocks.AIR.getDefaultState(), false);
        assertNull(onward(sight, course, 32));
    }

    @Test void aRejectedFirstStepCannotVetoADifferentRouteToTheSameSideOfTheRidge() {
        var sight = new Perception(null, false);
        var course = new SurfaceCourse();
        for (int z = 0; z <= 9; z++) {
            tread(sight, FEET.south(z), Blocks.STONE);
            tread(sight, FEET.south(z).east(), Blocks.STONE);
        }
        course.failedPassage(START, SOUTH, 10);
        var route = onward(sight, course, 0);
        assertNotNull(route);
        assertNotEquals(FEET.south(), route.steps().getFirst().to());
        assertTrue(TerrainPassage.gain(FEET, route.bestNode(), SOUTH) >= 7);
    }

    @Test void aSurfaceWalkThatRunsUnderARoofCanReturnDownhillWithoutExcavating() {
        var sight = new Perception(null, false);
        var outside = FEET.up(38);
        for (int i = 0; i <= 8; i++) tread(sight, outside.east(i).up(i / 2), Blocks.GRASS_BLOCK);
        var covered = outside.east(8).up(4);
        sight.recordObserved(covered.up(2), Blocks.STONE.getDefaultState(), false);
        assertTrue(CaveExplorer.isInsideNaturalCave(covered.getY(), 6, true));
        var passage = new TerrainPassage();
        passage.walkedOutside(outside, 10);
        var route = passage.walkOut(new Pathfinder(), sight, null, covered, 64);
        assertNotNull(route);
        assertEquals(outside, route.bestNode());
        assertTrue(route.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertTrue(passage.leavingCover());
        var course = new SurfaceCourse();
        course.failedPassage(Vec3d.ofBottomCenter(outside), passage.heading() + Math.PI, 130);
        passage.arrived(130);
        assertFalse(course.allows(Vec3d.ofBottomCenter(outside), 0, 131));
        assertTrue(course.allows(Vec3d.ofBottomCenter(outside), SOUTH, 131));
        assertFalse(passage.leavingCover());
    }

    @Test void aChangedReturnOrARealDescentLeavesCaveRecoveryInCharge() {
        var sight = new Perception(null, false);
        for (int i = 0; i <= 8; i++) tread(sight, FEET.south(i), Blocks.DIRT);
        var passage = new TerrainPassage();
        var paths = new Pathfinder();
        var start = FEET.south(8);
        assertNull(passage.walkOut(paths, sight, null, start, 1));
        passage.walkedOutside(FEET, 10);
        assertFalse(passage.nearExterior(start.down(4), 12));
        assertNull(passage.walkOut(paths, sight, null, start, 200));
        sight.recordObserved(FEET.south(4).down(), Blocks.WATER.getDefaultState(), false);
        assertNull(passage.walkOut(paths, sight, null, start, 60));
        assertNull(passage.target());
        assertFalse(passage.leavingCover());
        passage.reset();
        assertFalse(passage.nearExterior(start, 61));
    }

    @Test void takeAShortVisibleContourBeforeBuildingAcrossTheCliff() {
        var sight = new Perception(null, false);
        for (int n = 0; n <= 9; n++) tread(sight, FEET.south(n), Blocks.STONE);
        for (int n = 1; n <= 4; n++) sight.recordObserved(FEET.south(n).down(),
            Blocks.AIR.getDefaultState(), false);
        assertEquals(4, onward(sight, new SurfaceCourse(), 6).steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        tread(sight, FEET.east(), Blocks.STONE);
        for (int n = 0; n <= 6; n++) tread(sight, FEET.east(2).south(n), Blocks.STONE);
        var plan = onward(sight, new SurfaceCourse(), 6);
        assertNotNull(plan);
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertEquals(FEET.east(2).south(5), plan.bestNode());
    }
}
