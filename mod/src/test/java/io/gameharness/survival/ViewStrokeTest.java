package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

final class ViewStrokeTest {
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
}
