package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

class TerrainPassageTest {
    private static final BlockPos FEET = new BlockPos(0, 63, 0);

    @Test void observedDownhillStepsOfferAWayAroundARidgeButNotOffACliffOrIntoARavine() {
        var passage = new TerrainPassage();
        var course = new SurfaceCourse();
        ShoreExit.Probe slope = p -> {
            if (p.getZ() != 0 || p.getX() < 0 || p.getX() > 5) return BLOCKED;
            return p.getY() < FEET.getY() - Math.min(2, p.getX()) ? SOLID : OPEN;
        };
        var landing = passage.select(FEET, 0, null, false, course, slope, 1);
        assertNotNull(landing);
        assertEquals(FEET.getY() - 2, landing.getY());
        assertTrue(landing.getX() > 1);
        assertNull(passage.select(FEET, 0, null, true, course, slope, 2));
        assertNull(passage.select(FEET, Math.PI, null, false, course, slope, 3));
        for (var hazard : new ShoreExit.Cell[] { WATER, BLOCKED }) {
            assertNull(passage.select(FEET, 0, null, false, course,
                p -> p.equals(FEET.east().down(2)) ? hazard : slope.at(p), 4));
        }
        assertNull(passage.select(FEET, 0, null, false, course,
            p -> p.getX() >= 1 && p.getY() < FEET.getY() - 4 ? SOLID : OPEN, 5));
    }

    @Test void shortRepeatedForaysAroundTheRimTriggerAnEscapeEvenWithoutALongExcursion() {
        var course = new SurfaceCourse();
        int tick = 0;
        for (int lap = 0; lap < 2; lap++) {
            for (int i = 0; i < 4; i++) {
                int x = i == 1 || i == 2 ? 12 : 0;
                int z = i < 2 ? 0 : 9;
                course.tick(new Vec3d(x, 63, z), tick += 55);
            }
        }
        course.tick(new Vec3d(0, 63, 0), tick);
        assertTrue(course.loopDetected(tick));
        assertTrue(course.selecting());
        assertTrue(course.headingScore(new Vec3d(0, 63, 0), Math.PI) > course.headingScore(new Vec3d(0, 63, 0), 0));
    }

    @Test void repeatedFiveBlockOutAndBackTripsWithoutAnEscapeCountAsOneLoop() {
        var course = new SurfaceCourse();
        int tick = 0;
        for (int lap = 0; lap < 8; lap++) {
            for (int x = 0; x < 5; x++) course.tick(new Vec3d(x, 65, 0), tick += 4);
            for (int x = 5; x > 0; x--) course.tick(new Vec3d(x, 65, 0), tick += 4);
        }
        assertTrue(course.loopDetected(tick));
        assertEquals(1, course.snapshot().loops());
    }

    @Test void aRiverOrWetRavineDoesNotProveThePlayerIsSurroundedByOcean() {
        assertFalse(TerrainPassage.island(0, 0));
        assertFalse(TerrainPassage.island(6, 2));
        assertFalse(TerrainPassage.island(3, 0));
        assertTrue(TerrainPassage.island(7, 0));
    }

    @Test void aSunlitStepDoesNotEndAnAscentWithoutRoomToLeaveTheShaft() {
        var ledge = new BlockPos(0, 55, 0);
        // A narrow path cut in a vertical wall. The upper ground is too
        // high to appear in the remembered rim samples.
        ShoreExit.Probe cliff = p -> p.getX() < 0 ? SOLID : p.getX() == 0 && p.getY() == 54 ? SOLID : OPEN;
        assertTrue(TerrainPassage.belowRim(ledge, cliff));
        ShoreExit.Probe valley = p -> p.getY() == 54 ? SOLID : OPEN;
        assertFalse(TerrainPassage.belowRim(ledge, valley));
        ShoreExit.Probe bank = p -> p.getX() < 0 ? WATER : valley.at(p);
        assertFalse(TerrainPassage.belowRim(ledge, bank));
    }

    @Test void openSkyBelowANearbyRimIsNotAnExitAndTheRouteTargetsTheUpperBank() {
        ShoreExit.Probe cliff = p -> {
            if (p.getX() >= 7) return p.getY() == 68 ? SOLID : p.getY() > 68 ? OPEN : BLOCKED;
            return p.getY() == 62 ? SOLID : OPEN;
        };
        assertTrue(TerrainPassage.belowRim(FEET, cliff));
        assertFalse(TerrainPassage.belowRim(FEET.up(6), cliff));
        var passage = new TerrainPassage();
        BlockPos target = passage.select(FEET, 0, null, true, new SurfaceCourse(), cliff, 1);
        assertNotNull(target);
        assertTrue(target.getX() >= 7 && target.getY() == 69);
    }

