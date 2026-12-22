package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class SurveyViewTest {
    @Test void travelKeepsItsHeadingAndAnExplicitSurveyCanTakeOver() {
        var survey = new Motor.Survey(172);
        for (int tick = 0; tick < 22; tick++) {
            var pos = new Vec3d(0, 0, tick * .24);
            survey.look(pos, 0, 8, 0, 8, 42, 7, Motor.LookMode.NORMAL, tick, tick, true);
            assertEquals(0, survey.yaw, "do not turn away on the first stride");
        }
        survey.look(new Vec3d(0, 0, 5.3), 0, 8, 0, 8, 42, 7, Motor.LookMode.SCAN, 22, 22, true);
        assertTrue(Math.abs(survey.yaw) > 20);
        survey.look(new Vec3d(0, 0, 5.3), 112, 6, 112, 6, 42, 7, Motor.LookMode.SCAN, 23, 31, true);
        assertTrue(Math.abs(survey.yaw - 112) < 42, "a local counter cannot hide an interruption");
    }

    @Test void aShortCheckReadsANewSideAndALongerOneCanSettleAfterBoth() {
        for (int seed = 0; seed < 80; seed++) {
            var survey = new Motor.Survey(seed);
            var camera = new CameraMotion();
            float yaw = 173, pitch = 12;
            camera.observe(Vec3d.ZERO, yaw);
            double low = 0, high = 0;
            for (int tick = 0; tick < 120; tick++) {
                boolean arrived = Motor.angleDist(camera.targetYaw, camera.targetPitch, yaw, pitch) < 5;
                survey.look(Vec3d.ZERO, yaw, pitch, yaw, 12, 48, 9, Motor.LookMode.SCAN, tick, tick, arrived);
                float goal = camera.scanYaw(yaw, survey.yaw);
                assertTrue(Math.abs(MathHelper.wrapDegrees(goal - 173)) <= 48);
                assertTrue(Math.abs(survey.pitch - 12) <= 9);
                camera.aim(yaw, pitch, goal, survey.pitch, Motor.LookMode.SCAN, false, tick, seed * 17L + tick);
                for (double dt : new double[]{.046, .004}) {
                    camera.step(camera.yawError(yaw, goal), survey.pitch - pitch, dt);
                    yaw += (float) camera.yawStep;
                    pitch += (float) camera.pitchStep;
                }
                low = Math.min(low, yaw - 173);
                high = Math.max(high, yaw - 173);
                if (tick == 9) assertTrue(Math.max(high, -low) >= 20, "a ten-tick check must leave the middle");
                if (tick >= 80) assertEquals(0, Math.hypot(camera.yawStep, camera.pitchStep));
            }
            assertTrue(low < -20 && high > 20);
            assertEquals(173, yaw, .4);
        }
    }

    @Test void aNewScopeOrMenuReturnCannotReapplyThePreviousFlank() {
        var survey = new Motor.Survey(42);
        survey.look(Vec3d.ZERO, 15, 12, 15, 12, 68, 12, Motor.LookMode.SCAN, 1, 15, true);
        float side = survey.yaw;
        assertTrue(Math.abs(side - 15) > 35);
        survey.look(Vec3d.ZERO, side, 12, side, 4, 14, 4, Motor.LookMode.SCAN, 2, 16, true);
        assertEquals(side, survey.yaw);
        assertEquals(4, survey.pitch);
        survey.clear();
        survey.look(Vec3d.ZERO, 130, 10, 130, 10, 14, 4, Motor.LookMode.SCAN, 3, 17, true);
        assertEquals(130, survey.yaw);
    }

    @Test void aLookDownAtALipMustAcquireTheRequestedGradeBeforeSweeping() {
        var survey = new Motor.Survey(67);
        for (int tick = 0; tick < 30; tick++) {
            survey.look(Vec3d.ZERO, -20, 2, 45, 54, 65, 10, Motor.LookMode.SCAN, tick, tick, false);
            assertEquals(45, survey.yaw);
            assertEquals(54, survey.pitch);
        }
        survey.look(Vec3d.ZERO, 45, 54, 45, 79, 22, 6, Motor.LookMode.SCAN, 30, 30, true);
        assertEquals(45, survey.yaw);
        assertEquals(79, survey.pitch);
    }
}
