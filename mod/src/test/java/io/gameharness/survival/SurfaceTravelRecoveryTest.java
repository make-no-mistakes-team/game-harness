package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class SurfaceTravelRecoveryTest {
    private static final BlockPos FEET = new BlockPos(0, 64, 0);
    private static final Task EAST = new Task("trip", TaskKind.EXPLORE, "seek:meadow", 150, FEET.east(60), true, "model");
    private static Vec3d at(double x) { return new Vec3d(x + .5, 64, .5); }

    @Test void uninterruptedCrossingCountsForTheJourneyNotForTheDrySurvey() {
        var trip = new ResourceExpedition();
        var survey = new SurfaceSurvey();
        trip.request(EAST, at(0));
        survey.request(150, at(0), EAST.pos());
        for (int tick = 0; tick <= 420; tick++) {
            boolean land = tick <= 20 || tick >= 400;
            Vec3d pos = at(tick * .4);
            trip.observe(pos, land ? "plains" : "river", tick);
            survey.observe(pos, tick, land, 0);
            if (tick == 300) assertEquals(120, trip.netBlocks());
        }
        assertTrue(trip.reached());
        assertEquals(168, trip.netBlocks());
        assertEquals(2, trip.snapshot(true, false, false).biomeChanges());
        assertEquals(16, survey.snapshot().netBlocks());
        assertFalse(survey.reached());
    }

    @Test void resumingAtTheStartCancelsPreviousCreditBeforeTestingTheNewBudget() {
        var trip = new ResourceExpedition();
        var survey = new SurfaceSurvey();
        trip.request(EAST, at(0));
        survey.request(200, at(0), EAST.pos());
        for (int i = 0; i <= 160; i++) {
            trip.observe(at(i), "plains", i);
            survey.observe(at(i), i, true, 0);
        }
        trip.pause();
        survey.pause();
        assertEquals("paused", trip.snapshot(false, false, false).phase());
        trip.request(EAST, at(0));
        survey.request(150, at(0), EAST.pos());
        assertFalse(trip.reached());
        assertFalse(survey.reached());
        for (int i = 0; i <= 7; i++) {
            trip.observe(at(-i), "plains", 300 + i);
            survey.observe(at(-i), 300 + i, true, 0);
        }
        assertEquals(7, trip.netBlocks());
        assertEquals(7, survey.snapshot().netBlocks());
        assertEquals(160, survey.snapshot().bestNetBlocks());
    }

    @Test void skippedTravelAndRelocationCannotEarnBlocksOrBiomeTransitions() {
        var trip = new ResourceExpedition();
        trip.request(EAST, at(0));
        trip.observe(at(0), "plains", 0);
        trip.observe(at(1), "plains", 1);
        trip.observe(at(90), "river", 140);
        trip.observe(at(91), "river", 141);
        trip.observe(at(450), "forest", 142);
        assertEquals(2, trip.netBlocks());
        assertEquals(0, trip.snapshot(true, false, false).biomeChanges());
    }

    @Test void repeatingTheSamePointAfterPassingItIsNotARequestToReverse() {
        var survey = new SurfaceSurvey();
        assertTrue(survey.request(200, at(0), EAST.pos()));
        survey.observe(at(0), 0, true, 0);
        assertFalse(survey.request(500, at(80), EAST.pos().up()));
        assertEquals(0, survey.snapshot().bearingDegrees());
        assertEquals(500, survey.snapshot().targetBlocks());
        assertTrue(survey.request(500, at(80), FEET.west(10)));
        assertEquals(180, survey.snapshot().bearingDegrees());
    }

    @Test void aDeliberateReversalIsNotALoopButANewOutAndBackStillIs() {
        var course = new SurfaceCourse();
        course.orient(0);
        for (int i = 0; i <= 42; i++) course.tick(at(i), i);
        course.orient(Math.PI);
        for (int i = 1; i <= 42; i++) course.tick(at(42 - i), 42 + i);
        assertFalse(course.loopDetected(84));
        for (int i = 1; i <= 42; i++) {
            course.orient(Math.PI);
            course.tick(at(i), 84 + i);
        }
        assertTrue(course.loopDetected(126));
    }

    @Test void freshTasksDoNotFollowAnOldExitOrLosePhysicalBankFailures() {
        var course = new SurfaceCourse();
        course.beginLeg(EAST, at(0), 0);
        course.failedBank(at(0), 0, 1, "no clear launch");
        course.commit(at(0), Math.PI / 2);
        course.tick(at(0), 2);
        course.beginLeg(EAST, at(0), 3);
        assertTrue(course.committed());
        var food = new Task("food", TaskKind.GATHER_FOOD, "food", 3, null, true, "model");
        course.beginLeg(food, at(0), 4);
        assertFalse(course.committed());
        assertFalse(course.selecting());
        assertFalse(course.allowsWater(at(0), 0, 5));
    }

    @Test void disprovedLocalApproachIsNotTheNextDetour() {
        var course = new SurfaceCourse();
        course.failedPassage(at(0), 0, 1);
        assertTrue(course.selecting());
        assertFalse(course.allows(at(0), .1, 2));
        assertTrue(course.allows(at(0), Math.PI / 2, 2));
        assertTrue(course.allows(at(18), 0, 100), "a different stretch of bank is a new approach");
    }

    @Test void useAnObservedShortRiseBeforeRoutingAroundTheHill() {
        var passage = new TerrainPassage();
        var course = new SurfaceCourse();
        ShoreExit.Probe hill = p -> {
            if (p.getX() >= 1 && p.getX() <= 3 && p.getZ() == 0) return p.getY() < 66 ? SOLID : OPEN;
            return p.getY() < 64 ? SOLID : OPEN;
        };
        var crest = passage.select(FEET, 0, null, false, course, hill, 1);
        assertEquals(FEET.east(2).up(2), crest);
        assertNotEquals(crest, passage.select(FEET, 0, null, false, course,
            p -> p.equals(crest.up()) ? BLOCKED : hill.at(p), 2));
        passage.failed(crest, 3);
        assertNotEquals(crest, passage.select(FEET, 0, null, false, course, hill, 4));
    }

    @Test void aSmallPoolCannotSendTheSwimmerRoundTheSameFourCells() {
        var exit = new ShoreExit();
        ShoreExit.Probe pool = p -> {
            if (p.getX() < 0 || p.getZ() < 0 || p.getX() > 1 || p.getZ() > 1) return BLOCKED;
            return p.getY() <= 64 ? WATER : OPEN;
        };
        BlockPos water = FEET;
        var visited = new java.util.HashSet<BlockPos>();
        for (int tick = 1; tick <= 50; tick++) {
            var step = exit.tick(Vec3d.ofCenter(water), true, false, tick, 0, pool);
            assertTrue(step.jump());
            if (step.target() == null) continue;
            visited.add(water);
            water = step.target();
            assertFalse(visited.contains(water), "replayed water tile instead of looking for an exit");
        }
        BlockPos bank = water.east().up();
        var step = exit.tick(Vec3d.ofCenter(water), true, false, 51, 0,
            p -> p.equals(bank.down()) ? SOLID : p.equals(bank) || p.equals(bank.up()) ? OPEN : pool.at(p));
        assertEquals(bank, step.target());
    }

    @Test void switchingTasksDoesNotReopenAFailedStepButGainingHeightDoes() {
        var course = new SurfaceCourse();
        course.beginLeg(EAST, at(0), 0);
        course.failedPassage(at(0), 0, 1);
        var other = new Task("other", TaskKind.EXPLORE, "lava", 200, null, true, "model");
        course.beginLeg(other, at(0), 10);
        assertFalse(course.selecting());
        assertFalse(course.allows(at(1), 0, 11));
        assertTrue(course.allows(at(1).add(0, 2, 0), 0, 11));
        assertTrue(course.allows(at(1), 0, 300));
    }

    @Test void pausedRelocationsCannotResurrectCancelledTravel() {
        var trip = new ResourceExpedition();
        trip.request(EAST, at(0));
        trip.observe(at(0), "plains");
        trip.observe(at(40), "plains");
        trip.pause();
        trip.observe(at(100), "plains");
        trip.observe(at(50), "plains");
        assertEquals(10, trip.netBlocks());
        trip.pause();
        trip.request(EAST, at(50));
        assertEquals(10, trip.netBlocks(), "standing still on a break cannot erase genuine reverse travel");
        trip.observe(at(50), "plains");
        trip.observe(at(0), "plains");
        assertEquals(0, trip.netBlocks());
        trip.pause();
        trip.request(EAST, at(-100));
        assertEquals(0, trip.netBlocks());
        trip.observe(at(-100), "plains");
        trip.observe(at(-101), "plains");
        assertEquals(1, trip.netBlocks());
    }

    @Test void retracingOnRequestIsProductiveWithoutCountingAsFreshTerrainOrDistance() {
        var survey = new SurfaceSurvey();
        survey.request(500, at(0), EAST.pos());
        for (int i = 0; i <= 160; i++) survey.observe(at(i), i, true, 0);
        survey.request(500, at(160), FEET.west());
        for (int i = 1; i <= 400; i++) survey.observe(at(160 - i * .25), 160 + i, true, 0);
        var state = survey.snapshot();
        assertEquals(60, state.netBlocks());
        assertEquals(160, state.bestNetBlocks());
        assertFalse(state.newTerrainRecently());
        assertEquals(0, state.secondsWithoutGain());
    }

    @Test void anObservedHeadCutCanMakeOneStairWithoutInventingAnUpperLanding() {
        var passage = new TerrainPassage();
        var course = new SurfaceCourse();
        var face = FEET.east();
        ShoreExit.Probe wall = p -> {
            if (p.equals(face) || p.equals(face.up())) return SOLID;
            if (p.equals(face.up(2)) || p.equals(FEET.up(2))) return OPEN;
            return BLOCKED;
        };
        assertEquals(face.up(), passage.select(FEET, 0, null, false, course, wall, 1));
        assertNull(passage.select(FEET, 0, null, false, course, p -> p.equals(face.up(2)) ? WATER : wall.at(p), 2));
        passage.rejectedRoute(FEET, face.up(), 3);
        assertNull(passage.select(FEET, 0, null, false, course, wall, 4));
        assertFalse(passage.avoids(FEET.north(3), 4));
    }

    @Test void driftAcrossTheMiddleOfTheBoatKeepsTheRecoveryLookOnOneSide() {
        Vec3d hull = at(0);
        Vec3d first = BoatCrossing.recoveryAim(at(-.1), hull, 0);
        Vec3d second = BoatCrossing.recoveryAim(at(.1), hull, 0);
        assertTrue(first.x > at(-.1).x && second.x > at(.1).x);
        assertTrue(BoatCrossing.hull(hull).contains(first));
        assertEquals(hull, BoatCrossing.recoveryAim(at(2), hull, 0));
    }

    @Test void backingOutOfABlindPocketIsShortAndNotASecondExpedition() {
        var course = new SurfaceCourse();
        course.confined(at(0));
        assertFalse(course.canBackOut());
        for (int i = 0; i < 15; i++) course.advance(at(0));
        assertTrue(course.canBackOut());
        course.commit(at(0), Math.PI, 0);
        assertTrue(course.backingOut());
        course.advance(at(-6));
        assertTrue(course.selecting());
        assertFalse(course.allows(at(-6), Math.PI, 80));
        assertTrue(course.allows(at(-6), Math.PI / 2, 80));
    }

    @Test void aFlankRejoinsTheRequestedDirectionOnlyOnClearNewGround() {
        var course = new SurfaceCourse();
        course.failedBank(at(0), Math.PI / 2, 1, "no launch");
        course.commit(at(0), 0);
        ShoreExit.Probe flat = p -> p.getY() < 64 ? SOLID : OPEN;
        assertFalse(course.rejoin(at(4), Math.PI / 2, 30, flat));
        assertFalse(course.rejoin(at(15), Math.PI / 2, 90, p -> p.getZ() == 2 ? BLOCKED : flat.at(p)));
        assertTrue(course.rejoin(at(15), Math.PI / 2, 91, flat));
        assertFalse(course.committed());
        assertTrue(course.excludesLaunch(at(0), 92));
    }

    @Test void aSlowWaterlineCutKeepsItsProgressAndThenClimbsTheSameLip() {
        var exit = new ShoreExit();
        Vec3d pos = Vec3d.ofCenter(FEET);
        BlockPos lip = FEET.east().up();
        ShoreExit.Probe wall = p -> p.getX() > 0 ? SOLID : BLOCKED;
        for (int tick = 1; tick <= 160; tick++) {
            var step = exit.tick(pos, true, false, tick, 0, wall);
            assertEquals(lip.up(), step.cut());
            exit.cutting(step.cut(), tick, tick / 170f);
        }
        assertEquals(lip, exit.tick(pos, true, false, 161, 0, p -> p.equals(lip.up()) ? OPEN : wall.at(p)).cut());
        var climb = exit.tick(pos, true, false, 162, 0, p -> p.equals(lip.up()) || p.equals(lip) ? OPEN : wall.at(p));
        assertEquals(lip, climb.target());
        assertNull(climb.cut());
    }
}
