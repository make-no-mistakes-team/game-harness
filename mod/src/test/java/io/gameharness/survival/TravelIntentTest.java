package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class TravelIntentTest {
    @Test void aPitchCheckNeverTurnsBackToAnOldStance() {
        for (float from : new float[]{-214, -178, 165, 214}) {
            var motion = new CameraMotion();
            float yaw = 1182.2f;
            motion.observe(Vec3d.ZERO, yaw - from);
            assertEquals(yaw, motion.scanYaw(yaw, yaw), .001);
            assertEquals(yaw, motion.scanYaw(yaw, yaw - 360), .001);
        }
    }

    @Test void inspectNearTheBottomOfTheViewThenCenterAnUnresolvedStep() {
        var motion = new CameraMotion();
        float yaw = 26, pitch = 4;
        motion.inspectFooting(yaw, pitch, 63, 69, 1);
        assertTrue(Math.abs(motion.travelYaw - 63) < 47);
        assertTrue(Math.abs(motion.travelPitch - 69) < 31);
        assertTrue(motion.travelPitch < 50);
        for (int tick = 2; tick < 24; tick++) {
            motion.inspectFooting(yaw, pitch, 63, 69, tick);
            motion.aim(yaw, pitch, motion.travelYaw, motion.travelPitch, Motor.LookMode.NORMAL, true, tick, 0x7f7f);
            motion.step(motion.targetYaw - yaw, motion.targetPitch - pitch, .05);
            yaw += (float) motion.yawStep;
            pitch += (float) motion.pitchStep;
        }
        assertTrue(Math.hypot(yaw - 63, pitch - 69) < 1.7);
        motion.aim(yaw, pitch, -80, 85, Motor.LookMode.COMBAT, false, 24, 0x7f7f);
        motion.releaseUnclaimedTravel(24);
        assertTrue(motion.active);
        assertEquals(-80, motion.targetYaw);
        assertEquals(85, motion.targetPitch);
    }

    @Test void resumeFromTheAchievedAngleWhenTheCourseIsAlreadyInView() {
        var motion = new CameraMotion();
        motion.observe(Vec3d.ZERO, 15);
        motion.inspectFooting(15, 8, 24, 68, 1);
        motion.aim(15, 8, motion.travelYaw, motion.travelPitch, Motor.LookMode.NORMAL, true, 1, 0x8080);
        motion.focusTravel(Vec3d.ZERO, 15, 18, 9.5f, 6, 2, 0x808080);
        motion.resumeCourse(15, 18, 2);
        assertEquals(15, motion.travelYaw);
        assertEquals(18, motion.travelPitch);
        motion.aim(15, 18, 15, 18, Motor.LookMode.NORMAL, true, 2, 0x8080);
        for (int tick = 3; tick < 15; tick++) {
            motion.focusTravel(Vec3d.ZERO, 15, 17, 9.5f, 6, tick, 0x808080);
            motion.resumeCourse(15, 18, tick);
            assertEquals(15, motion.travelYaw, .01);
            assertEquals(18, motion.travelPitch, .01);
        }
    }

    @Test void liftTheViewBeforeReachingTheNextVantageOnAClimb() {
        var motion = new CameraMotion();
        motion.focusTravel(Vec3d.ZERO, 0, 0, Motor.gradePitch(0), 8, 1, 0x808080);
        float level = motion.travelPitch;
        motion.focusTravel(new Vec3d(0, 0, .3), 0, 0, Motor.gradePitch(1), 8, 2, 0x808080);
        assertTrue(motion.travelPitch < level - 5);
    }

    @Test void aSingleSideStepCannotRedirectTheViewButASustainedCornerCan() {
        var motion = new CameraMotion();
        motion.focusTravel(Vec3d.ZERO, 0, 0, 9, 8, 1, 0x808080);
        motion.focusTravel(Vec3d.ZERO, 0, 65, 9, 8, 2, 0x808080);
        assertEquals(0, motion.travelYaw, .1);
        motion.focusTravel(Vec3d.ZERO, 0, 66, 9, 8, 3, 0x808080);
        assertEquals(66, motion.travelYaw, .1);
        motion.focusTravel(Vec3d.ZERO, 0, 0, 32, 8, 4, 0x808080);
        assertTrue(motion.travelPitch > 29, "do not filter away an exposed drop");
        assertTrue(Motor.gradePitch(-1) > 17);
        assertTrue(Motor.gradePitch(1) < 5);
        assertTrue(Math.abs(MathHelper.wrapDegrees(motion.travelYaw)) < 5);
    }
}
