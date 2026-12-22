package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.SplittableRandom;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class RenderPaceTest {
    private static final double[] UNEVEN = {.051, .003, .048, .004, .029, .003, .050, .006, .056, .004};

    @Test void wideLooksKeepTheirLaunchAndLandingAtSteadyAndAlternatingIntervals() {
        for (var cadence : new double[][]{{1. / 144}, {1. / 60}, {.05}, {.051, .003}, UNEVEN}) {
            for (float turn : new float[]{110, -155}) {
                var samples = new SplittableRandom(3251);
                var times = new double[128];
                int shaped = 0;
                for (int i = 0; i < times.length; i++) {
                    var m = new CameraMotion();
                    var mode = i % 2 == 0 ? Motor.LookMode.NORMAL : Motor.LookMode.SCAN;
                    double tolerance = mode == Motor.LookMode.NORMAL ? CameraMotion.FINE_TOLERANCE : .35;
                    float yaw = 0, pitch = 0;
                    double t = 0, peak = 0, first = 0, last = 0;
                    int frame = 0, lastTick = -1;
                    while (t < 1.1 && Math.hypot(turn - yaw, 12 - pitch) > tolerance) {
                        double dt = cadence[frame++ % cadence.length];
                        t += dt;
                        int tick = (int) (t * 20);
                        if (lastTick != tick) m.aim(yaw, pitch, turn, 12, mode, false, tick, samples.nextLong());
                        lastTick = tick;
                        m.step(turn - yaw, 12 - pitch, dt);
                        double step = Math.hypot(m.yawStep, m.pitchStep);
                        if (frame == 1) first = step;
                        last = step;
                        peak = Math.max(peak, step);
                        assertTrue(step <= (Math.abs(turn) < 120 ? 16.3 : 19.5) + 1e-6);
                        if (dt < .007) assertTrue(step <= 800 * dt + 1e-6);
                        yaw += (float) m.yawStep;
                        pitch += (float) m.pitchStep;
                    }
                    assertTrue(Math.hypot(turn - yaw, 12 - pitch) <= tolerance);
                    if (Math.max(first, last) < .75 * peak) shaped++;
                    times[i] = t;
                    for (double dt : UNEVEN) {
                        m.step(turn - yaw, 12 - pitch, dt);
                        assertEquals(0, m.yawStep);
                        assertEquals(0, m.pitchStep);
                    }
                }
                Arrays.sort(times);
                assertTrue(shaped >= 90, "most large turns accelerate and brake");
                assertTrue(times[64] >= .36 && times[64] <= .60, () -> turn + " median " + times[64]);
                assertTrue(times[0] < times[127], "avoid imposing a single duration");
            }
        }
    }

    @Test void movingTargetsAndReversalsUseCurrentErrorAcrossTheWrap() {
        for (int seed = 0; seed < 64; seed++) {
            var m = new CameraMotion();
            float yaw = 120, pitch = -5;
            m.observe(Vec3d.ZERO, yaw);
            int previous = -1;
            double elapsed = 0;
            for (int f = 0; f < 100; f++) {
                double dt = UNEVEN[(f + seed) % UNEVEN.length];
                elapsed += dt;
                int tick = (int) (elapsed * 20);
                float target = tick < 13 ? MathHelper.wrapDegrees(221f + 4 * tick) : 146;
                if (tick != previous)
                    m.aim(yaw, pitch, target, tick < 13 ? 9 : -20, Motor.LookMode.NORMAL,
                        false, tick, seed * 0x9e3779b97f4a7c15L + tick);
                previous = tick;
                double error = m.yawError(yaw, target);
                m.step(error, m.targetPitch - pitch, dt);
                assertTrue(Math.hypot(m.yawStep, m.pitchStep) <= 19.50001);
                if (tick >= 13 && error < -5) assertTrue(m.yawStep <= 0, "don't replay a stale turn");
                yaw += (float) m.yawStep;
                pitch += (float) m.pitchStep;
                if (tick > 36) assertTrue(Math.hypot(m.yawError(yaw, 146), pitch + 20) <= .045);
            }
        }
    }

    @Test void aResumeFrameCannotReleaseTheOldVelocityOrFreezeAtLowRefresh() {
        var m = new CameraMotion();
        m.aim(0, 0, 133, 16, Motor.LookMode.NORMAL, false, 1, 0x8080);
        double yaw = 0, pitch = 0;
        for (int i = 0; i < 48; i++) {
            m.step(133 - yaw, 16 - pitch, i < 5 ? .033 : .17);
            if (i == 5) assertTrue(Math.hypot(m.yawStep, m.pitchStep) <= 4);
            yaw += m.yawStep;
            pitch += m.pitchStep;
        }
        assertTrue(Math.hypot(133 - yaw, 16 - pitch) <= .045);
        m.stop();
        assertFalse(m.active);
        assertEquals(0, m.yawStep);
        assertEquals(0, m.pitchStep);
    }

    @Test void safetyCanReclaimTheSameBearingWithoutAnAdditionalTurnLimit() {
        var m = new CameraMotion();
        m.aim(0, 0, 120, 0, Motor.LookMode.NORMAL, false, 1, 0xff00);
        m.step(120, 0, .05);
        float yaw = (float) m.yawStep;
        m.aim(yaw, 0, 120, 0, Motor.LookMode.NORMAL, false, false, true, 2, 0xff00);
        double largest = 0;
        for (int i = 0; i < 10; i++) {
            m.step(120 - yaw, 0, .05);
            largest = Math.max(largest, m.yawStep);
            yaw += (float) m.yawStep;
        }
        assertTrue(largest > 18);
        assertEquals(120, yaw, .045);
    }

    @Test void urgentAndPrecisionAimsStillUseTheEntireOriginalFrameBudget() {
        for (var mode : Motor.LookMode.values()) {
            var capped = new CameraMotion();
            var late = new CameraMotion();
            for (var m : new CameraMotion[]{capped, late}) {
                m.aim(0, 0, 140, 0, Motor.LookMode.NORMAL, false, 1, 123);
                m.step(140, 0, .05);
                m.aim((float) m.yawStep, (float) m.pitchStep, -118, 6, mode, false, false,
                    mode == Motor.LookMode.NORMAL || mode == Motor.LookMode.SCAN, 2, 0xff00);
            }
            capped.step(-118 - capped.yawStep, 6 - capped.pitchStep, .05);
            late.step(-118 - late.yawStep, 6 - late.pitchStep, .55);
            assertEquals(capped.yawStep, late.yawStep);
            assertEquals(capped.pitchStep, late.pitchStep);
            if (mode == Motor.LookMode.COMBAT) assertTrue(late.yawStep < -1);
        }
    }
}
