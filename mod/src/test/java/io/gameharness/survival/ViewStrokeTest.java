package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

final class ViewStrokeTest {
    @Test void aShortRenderAfterALongFrameCannotReleaseACappedTurnAllAtOnce() {
        var rng = new SplittableRandom(782);
        double[] frames = {.033, .048, .005, .033, .045, .003, .021, .033, .025};
        for (var mode : new Motor.LookMode[]{Motor.LookMode.NORMAL, Motor.LookMode.SCAN, Motor.LookMode.FINE}) {
            for (int i = 0; i < 96; i++) {
                var motion = new CameraMotion();
                motion.aim(0, 0, 118, 14, mode, mode == Motor.LookMode.NORMAL, 0, rng.nextLong());
                double yaw = 0, pitch = 0, previous = 0;
                for (int frame = 0; frame < 36; frame++) {
                    double dt = frames[frame % frames.length];
                    motion.step(118 - yaw, 14 - pitch, dt);
                    double speed = Math.hypot(motion.yawStep, motion.pitchStep) / dt;
                    if (dt <= .005) assertTrue(speed - previous < 400, "sudden surge on a short render");
                    yaw += motion.yawStep;
                    pitch += motion.pitchStep;
                    previous = speed;
                }
                double tolerance = motion.travel() ? 1.7 : mode == Motor.LookMode.SCAN ? .35 : .045;
                assertTrue(Math.hypot(118 - yaw, 14 - pitch) <= tolerance);
                assertEquals(0, previous, "stay quiet after contact");
            }
        }
    }

    @Test void aTransferCanCorrectAcrossItsBearingWithoutReversingOrShaking() {
        var rng = new SplittableRandom(316);
        int crossing = 0, single = 0;
        for (int i = 0; i < 256; i++) {
            var motion = new CameraMotion();
            motion.begin(60, 0, Motor.LookMode.NORMAL, rng.nextLong(), false);
            double yaw = 0, pitch = 0, low = 0, high = 0;
            int side = 0, changes = 0;
            for (int frame = 0; frame < 60; frame++) {
                motion.step(60 - yaw, -pitch, 1.0 / 60);
                assertTrue(motion.yawStep >= 0);
                yaw += motion.yawStep;
                pitch += motion.pitchStep;
                low = Math.min(low, pitch);
                high = Math.max(high, pitch);
                if (Math.abs(pitch) > .25) {
                    if (pitch * side < 0) changes++;
                    side = pitch > 0 ? 1 : -1;
                }
            }
            assertTrue(changes <= 3, "repeated weaving on the way to a stationary point");
            assertTrue(Math.hypot(60 - yaw, pitch) <= .045);
            if (low < -.25 && high > .25) crossing++;
            else if (high - low > .5) single++;
        }
        assertTrue(crossing > 20 && single > 100, "allow a correction without requiring one");
    }

    @Test void consecutiveLooksSharePaceUntilRestOrAChangeOfTask() {
        for (double hz : new double[]{20, 30, 60, 120}) {
            double fast = followUp(hz, 0xff00, .07, Motor.LookMode.NORMAL, false);
            double slow = followUp(hz, 0x0100, .07, Motor.LookMode.NORMAL, false);
            assertTrue(fast > slow * 1.15 && slow > 0, "follow the pace of the last turn at " + hz + " Hz");
            assertEquals(fast, followUp(hz, 0xff00, .07, Motor.LookMode.NORMAL, true), .001,
                "a superseded intent never moved the hand");
            for (var mode : Motor.LookMode.values()) {
                double pause = mode == Motor.LookMode.NORMAL ? .65 : .07;
                assertEquals(followUp(hz, 0x0100, pause, mode, false),
                    followUp(hz, 0xff00, pause, mode, false), .001, "fresh pace for " + mode);
            }
        }
    }

    private static double followUp(double hz, long prior, double pause, Motor.LookMode mode, boolean supersede) {
        var motion = new CameraMotion();
        double dt = 1 / hz;
        float yaw = 0, pitch = 0;
        motion.aim(0, 0, 60, 8, Motor.LookMode.NORMAL, true, 0, prior);
        int quiet = 0;
        for (int i = 0; i < 2 * hz && quiet * dt < pause; i++) {
            motion.step(60 - yaw, 8 - pitch, dt);
            yaw += (float) motion.yawStep;
            pitch += (float) motion.pitchStep;
            if (motion.yawStep == 0 && motion.pitchStep == 0) quiet++;
        }
        assertTrue(quiet * dt >= pause && Math.hypot(60 - yaw, 8 - pitch) < 1.7);
        float start = yaw;
        if (supersede) motion.aim(yaw, pitch, -20, 40, Motor.LookMode.NORMAL, true, 20, 0x0100);
        motion.aim(yaw, pitch, start + 60, pitch, mode, mode == Motor.LookMode.NORMAL, 20, 0x8000);
        for (int i = 0; i < Math.round(.066 * hz); i++) {
            motion.step(motion.targetYaw - yaw, motion.targetPitch - pitch, dt);
            yaw += (float) motion.yawStep;
            pitch += (float) motion.pitchStep;
        }
        return yaw - start;
    }