    @Test void aimAcrossTheGapAtObservedGroundNotTheRavineBottomOrAnUnseenFloor() {
        var passage = new TerrainPassage();
        var course = new SurfaceCourse();
        ShoreExit.Probe gap = p -> {
            if (p.getX() >= 11 && p.getX() <= 14 && Math.abs(p.getZ()) <= 2)
                return p.getY() == 62 ? SOLID : OPEN;
            if (p.getX() < 0) return BLOCKED;
            return p.getY() == 49 ? SOLID : OPEN;
        };
        BlockPos target = passage.select(FEET, 0, null, false, course, gap, 1);
        assertNotNull(target);
        assertEquals(63, target.getY());
        assertTrue(target.getX() >= 11);
        passage.failed(target, 10);
        assertNull(passage.select(FEET, 0, null, false, course, gap, 100));
        assertNotNull(passage.select(FEET, 0, null, false, course, gap, 1300));
        assertNull(passage.select(FEET, 0, null, false, course, p -> BLOCKED, 1));
    }

    @Test void aLocalClimbCannotTakeAnEastboundWaypointBackUpTheWestBank() {
        var course = new SurfaceCourse();
        var passage = new TerrainPassage();
        var destination = FEET.east(4).up().north();
        var previous = FEET.west(5).up(4);
        course.confined(Vec3d.ofBottomCenter(FEET));
        course.commit(Vec3d.ofBottomCenter(FEET), Math.PI);
        double direct = Math.atan2(-1, 4);
        course.orient(direct);
        ShoreExit.Probe westOnly = p -> p.equals(previous.down()) ? SOLID : OPEN;
        assertNull(passage.select(FEET, direct, destination, true, course, westOnly, 30));
        ShoreExit.Probe both = p -> p.equals(destination.down()) ? SOLID : westOnly.at(p);
        assertEquals(destination, passage.select(FEET, direct, destination, true, course, both, 31));
    }

    @Test void aSouthboundSurveyDoesNotClimbBackNorthEvenWhenSeekingAnExit() {
        var course = new SurfaceCourse();
        course.confined(Vec3d.ofBottomCenter(FEET));
        var passage = new TerrainPassage();
        ShoreExit.Probe highBank = p -> p.getZ() < -3 && p.getY() == 70 ? SOLID : OPEN;
        assertNull(passage.select(FEET, Math.PI / 2, null, true, course, highBank, 30));
        ShoreExit.Probe river = p -> p.getZ() == 10 && p.getY() == 62 ? SOLID : highBank.at(p);
        assertEquals(10, passage.select(FEET, Math.PI / 2, null, true, course, river, 31).getZ());
    }

    @Test void reachingAnIntermediateLedgeRetiresBothEndsButNotFreshGround() {
        var passage = new TerrainPassage();
        BlockPos ledge = FEET.west(5).up(4);
        ShoreExit.Probe bank = p -> p.equals(ledge.down()) || p.equals(FEET.down()) ? SOLID : OPEN;
        assertEquals(ledge, passage.select(FEET, Math.PI, null, false, new SurfaceCourse(), bank, 1));
        passage.begin(FEET, ledge, 1);
        passage.arrived(50);
        passage.clear(); // A new task has arrived back at the approach.
        assertNull(passage.select(FEET, Math.PI, null, false, new SurfaceCourse(), bank, 950));
        assertTrue(passage.avoids(ledge.south(), 950));
        assertTrue(passage.avoids(FEET, 950));
        assertFalse(passage.avoids(ledge.west(6), 950));
        assertFalse(passage.avoids(ledge, 1300));
    }

    @Test void buildingAndUphillMovementAreProgressButSidewaysOscillationIsNot() {
        var passage = new TerrainPassage();
        passage.begin(FEET, FEET.east(10).up(3), 0);
        for (int i = 1; i <= 3; i++) assertTrue(passage.advancing(FEET.up(i), i * 70));
        assertTrue(passage.advancing(FEET.up(3).east(1), 280));
        assertTrue(passage.advancing(FEET.up(3), 320));
        assertFalse(passage.advancing(FEET.up(3).east(1), 415));
    }
}
