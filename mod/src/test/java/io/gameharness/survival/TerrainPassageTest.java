package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

class TerrainPassageTest {
    private static final BlockPos FEET = new BlockPos(0, 63, 0);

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

    @Test void aRiverOrWetRavineDoesNotProveThePlayerIsSurroundedByOcean() {
        assertFalse(TerrainPassage.island(0, 0));
        assertFalse(TerrainPassage.island(6, 2));
        assertFalse(TerrainPassage.island(3, 0));
        assertTrue(TerrainPassage.island(7, 0));
    }

    @Test void openSkyBelowANearbyRimIsNotAnExitAndTheRouteTargetsTheUpperBank() {
        ShoreExit.Probe cliff = p -> {
            if (p.getX() >= 7) return p.getY() == 68 ? SOLID : p.getY() > 68 ? OPEN : BLOCKED;
            return p.getY() == 62 ? SOLID : OPEN;
        };
        assertTrue(TerrainPassage.belowRim(FEET, cliff));
        assertFalse(TerrainPassage.belowRim(FEET.up(6), cliff));
        var passage = new TerrainPassage();
        BlockPos target = passage.select(FEET, 0, true, new SurfaceCourse(), cliff, 1);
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
        BlockPos target = passage.select(FEET, 0, false, course, gap, 1);
        assertNotNull(target);
        assertEquals(63, target.getY());
        assertTrue(target.getX() >= 11);
        passage.failed(target, 10);
        assertNull(passage.select(FEET, 0, false, course, gap, 100));
        assertNotNull(passage.select(FEET, 0, false, course, gap, 1300));
        assertNull(passage.select(FEET, 0, false, course, p -> BLOCKED, 1));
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