    @Test void aFastReversalBrakesBeforeStartingTheNextSweep() {
        var rng = new SplittableRandom(782);
        for (int hz : new int[]{30, 60, 120, 144}) {
            double dt = 1.0 / hz;
            int trials = 0, abrupt = 0;
            for (int i = 0; i < 96; i++) {
                var motion = new CameraMotion();
                float yaw = 0, pitch = 0;
                motion.aim(0, 0, 118, 14, Motor.LookMode.NORMAL, true, 0, rng.nextLong());
                for (int f = 0; f < hz; f++) {
                    motion.step(118 - yaw, 14 - pitch, dt);
                    yaw += (float) motion.yawStep;
                    pitch += (float) motion.pitchStep;
                    if (motion.yawStep / dt > 350) break;
                }
                if (motion.yawStep / dt <= 350) continue;
                trials++;
                motion.aim(yaw, pitch, -47, -9, Motor.LookMode.NORMAL, false, 1, rng.nextLong());
                double turn = 0;
                for (int f = 0; f < hz; f++) {
                    motion.step(-47 - yaw, -9 - pitch, dt);
                    yaw += (float) motion.yawStep;
                    pitch += (float) motion.pitchStep;
                    if (f * dt < .018) turn -= motion.yawStep;
                }
                if (turn > 1.6) abrupt++;
                assertEquals(-47, yaw, .06);
                assertEquals(-9, pitch, .06);
            }
            assertTrue(trials > 60);
            assertTrue(abrupt < trials * .07, hz + " Hz, sudden reversals " + abrupt + "/" + trials);
        }
    }

    @Test void aRealAttackInterruptsTheTurnWithoutASettlingDelay() {
        var motion = new CameraMotion();
        motion.aim(0, 0, 119, 0, Motor.LookMode.NORMAL, true, 0, 8291);
        float yaw = 0;
        for (int i = 0; i < 6; i++) {
            motion.step(119 - yaw, 0, .0167);
            yaw += (float) motion.yawStep;
        }
        motion.aim(yaw, 0, -50, 0, Motor.LookMode.COMBAT, false, 1, 583);
        motion.step(-50 - yaw, 0, .033);
        assertTrue(motion.yawStep < -1);
    }

    @Test void followingACrossingTargetDoesNotKeepRestartingOrCarryItPastAReversal() {
        var rng = new SplittableRandom(817);
        for (int frames : new int[]{1, 2, 3, 6, 12}) {
            double lag = 0;
            for (int trial = 0; trial < 80; trial++) {
                var motion = new CameraMotion();
                float yaw = 140, pitch = 0;
                motion.observe(net.minecraft.util.math.Vec3d.ZERO, yaw);
                for (int tick = 0; tick < 45; tick++) {
                    float dest = tick < 20 ? net.minecraft.util.math.MathHelper.wrapDegrees(148 + 8 * tick) : 173;
                    motion.aim(yaw, pitch, dest, 2, Motor.LookMode.FINE, false, tick, rng.nextLong());
                    for (int f = 0; f < frames; f++) {
                        motion.step(motion.yawError(yaw, dest), 2 - pitch, .05 / frames);
                        assertTrue(Math.hypot(motion.yawStep, motion.pitchStep) <= Math.min(24, 1550 * .05 / frames) + 1e-6);
                        yaw += (float) motion.yawStep;
                        pitch += (float) motion.pitchStep;
                    }
                    if (tick >= 5 && tick < 20) lag += Math.abs(motion.yawError(yaw, dest));
                }
                assertEquals(0, motion.yawError(yaw, 173), .05);
                assertEquals(2, pitch, .05);
            }
            assertTrue(lag / (80 * 15) < 14, "keep up through the angle seam at " + frames * 20 + " Hz");
        }
    }

    private record Trace(double duration, double peak, double peakAt, double bow, double ratio) {}

    private Trace gesture(double dy, double dp, double hz, Motor.LookMode mode, long sample) {
        var motion = new CameraMotion();
        motion.begin(dy, dp, mode, sample, false);
        double length = Math.hypot(dy, dp);
        double peak = 0, peakAt = 0, bow = 0, startYaw = dy, startPitch = dp;
        double dt = 1 / hz;
        for (int i = 0; i < hz; ++i) {
            motion.step(dy, dp, dt);
            double distance = Math.hypot(motion.yawStep, motion.pitchStep);
            assertTrue(distance <= Math.min(36, 1850 * dt) + 1e-8);
            dy -= motion.yawStep;
            dp -= motion.pitchStep;
            bow = Math.max(bow, Math.abs(dy * startPitch - dp * startYaw) / length);
            if (distance / dt > peak) {
                peak = distance / dt;
                peakAt = (i + .5) * dt;
            }
            if (Math.hypot(dy, dp) <= .045) {
                double duration = (i + 1) * dt;
                return new Trace(duration, peak, peakAt / duration, bow, peak * duration / length);
            }
        }
        throw new AssertionError("unsettled transfer to " + startYaw + " / " + startPitch + " at " + hz + " Hz");
    }

