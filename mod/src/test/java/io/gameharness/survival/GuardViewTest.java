package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class GuardViewTest {
    @Test void aGlanceCanBrakeInsideTheConeWithoutSnappingOrReturningToCenter() {
        for (double[] cadence : new double[][]{{.05}, {.05, .003, .027, .004}, {1. / 60}, {1. / 144}}) {
            var motion = new CameraMotion();
            float yaw = 0, pitch = -12;
            int orders = 0, frame = 0;
            double time = 0;
            for (int tick = 0; tick < 40; tick++) {
                Vec3d source = Vec3d.fromPolar(4, tick % 2 == 0 ? 16 : 17).multiply(12);
                var turn = motion.guard(yaw, pitch, source, 12, tick > 0 && tick < 7);
                if (turn != null) {
                    orders++;
                    motion.aim(yaw, pitch, turn.yaw(), turn.pitch(), Motor.LookMode.NORMAL, false, false, true, tick, 581);
                }
                while (time < (tick + 1) * .05 - 1e-8) {
                    double dt = cadence[frame++ % cadence.length];
                    time += dt;
                    if (!motion.active) continue;
                    motion.step(motion.yawError(yaw, motion.targetYaw), motion.targetPitch - pitch, dt);
                    yaw += (float) motion.yawStep;
                    pitch += (float) motion.pitchStep;
                    if (tick >= 14) assertEquals(0, Math.hypot(motion.yawStep, motion.pitchStep));
                }
            }
            assertEquals(1, orders);
            assertTrue(yaw > 9 && yaw < 15);
            assertTrue(pitch > -4 && pitch < 4);
        }
    }

    @Test void closeAndDistantSourcesOnTheSameBearingShareOneLook() {
        var motion = new CameraMotion();
        var direction = Vec3d.fromPolar(-18, 88);
        var first = motion.guard(0, 0, direction.multiply(12), 12, false);
        assertTrue(first.urgent());
        assertTrue(first.yaw() < 87 && first.yaw() > 76);
        motion.aim(0, 0, first.yaw(), first.pitch(), Motor.LookMode.COMBAT, false, 1, 123);
        assertNull(motion.guard(22, -4, direction.multiply(3), 12, true));
        assertEquals(first.yaw(), motion.targetYaw);
        var flank = motion.guard(22, -4, Vec3d.fromPolar(-5, -90).multiply(4), 12, true);
        assertNotNull(flank);
        assertTrue(flank.urgent());
        assertTrue(flank.yaw() < -76);
    }

    @Test void anOldLookCannotPullGuardOffAnAlreadyCoveredDirection() {
        var motion = new CameraMotion();
        motion.aim(0, 0, 85, 8, Motor.LookMode.NORMAL, true, 1, 123);
        assertNull(motion.guard(0, 0, Vec3d.fromPolar(4, 8), 12, false));
        assertFalse(motion.active);
        motion.aim(0, 0, -160, 4, Motor.LookMode.COMBAT, false, 2, 35);
        assertNull(motion.guard(0, 0, Vec3d.fromPolar(-2, 16), 12, true));
        assertFalse(motion.active);
    }
}
