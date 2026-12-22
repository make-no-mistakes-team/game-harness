package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.SplittableRandom;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class EntityViewTest {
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