    @Test void precisionControlsTheLandingWithoutMakingEveryLargeTurnASlowPan() {
        var rng = new SplittableRandom(31);
        Trace[] transfers = new Trace[512];
        for (int i = 0; i < transfers.length; i++) {
            transfers[i] = gesture(84, 32, 60, Motor.LookMode.FINE, rng.nextLong());
        }
        double[] durations = Arrays.stream(transfers).mapToDouble(Trace::duration).sorted().toArray();
        double[] peaks = Arrays.stream(transfers).mapToDouble(Trace::peak).sorted().toArray();
        double[] timing = Arrays.stream(transfers).mapToDouble(Trace::peakAt).sorted().toArray();
        double[] ratio = Arrays.stream(transfers).mapToDouble(Trace::ratio).sorted().toArray();
        double[] bow = Arrays.stream(transfers).mapToDouble(Trace::bow).sorted().toArray();
        assertTrue(durations[256] > .16 && durations[256] < .32);
        assertTrue(durations[420] - durations[92] > .06);
        assertTrue(peaks[256] > 690 && peaks[256] < 1230);
        assertTrue(timing[80] < .45 && timing[432] > .50);
        assertTrue(ratio[256] > 2 && ratio[256] < 3.25);
        assertTrue(bow[256] > 1.5 && bow[256] < 6.5);
    }

    @Test void useElapsedTimeAndRemainBoundedAtLowOrVariableRefreshRates() {
        for (double hz : new double[]{20, 30, 60, 120, 144, 240}) {
            for (int seed = 0; seed < 80; seed++) {
                long sample = seed * 0x9e3779b97f4a7c15L;
                gesture(160, -70, hz, Motor.LookMode.FINE, sample);
                gesture(-15, 5, hz, Motor.LookMode.NORMAL, sample);
                gesture(-165, 12, hz, Motor.LookMode.COMBAT, sample);
            }
        }
    }

    @Test void aSmallRetargetNearContactCannotSnapOrKeepTheOldBow() {
        var motion = new CameraMotion();
        double yaw = 0, pitch = 0;
        var rng = new SplittableRandom(137);
        for (int i = 0; i < 160; i++) {
            float aim = i < 10 ? -80 : i < 18 ? -79 : 60;
            motion.aim((float) yaw, (float) pitch, aim, 8, Motor.LookMode.FINE, false, i, rng.nextLong());
            double dt = rng.nextDouble(.002, .05);
            motion.step(aim - yaw, 8 - pitch, dt);
            assertTrue(Math.hypot(motion.yawStep, motion.pitchStep) <= Math.min(36, dt * 1850) + 1e-8);
            yaw += motion.yawStep;
            pitch += motion.pitchStep;
        }
        assertEquals(60, yaw, .05);
        assertEquals(8, pitch, .05);
        assertEquals(0, motion.yawStep);
        assertEquals(0, motion.pitchStep);
    }

    @Test void worksiteStepsKeepTheTargetInViewWithoutLookingStraightThroughTheFloor() {
        var eye = new net.minecraft.util.math.Vec3d(0, 1.6, 0);
        var gaze = new net.minecraft.util.math.Vec3d(0, 0, 1);
        assertFalse(Motor.previewNeeded(eye, gaze, eye.add(1, -.3, 2)));
        assertFalse(Motor.previewNeeded(eye, gaze, eye.add(.1, -2, -.2)));
        assertTrue(Motor.previewNeeded(eye, gaze, eye.add(2, -1, 0)));
    }

    @Test void atTheSameRenderCadenceConstructionSlowsTheTurnAndAnAttackTakesOverImmediately() {
        for (double hz : new double[] {20, 30, 60, 120}) {
            double dt = 1 / hz;
            var motion = new CameraMotion();
            double time = 0, yaw = 0, pitch = 0;
            while (time < 1 && Math.hypot(90 - yaw, 10 - pitch) > .05) {
                motion.aim((float) yaw, (float) pitch, 90, 10, Motor.LookMode.FINE, false, true, 1, 0x7676);
                motion.step(90 - yaw, 10 - pitch, dt);
                assertTrue(Math.hypot(motion.yawStep, motion.pitchStep) <= Math.min(16, 640 * dt) + 1e-8);
                yaw += motion.yawStep;
                pitch += motion.pitchStep;
                time += dt;
            }
            assertTrue(time > .30 && time < .78);
            motion.aim((float) yaw, (float) pitch, 0, 0, Motor.LookMode.COMBAT, false, true, 2, 0x7676);
            for (int i = 0; i < .28 * hz; i++) {
                motion.step(-yaw, -pitch, dt);
                yaw += motion.yawStep;
                pitch += motion.pitchStep;
            }
            assertEquals(0, Math.hypot(yaw, pitch), .1);
        }
    }
}
