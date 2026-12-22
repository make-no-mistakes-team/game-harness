package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.SplittableRandom;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class EntityViewTest {
    @Test void lateralEyeContactCanLastSeveralTicksWithoutFollowingEveryStep() {
        for (double step : new double[]{-.15, .15}) {
            var m = new CameraMotion();
            float yaw = 117, pitch = 14;
            int held = 0, turns = 0;
            for (int tick = 0; tick < 40 && held < 5; tick++) {
                var eyes = new Vec3d((tick - 12) * step, .9, 12);
                var direction = eyes.normalize();
                float previous = m.targetYaw;
                m.challenge(5, tick, yaw, pitch, direction, CameraMotion.gazeWindow(eyes), 701 + tick);
                if (previous != m.targetYaw) turns++;
                if (Vec3d.fromPolar(pitch, yaw).dotProduct(direction) > 1 - .025 / eyes.length()) held++;
                else held = 0;
                if (!m.active) continue;
                for (double dt : new double[]{.046, .004}) {
                    m.step(m.yawError(yaw, m.targetYaw), m.targetPitch - pitch, dt);
                    yaw += (float) m.yawStep;
                    pitch += (float) m.pitchStep;
                }
            }
            assertEquals(5, held);
            assertTrue(turns > 0 && turns < 10);
        }
    }

    @Test void deliberateEyeContactUsesTheGazeWindowAndStopsInsideIt() {
        for (double range : new double[]{4, 12, 32, 60}) {
            for (float initial : new float[]{0, -174, 178}) {
                var m = new CameraMotion();
                var direction = Vec3d.fromPolar(-6, -107).normalize();
                double window = CameraMotion.gazeWindow(direction.multiply(range));
                float yaw = initial, pitch = 15;
                int quiet = 0;
                for (int tick = 0; tick < 30; tick++) {
                    m.challenge(5, tick, yaw, pitch, direction, window, 762 + tick);
                    m.releaseUnclaimedTravel(tick);
                    if (!m.active) {
                        quiet++;
                        continue;
                    }
                    double aim = Vec3d.fromPolar(m.targetPitch, m.targetYaw).distanceTo(direction);
                    assertTrue(aim > .1 * window && aim < window, "leave a visible margin");
                    for (double dt : new double[]{.046, .004}) {
                        m.step(m.yawError(yaw, m.targetYaw), m.targetPitch - pitch, dt);
                        yaw += (float) m.yawStep;
                        pitch += (float) m.pitchStep;
                    }
                }
                assertTrue(Vec3d.fromPolar(pitch, yaw).dotProduct(direction) > 1 - .025 / range);
                assertTrue(quiet >= 10);
            }
        }
    }

    @Test void aChallengeCannotChaseEveryTickOrRetainARevokedLook() {
        var m = new CameraMotion();
        var original = Vec3d.fromPolar(0, 40);
        double room = CameraMotion.gazeWindow(original.multiply(12));
        m.challenge(5, 0, 0, 0, original, room, 10);
        float first = m.targetYaw;
        for (int tick = 1; tick <= 3; tick++) {
            m.challenge(5, tick, 0, 0, Vec3d.fromPolar(0, 40 + tick), room, 10 + tick);
            assertEquals(first, m.targetYaw);
        }
        m.challenge(5, 4, 0, 0, Vec3d.fromPolar(0, 48), room, 15);
        assertTrue(m.targetYaw > first);
        m.releaseUnclaimedTravel(5);
        assertFalse(m.active);
        m.aim(0, 0, -80, 5, Motor.LookMode.COMBAT, false, 5, 88);
        m.releaseUnclaimedTravel(6);
        assertTrue(m.active, "the challenge no longer owns the replacement");
    }

    @Test void adjacentEyesLimitTheChallengeAndCanInvalidateAnEarlierDestination() {
        var m = new CameraMotion();
        var direction = Vec3d.fromPolar(0, 60).normalize();
        var other = Vec3d.fromPolar(0, 56).multiply(20);
        assertFalse(EndermanHunt.sameGaze(Vec3d.ZERO, direction, other));
        double room = CameraMotion.clearance(direction, other);
        assertTrue(room > 0 && room < CameraMotion.gazeWindow(direction.multiply(5)));
        m.challenge(7, 1, 0, 0, direction, room, 3);
        var aim = Vec3d.fromPolar(m.targetPitch, m.targetYaw);
        assertTrue(CameraMotion.clearance(aim, other) > 0);
        m.avoidGaze(other);
        assertTrue(m.active);
        m.avoidGaze(aim.multiply(10));
        assertFalse(m.active);
    }

    @Test void menuOwnershipCancelsEveryStrokeAndReleaseCannotReviveIt() {
        var view = new Motor.EntityView(7);
        var motion = new CameraMotion();
        for (var mode : Motor.LookMode.values()) {
            motion.aim(0, 0, 110, 30, mode, false, 1, 393);
            motion.step(110, 30, .04);
            assertTrue(motion.active);
            motion.interrupt(view);
            motion.releaseUnclaimedTravel(2);
            assertFalse(motion.active);
            assertEquals(0, motion.yawStep);
            assertEquals(0, motion.pitchStep);
            // A new threat can own even the first frame back.
            motion.aim(0, 0, -70, 0, Motor.LookMode.COMBAT, false, 2, 391);
            motion.step(-70, 0, .033);
            assertTrue(motion.yawStep < -1);
            motion.interrupt(view);
        }
    }

    @Test void aMenuBetweenObservationsDiscardsVelocityEvenWhenNoGameTickElapsed() {
        var view = new Motor.EntityView(19);
        var motion = new CameraMotion();
        var body = new Vec3d(1.7, -.2, 1.45);
        assertNotNull(view.look(1, 22, BODY, body, 0, 0, true, false, motion));
        motion.interrupt(view);
        assertNull(view.look(2, 22, BODY, new Vec3d(.45, -.2, 1.45), 0, 0, true, false, motion));
        assertFalse(motion.active);
    }

    @Test void aFlankInterruptsTravelOnTheNextFrameWithoutFullSpeedReversal() {
        for (int seed = 0; seed < 100; seed++) {
            var motion = new CameraMotion();
            var view = new Motor.EntityView(seed);
            var rng = new SplittableRandom(seed);
            float yaw = 0, pitch = 8;
            motion.aim(yaw, pitch, 92, 12, Motor.LookMode.NORMAL, true, 0, rng.nextLong());
            for (int tick = 0; tick < 3; tick++) {
                motion.step(92 - yaw, 12 - pitch, .05);
                yaw += (float) motion.yawStep;
                pitch += (float) motion.pitchStep;
            }
            double before = motion.yawStep;
            var flank = view.look(3, 5, BODY, new Vec3d(2, -.3, 1.4), yaw, pitch, true, false, motion);
            assertNotNull(flank);
            motion.aim(yaw, pitch, flank.yaw(), flank.pitch(), Motor.LookMode.COMBAT, false, 3, rng.nextLong());
            motion.step(motion.yawError(yaw, flank.yaw()), flank.pitch() - pitch, .05);
            assertTrue(motion.yawStep < 0);
            if (before > 8) assertTrue(-motion.yawStep < 10, "full-speed reversal");
        }
    }

    private static final Box BODY = new Box(-.3, 0, -.3, .3, 1.95, .3);
    private static final Vec3d EYE = new Vec3d(0, 1.62, 0);

    @Test void travelGivesWayToACrossingBodyAndTheHandCanRestBetweenCorrections() {
        for (double[] cadence : new double[][]{{.05}, {.05, .003, .027, .004}, {1. / 60}, {1. / 144}}) {
            int contacts = 0;
            for (int seed = 0; seed < 80; seed++) {
                var view = new Motor.EntityView(seed);
                var motion = new CameraMotion();
                var rng = new SplittableRandom(seed);
                float side = seed % 2 == 0 ? 1 : -1;
                float yaw = 0, pitch = 8;
                double time = 0;
                int frame = 0, looks = 0;
                boolean reached = false;
                for (int tick = 0; tick < 22; tick++) {
                    if (tick < 3) {
                        motion.aim(yaw, pitch, -80 * side, 12, Motor.LookMode.NORMAL, true, tick, rng.nextLong());
                    } else {
                        double x = side * (-2.15 + .24 * (tick - 3));
                        var box = BODY.offset(x, 0, 2);
                        var aim = new Vec3d(x, 1.17, 2).subtract(EYE);
                        boolean hit = box.raycast(EYE, EYE.add(Vec3d.fromPolar(pitch, yaw).multiply(3))).isPresent();
                        var turn = view.look(tick, 1, box, aim, yaw, pitch, true, hit, motion);
                        if (hit) {
                            assertNull(turn);
                            assertFalse(motion.active);
                            if (tick >= 11) reached = true;
                        }
                        if (turn != null) {
                            motion.aim(yaw, pitch, turn.yaw(), turn.pitch(), Motor.LookMode.COMBAT, false, tick, rng.nextLong());
                            looks++;
                        }
                        motion.releaseUnclaimedTravel(tick);
                    }
                    while (time < (tick + 1) * .05 - 1e-8) {
                        double dt = cadence[frame++ % cadence.length];
                        time += dt;
                        if (!motion.active) continue;
                        motion.step(motion.yawError(yaw, motion.targetYaw), motion.targetPitch - pitch, dt);
                        yaw += (float) motion.yawStep;
                        pitch += (float) motion.pitchStep;
                    }
                }
                if (reached) contacts++;
                assertTrue(looks > 0 && looks < 10, "no continuous retargeting");
            }
            assertTrue(contacts >= 72, "missed the body after the opening sweep in " + (80 - contacts) + " trials");
        }
    }

    @Test void losingSightOrSwitchingTargetsDoesNotCarryThePreviousMotion() {
        for (boolean different : new boolean[]{true, false}) {
            var view = new Motor.EntityView(8);
            var motion = new CameraMotion();
            for (int tick = 0; tick < 5; tick++) {
                var pos = new Vec3d(1.1 + .12 * tick, -.3, 1.6);
                var turn = view.look(tick, 1, BODY, pos, 0, 0, true, false, motion);
                if (turn != null) motion.aim(0, 0, turn.yaw(), turn.pitch(), Motor.LookMode.COMBAT, false, tick, 21);
            }
            assertTrue(motion.active);
            int now = different ? 5 : 16;
            int id = different ? 2 : 1;
            var next = new Vec3d(.1, -.2, 2.4);
            assertNull(view.look(now, id, BODY, next, 0, 0, true, false, motion));
            assertFalse(motion.active, "the old sweep cannot continue during reacquisition");
            var flank = view.look(now + 1, id, BODY, new Vec3d(-2, -.2, 1), 0, 0, true, false, motion);
            assertNotNull(flank);
            assertTrue(flank.yaw() > 45);
        }
    }
}
