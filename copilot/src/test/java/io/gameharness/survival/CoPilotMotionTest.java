package io.gameharness.survival;

import net.minecraft.util.math.Vec3d;
import io.gameharness.survival.CoPilotCamera.Risk;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CoPilotMotionTest {
    @Test void simultaneousAxesHaveTheVanillaYawConventionAndDoNotGainDiagonalSpeed() {
        var forward = new CoPilotMotion.Axes(1, 0).direction(0);
        var right = new CoPilotMotion.Axes(0, 1).direction(0);
        assertEquals(1, forward.z, .0001);
        assertEquals(-1, right.x, .0001);
        assertEquals(1, new CoPilotMotion.Axes(1, 1).direction(91).length(), .0001);
        assertEquals(Vec3d.ZERO, new CoPilotMotion.Axes(0, 0).direction(120));
    }

    @Test void sustainedForwardCannotBeTurnedThroughAnUnlimitedCircle() {
        var axes = new CoPilotMotion.Axes(1, 0);
        float yaw = 0;
        for (int i = 0; i < 100; i++) yaw = CoPilotMotion.constrainedYaw(yaw, 110, 0, axes, true, false, false);
        assertEquals(28, yaw, .001);
        assertEquals(0, CoPilotMotion.constrainedYaw(0, 110, 0, axes, true, true, false));
        assertEquals(0, CoPilotMotion.constrainedYaw(0, 110, 0, axes, true, false, true));
    }

    @Test void sidesteppingAndReversingKeepTheCaptainsHeading() {
        for (var axes : new CoPilotMotion.Axes[]{new CoPilotMotion.Axes(-1, 0), new CoPilotMotion.Axes(1, 1)}) {
            float yaw = 0;
            for (int i = 0; i < 100; i++) yaw = CoPilotMotion.constrainedYaw(yaw, 110, 0, axes, true, false, false);
            assertEquals(8, yaw, .001);
        }
        assertEquals(20, CoPilotMotion.constrainedYaw(20, 130, 20, new CoPilotMotion.Axes(0, 0), true, false, false));
        assertEquals(130, CoPilotMotion.constrainedYaw(20, 130, 20, new CoPilotMotion.Axes(0, 0), false, false, false));
    }

    @Test void trajectoryAccountsForMomentumAndRotatingTheHeldAxes() {
        var axes = new CoPilotMotion.Axes(1, 0);
        Vec3d straight = CoPilotMotion.projectedTravel(axes, 0, new Vec3d(0, 0, .2));
        Vec3d turn = CoPilotMotion.projectedTravel(axes, 90, new Vec3d(0, 0, .2));
        assertTrue(straight.z > 1);
        assertEquals(0, straight.x, .0001);
        assertTrue(turn.x < -.5);
        assertTrue(turn.z > 0);
        assertEquals(20, CoPilotMotion.difference(-170, 170), .001);
    }

    @Test void lettingGoDoesNotReinterpretCoastingAsPermissionToTurn() {
        var released = new CoPilotMotion.Axes(0, 0);
        assertEquals(14, CoPilotMotion.constrainedYaw(14, -90, 14, released, true, false, false));
        Vec3d drift = CoPilotMotion.projectedTravel(released, 140, new Vec3d(.1, -.2, .2));
        assertEquals(.6, drift.x, .0001);
        assertEquals(1.2, drift.z, .0001);
    }

    @Test void surveyingCoversTheUnseenRearThenStopsWithoutPeriodicSpinning() {
        boolean[] seen = new boolean[12];
        seen[0] = true;
        float yaw = 0;
        int inspected = 0;
        while (true) {
            int next = CoPilotMotion.nextSurvey(seen, yaw, ignored -> 3);
            if (next < 0) break;
            assertFalse(seen[next]);
            seen[next] = true;
            yaw = next * 30f;
            assertTrue(++inspected < 12);
        }
        assertEquals(11, inspected);
        assertTrue(seen[6]);
        assertEquals(-1, CoPilotMotion.nextSurvey(seen, yaw, ignored -> 3));
        assertNotEquals(-1, CoPilotMotion.nextSurvey(new boolean[12], yaw, ignored -> 3));
    }

    @Test void unobservedCorridorCellsDoNotLookSafeOrThrow() {
        assertEquals(CoPilotCamera.Risk.UNKNOWN, CoPilotCamera.observedRisk(null, null, null));
    }

    @Test void aStillPlayerCanAimAtACeilingOrAReachableCellBelow() {
        assertEquals(-89.5f, CoPilotMotion.pitch(-90, false, false));
        assertEquals(89.5f, CoPilotMotion.pitch(90, false, false));
        assertEquals(-18, CoPilotMotion.pitch(-90, true, false));
        assertEquals(30, CoPilotMotion.pitch(90, true, false));
    }

    @Test void inspectingAnUnknownFloorPreservesBothVanillaYawValues() {
        var before = new CoPilotMotion.Yaw(42, 40);
        var residualMotion = new CoPilotMotion.Yaw(44, 42);
        assertEquals(before, CoPilotMotion.frameYaw(before, residualMotion, true));
        assertEquals(residualMotion, CoPilotMotion.frameYaw(before, residualMotion, false));
        assertEquals(32, CoPilotMotion.pitch(-10, true, true));
        assertEquals(42, CoPilotMotion.pitch(85, true, true));
        var axes = new CoPilotMotion.Axes(1, 1);
        var kept = CoPilotMotion.frameYaw(before, residualMotion, true);
        assertEquals(axes.direction(before.current()), axes.direction(kept.current()));
    }

    @Test void observedStepDownMustHaveSupportAndNeverOverrideALavaWarning() {
        assertEquals(Risk.CLEAR, CoPilotCamera.landingRisk(Risk.EDGE, Risk.CLEAR));
        assertEquals(Risk.EDGE, CoPilotCamera.landingRisk(Risk.EDGE, Risk.EDGE));
        assertEquals(Risk.EDGE, CoPilotCamera.landingRisk(Risk.EDGE, Risk.UNKNOWN));
        assertEquals(Risk.EDGE, CoPilotCamera.landingRisk(Risk.EDGE, Risk.OBSTACLE));
        assertEquals(Risk.HAZARD, CoPilotCamera.landingRisk(Risk.HAZARD, Risk.CLEAR));
        assertEquals(Risk.HAZARD, CoPilotCamera.landingRisk(Risk.EDGE, Risk.HAZARD));
    }

    @Test void inspectingAnEdgeFromRestCannotSteerThePlayerOverIt() {
        assertFalse(CoPilotCamera.blocksHeading(CoPilotCamera.Risk.EDGE, true, false));
        assertTrue(CoPilotCamera.blocksHeading(CoPilotCamera.Risk.EDGE, true, true));
        assertTrue(CoPilotCamera.blocksHeading(CoPilotCamera.Risk.EDGE, false, false));
        assertTrue(CoPilotCamera.blocksHeading(CoPilotCamera.Risk.HAZARD, true, false));
    }

    @Test void standingLooksAheadBeforeOfferingANewForwardCourse() {
        Vec3d next = CoPilotMotion.warningTravel(new CoPilotMotion.Axes(0, 0), 90, Vec3d.ZERO, false, true);
        assertTrue(next.x < -3);
        assertEquals(0, next.z, .0001);
        assertTrue(CoPilotMotion.corridorSamples(new Vec3d(.5, 65, .5), next, false).stream().anyMatch(p -> p.x < -2));
    }

    @Test void jumpingChecksTheWiderLandingAndSamplesTheBoundaryBetweenEndpoints() {
        Vec3d jump = CoPilotMotion.warningTravel(new CoPilotMotion.Axes(1, 1), 0, new Vec3d(0, .4, .22), true, false);
        assertTrue(jump.horizontalLength() >= 4.1999);
        var origin = new Vec3d(.5, 65, .5);
        var samples = CoPilotMotion.corridorSamples(origin, new Vec3d(0, 0, 4.2), true);
        assertTrue(samples.stream().anyMatch(p -> p.x < 0));
        assertTrue(samples.stream().anyMatch(p -> p.x > 1));
        assertTrue(samples.stream().anyMatch(p -> p.z > 2 && p.z < 2.4));
        assertTrue(samples.stream().anyMatch(p -> p.z >= 4.6));
    }
}
