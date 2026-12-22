package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class TravelIntentTest {
    @Test void nearWaypointCannotRenewAcrossAWeaponTurnOrAControlGap() {
        for (var mode : Motor.LookMode.values()) {
            var m = new CameraMotion();
            var p = Vec3d.ZERO;
            m.observe(p, 0);
            assertTrue(m.followCourse(p, 0, 0, 90, 8, 1.1, false, 1, 41));
            m.aim(0, 0, m.travelYaw, m.travelPitch, Motor.LookMode.NORMAL, true, 1, 41);
            assertTrue(m.followCourse(p.add(-.2, 0, 0), 0, 0, 90, 8, .7, false, 2, 42));
            assertEquals(0, m.travelYaw, "a short step cannot start a side turn");
            m.aim(0, 0, -60, -8, mode, false, 2, 43);
            assertFalse(m.followCourse(p.add(-.4, 0, 0), 0, 0, 90, 8, .4, false, 3, 44));
            m.releaseUnclaimedTravel(3);
            assertEquals(-60, m.targetYaw);
            assertTrue(m.active);
            m.stop();
            assertFalse(m.followCourse(p.add(-.6, 0, 0), 0, 0, 90, 8, .3, false, 4, 45));
        }
    }

    @Test void shortWaypointsCanConfirmAReturnWithoutResettingEveryStride() {
        for (double[] cadence : new double[][]{{.05}, {.05, .003, .027, .004}, {1. / 60}, {1. / 144}}) {
            for (float direction : new float[]{-1, 1}) {
                var m = new CameraMotion();
                var rng = new java.util.SplittableRandom(3234);
                float yaw = 71 * direction, pitch = 10;
                double time = 0;
                int frame = 0;
                for (int tick = 0; tick < 25; tick++) {
                    var pos = new Vec3d(direction * .2 * tick, 33, 0);
                    m.observe(pos, yaw);
                    long sample = rng.nextLong();
                    double distance = 1.15 - .2 * (tick % 5);
                    if (m.followCourse(pos, yaw, pitch, -90 * direction, 10, distance, false, tick, sample))
                        m.aim(yaw, pitch, m.travelYaw, m.travelPitch, Motor.LookMode.NORMAL, true, tick, sample);
                    m.releaseUnclaimedTravel(tick);
                    while (time < (tick + 1) * .05 - 1e-8) {
                        double dt = cadence[frame++ % cadence.length];
                        time += dt;
                        if (!m.active) continue;
                        m.step(m.yawError(yaw, m.targetYaw), m.targetPitch - pitch, dt);
                        yaw += (float) m.yawStep;
                        pitch += (float) m.pitchStep;
                    }
                    if (tick < 4) assertEquals(71 * direction, yaw, 5, "a single backstep should not turn around");
                }
                assertEquals(0, MathHelper.wrapDegrees(yaw + 90 * direction), 8);
                m.releaseUnclaimedTravel(25);
                assertFalse(m.active);
            }
        }
    }

    @Test void aStationaryPlayerOrAChangedLaneCannotRenewAStaleLook() {
        for (var pos : new Vec3d[]{Vec3d.ZERO, new Vec3d(.2, 0, 0), new Vec3d(0, 0, -.2)}) {
            var m = new CameraMotion();
            assertFalse(m.followCourse(pos, 120, 0, 0, 10, .45, false, 1, 27));
            assertTrue(m.followCourse(Vec3d.ZERO, 120, 0, 0, 10, 1.2, false, 2, 27));
            m.aim(120, 0, m.travelYaw, m.travelPitch, Motor.LookMode.NORMAL, true, 2, 27);
            assertFalse(m.followCourse(pos, 120, 0, 0, 10, .5, false, 3, 27));
            m.releaseUnclaimedTravel(3);
            assertFalse(m.active);
        }
    }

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
