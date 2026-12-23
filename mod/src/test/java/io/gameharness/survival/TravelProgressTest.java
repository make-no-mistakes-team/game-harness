package io.gameharness.survival;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class TravelProgressTest {
    private static final BlockPos START = new BlockPos(0, 10, 0);
    private final TravelProgress progress = new TravelProgress();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void afterAnOreDetourTheNextDepthOrderWalksBackToTheLastCutAndKeepsItsHeading() {
        var sight = new Perception(null, false);
        var paths = new Pathfinder();
        var world = World.OVERWORLD;
        var top = START.up(7);
        var tip = top.south(7).down(7);
        progress.begin(top, null, 0);
        for (int i = 0; i <= 7; i++) {
            var p = top.south(i).down(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int h = 0; h <= 2; h++) sight.recordObserved(p.up(h), Blocks.AIR.getDefaultState(), false);
            progress.observe(p, true, i, i, false);
        }
        var step = new Pathfinder.Step(tip.north().up(), tip, Pathfinder.MoveKind.STAIR_DOWN,
            List.of(tip), List.of(), 20);
        progress.recordDescent(world, tip, new Pathfinder.Plan(List.of(step), true, tip, false), 8);
        progress.begin(tip, null, 9);
        for (int i = 1; i <= 7; i++) progress.observe(tip.north(i).up(i), true, 9 + i, i, false);
        progress.begin(top, null, 420);
        var shortLeg = progress.resumeDescent(paths, sight, null, world, top, top.getY() - 3, 420);
        assertNotNull(shortLeg);
        assertEquals(top.south(3).down(3), shortLeg.bestNode());
        var plan = progress.resumeDescent(paths, sight, null, world, top, tip.getY() - 12, 420);
        assertNotNull(plan);
        assertEquals(tip, plan.bestNode());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        for (var s : plan.steps()) progress.observe(s.to(), true, 421, 1, false);
        var opts = Pathfinder.Options.mining(0, true, true);
        var hinted = progress.descentHeading(opts, world, tip, 440);
        assertEquals(1, hinted.preferStairDz());
        assertEquals(0, progress.descentHeading(opts, world, top, 440).preferStairDz());
        // The back tread is cheaper to excavate. It still has to remain the way out.
        sight.recordObserved(tip.north(), Blocks.DIRT.getDefaultState(), false);
        sight.recordObserved(tip.north().down(), Blocks.DIRT.getDefaultState(), false);
        sight.recordObserved(tip.north().down(2), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(tip.south().down(2), Blocks.STONE.getDefaultState(), false);
        for (int i = -1; i <= 1; i++) sight.recordObserved(tip.south().up(i), Blocks.DIRT.getDefaultState(), false);
        var continued = paths.search(sight, null, tip, Pathfinder.Goal.reachY(tip.getY() - 1), hinted);
        assertEquals(tip.south().down(), continued.bestNode());
    }

    @Test void neverResumeAcrossAFloodADimensionChangeOrAMissingLanding() {
        var sight = new Perception(null, false);
        var paths = new Pathfinder();
        var world = World.OVERWORLD;
        var tip = START.west().down();
        progress.begin(START, null, 1);
        for (var p : List.of(START, tip)) {
            progress.observe(p, true, 2, 1, false);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int h = 0; h <= 2; h++) sight.recordObserved(p.up(h), Blocks.AIR.getDefaultState(), false);
        }
        var step = new Pathfinder.Step(START, tip, Pathfinder.MoveKind.STAIR_DOWN, List.of(tip), List.of(), 20);
        var plan = new Pathfinder.Plan(List.of(step), true, tip, false);
        progress.recordDescent(world, tip, plan, 3);
        progress.observe(START, true, 5, 2, false);
        progress.begin(START, null, 10);
        assertNull(progress.resumeDescent(paths, sight, null, world, START, START.getY(), 10));
        assertEquals(tip, progress.resumeDescent(paths, sight, null, world, START, tip.getY(), 10).bestNode());
        sight.recordObserved(tip, Blocks.WATER.getDefaultState(), false);
        assertNull(progress.resumeDescent(paths, sight, null, world, START, tip.getY(), 12));
        sight.recordObserved(tip, Blocks.AIR.getDefaultState(), false);
        assertNull(progress.resumeDescent(paths, sight, null, world, START, tip.getY(), 13));
        progress.observe(tip, true, 156, 3, false);
        progress.recordDescent(world, tip, plan, 157);
        assertNull(progress.resumeDescent(paths, sight, null, World.NETHER, START, tip.getY(), 158));
        assertNull(progress.resumeDescent(paths, sight, null, world, START, tip.getY(), 159));
        progress.recordDescent(world, tip, plan, 161);
        sight.recordObserved(tip.down(), Blocks.AIR.getDefaultState(), false);
        assertNull(progress.resumeDescent(paths, sight, null, world, START, tip.getY(), 165));
    }

    @Test void anEscapeRetracesTheGalleryAndTurnedStairsAcrossTaskChangesWithoutNewCuts() {
        var sight = new Perception(null, false);
        var paths = new Pathfinder();
        var trail = new java.util.ArrayList<BlockPos>();
        for (int i = 0; i <= 105; i++) trail.add(START.up(105 - i).east(Math.min(i, 55)).south(Math.max(0, i - 55)));
        for (int i = 1; i <= 48; i++) trail.add(trail.get(105).east(i));
        progress.begin(START, null, 0);
        for (int i = 0; i < trail.size(); i++) {
            BlockPos p = trail.get(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int h = 0; h <= 2; h++) sight.recordObserved(p.up(h), Blocks.AIR.getDefaultState(), false);
            progress.observe(p, true, i, i, false);
        }
        BlockPos feet = trail.getLast();
        progress.begin(feet, null, 200);
        int elapsed = 0, credited = 0;
        while (feet.getY() < trail.getFirst().getY() - 3) {
            var plan = progress.stairRoute(paths, sight, null, feet, null, 200 + elapsed);
            assertNotNull(plan);
            assertTrue(plan.complete() && !plan.isEmpty());
            for (var step : plan.steps()) {
                assertTrue(step.toBreak().isEmpty() && step.toPlace().isEmpty());
                feet = step.to();
                elapsed += 14;
                credited = progress.observe(feet, true, 200 + elapsed, elapsed, true);
                assertTrue(elapsed < 3000);
            }
        }
        assertTrue(progress.advanced(feet));
        assertTrue(TaskRunner.effectiveActiveTicks(elapsed, credited) < 500);
    }

    @Test void aStairMemoryIsNotPermissionToCrossAMissingTreadOrBacktrackFromAnUnrelatedWaypoint() {
        var sight = new Perception(null, false);
        var paths = new Pathfinder();
        progress.begin(START.up(12).east(12), null, 0);
        for (int i = 12; i >= 0; --i) {
            BlockPos p = START.up(i).east(i);
            progress.observe(p, true, 12 - i, 12 - i, false);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int h = 0; h <= 2; h++) sight.recordObserved(p.up(h), Blocks.AIR.getDefaultState(), false);
        }
        assertNull(progress.stairRoute(paths, sight, null, START, START.west(40).up(6), 13));
        var plan = progress.stairRoute(paths, sight, null, START, START.east(15).up(15), 14);
        assertNotNull(plan);
        sight.recordObserved(START.east(), Blocks.LAVA.getDefaultState(), false);
        assertNull(progress.stairRoute(paths, sight, null, START, null, 15));
        progress.reset();
        sight.recordObserved(START.east(), Blocks.STONE.getDefaultState(), false);
        assertNull(progress.stairRoute(paths, sight, null, START, null, 16));
    }

    @Test void aFloodedGalleryIsNotAnOpenStairReturn() {
        var sight = new Perception(null, false);
        progress.begin(START.up(4).east(5), null, 0);
        for (int i = 5; i >= 0; i--) {
            BlockPos p = START.east(i).up(Math.max(0, i - 1));
            progress.observe(p, true, 5 - i, 5 - i, false);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int h = 0; h <= 2; h++) sight.recordObserved(p.up(h), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(START.east(), Blocks.WATER.getDefaultState(), false);
        assertNull(progress.stairRoute(new Pathfinder(), sight, null, START, null, 6));
    }

    @Test void harvestingAfterALongApproachRenewsOnlyOnANewLogCount() {
        progress.begin(START, null, 0);
        assertEquals(0, progress.timberCredit(0, 0, 0));
        assertEquals(800, progress.timberCredit(150, 0, 800));
        assertEquals(800, progress.timberCredit(0, 0, 2970));
        assertEquals(3192, progress.timberCredit(0, 1, 3192));
        assertEquals(3343, progress.timberCredit(0, 2, 3343));
        int credit = progress.timberCredit(0, 2, 3424);
        assertEquals(81, TaskRunner.effectiveActiveTicks(3424, credit));
        assertEquals(3343, progress.timberCredit(0, 1, 4100));
        assertEquals(3343, progress.timberCredit(0, 2, 5800));
        progress.begin(START, null, 6000);
        assertEquals(0, progress.timberCredit(0, 4, 10), "already held stock");
    }

    @Test void sustainedTravelCanOutliveSeveralTaskBudgetsButPacingDoesNotRenewThem() {
        for (BlockPos waypoint : new BlockPos[]{null, START.east(4000)}) {
            progress.begin(START, waypoint, 0);
            for (int x = 0; x <= 3000; x++) {
                int tick = x * 6;
                progress.observe(START.east(x), true, tick, tick, false);
                assertTrue(TaskRunner.effectiveActiveTicks(tick, progress.journeyCredit(x, tick)) < 1800);
            }
            for (int tick = 18001; tick <= 21000; tick++) {
                int x = 3000 - tick % 16;
                progress.observe(START.east(x), true, tick, tick, false);
                assertEquals(18000, progress.journeyCredit(x, tick));
            }
        }
    }

    @Test void uphillSwitchbackMakesProgressEvenBeforeItClosesOnTheWaypoint() {
        progress.begin(START, START.east(30).up(15), 0);
        assertTrue(progress.observe(START.west(6).up(4), true, 80, 80, false) > 0);
        assertTrue(progress.advanced(START.west(6).up(4)));
        assertFalse(progress.advanced(START));
    }

    @Test
    void aLongStaircaseKeepsItsLastFewStepsButNotAnUnlimitedWait() {
        BlockPos top = START.up(40).east(10);
        progress.begin(START, top, 0);
        int credit = 0;
        for (int tick = 0; tick <= 2600; tick++) {
            int rise = tick / 72;
            BlockPos feet = START.up(rise).east(Math.min(rise, 10));
            credit = progress.observe(feet, true, tick, tick, false);
            assertTrue(TaskRunner.effectiveActiveTicks(tick, credit) <= 2400);
        }
        assertTrue(progress.advanced(top.down(4)));
        assertFalse(progress.advanced(START));
        assertEquals(credit, progress.observe(top.down(4), true, 6000, 6000, false));
        assertTrue(TaskRunner.effectiveActiveTicks(6000, credit) > 2400);
    }

    @Test
    void landingOnHigherTreadsAfterFallingInDuringAScoutEarnsClimbTimeOnly() {
        progress.begin(START, null, 0);
        assertEquals(0, progress.observe(START.east(20), true, 1000, 1000, false));
        BlockPos pit = START.east(20).down(8);
        assertEquals(0, progress.observe(pit, true, 1010, 1010, true));
        for (int i = 1; i <= 5; i++) {
            int tick = 1010 + i * 95;
            assertEquals(95 * i, progress.observe(pit.up(i), true, tick, tick, true));
            assertFalse(progress.riseStalled(tick + 100));
        }
        assertTrue(progress.advanced(pit.up(5)));
        assertTrue(progress.riseStalled(1700));
        assertEquals(475, progress.observe(START.east(22), true, 1710, 1710, false));
    }

    @Test
    void jumpsPacingAndRetargetingDoNotRefreshAStationaryApproach() {
        progress.begin(START, START.east(8), 0);
        for (int t = 0; t < 120; t++) {
            boolean grounded = t % 2 == 0;
            BlockPos feet = grounded ? START : START.up();
            assertEquals(0, progress.observe(feet, grounded, t, t, false));
            if (t % 20 == 0) {
                progress.begin(START, t % 40 == 0 ? START.west(8) : START.east(8), t);
                progress.tryAnotherApproach(t);
            }
        }
        assertFalse(progress.tryAnotherApproach(120));
        assertTrue(progress.riseStalled(150));
        progress.observe(START.east(4), true, 151, 51, false);
        assertTrue(progress.tryAnotherApproach(151));
        progress.reset();
        progress.begin(START, START.west(2), 152);
        assertTrue(progress.tryAnotherApproach(152));
    }

    @Test
    void onlyNewGroundTowardTheWaypointEarnsHorizontalAllowance() {
        progress.begin(START, START.east(500), 0);
        int credit = progress.observe(START.east(10), true, 100, 100, false);
        assertTrue(credit > 0);
        for (int i = 2; i < 30; i++) {
            assertEquals(credit, progress.observe(START.east(i % 2 * 10), true, i * 100, i * 100, false));
        }
        assertTrue(progress.observe(START.east(15), true, 3000, 3000, false) <= credit + 100);
    }

    @Test
    void slowRockCutsEarnTimeOnlyUponReachingANewSupportedLevel() {
        progress.begin(START, null, 0);
        progress.observe(START, true, 0, 0, true);
        int elapsed = 0;
        int credited = 0;
        for (int step = 1; step <= 12; step++) {
            for (int cut = 0; cut < 3; cut++) {
                elapsed += 150;
                progress.bareHandedCut();
                assertEquals(credited, progress.observe(START.up(step - 1), true, elapsed, elapsed, true));
            }
            assertEquals(credited, progress.observe(START.up(step), false, elapsed, elapsed, true));
            elapsed += 8;
            credited = progress.observe(START.up(step), true, elapsed, elapsed, true);
            assertTrue(TaskRunner.effectiveActiveTicks(elapsed, credited) < 1800);
        }
        assertEquals(credited, progress.observe(START.up(11), true, elapsed + 91, elapsed + 91, true));
        assertEquals(credited, progress.observe(START.up(12), true, elapsed + 300, elapsed + 300, true));
    }

    @Test
    void onlyLandedStepsCountAndEvenSteadyExcavationHasALimit() {
        progress.begin(START, START.up(100), 0);
        assertEquals(0, progress.observe(START.up(), false, 40, 40, false));
        assertFalse(progress.advanced(START.up()));
        for (int step = 1; step <= 99; step++) {
            int tick = step * 125;
            int credit = progress.observe(START.up(step), true, tick, tick, false);
            if (step == 99) assertTrue(TaskRunner.effectiveActiveTicks(tick, credit) > 2400);
        }
        assertTrue(progress.advanced(START.up(99)));
    }

    @Test
    void terminalWalkCannotCompleteJustOutsideTheRequestedCell() {
        var step = new Pathfinder.Step(START, START.east(), Pathfinder.MoveKind.WALK, List.of(), List.of(), 4);
        var lip = new Vec3d(.97, START.getY(), .5);
        assertTrue(RouteExecutor.reached(lip, true, step, false, false));
        assertFalse(RouteExecutor.reached(lip, true, step, false, true));
        assertTrue(RouteExecutor.reached(lip.add(.08, 0, 0), true, step, false, true));
    }
}
