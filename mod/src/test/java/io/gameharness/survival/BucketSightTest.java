package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class BucketSightTest {
    private static final Vec3d EYE = new Vec3d(.803, 1.62, .5304);
    private static final BlockPos SOURCE = new BlockPos(4, -1, 1);

    private static Vec3d look(Vec3d eye, Vec3d point, double yawOffset, double pitchOffset) {
        var direction = point.subtract(eye);
        float pitch = (float) (pitchOffset - Math.toDegrees(Math.atan2(direction.y, direction.horizontalLength())));
        float yaw = (float) (yawOffset + Math.toDegrees(Math.atan2(-direction.x, direction.z)));
        return eye.add(Vec3d.fromPolar(pitch, yaw).multiply(4.45));
    }

    @Test void aSettledTurnPastACornerStillFindsTheSource() {
        var pillar = new Box(2, 0, 1, 3, 1, 2);
        var fluid = new Box(4, -1, 1, 5, -1.0 / 9, 2);
        Predicate<Vec3d> sees = end -> pillar.raycast(EYE, end).isEmpty() && fluid.raycast(EYE, end).isPresent();
        var thin = new Vec3d(4.5, -.14, 1.32);
        assertTrue(sees.test(thin));
        assertFalse(sees.test(look(EYE, thin, .019, -.003)), "a fine stroke can settle on the rock");
        var aim = BucketSight.find(EYE, SOURCE, false, null, sees);
        assertNotNull(aim);
        assertTrue(EYE.squaredDistanceTo(aim) <= Motor.REACH_SQ);
        for (double yaw : new double[]{-.045, 0, .019, .045}) {
            for (double pitch : new double[]{-.045, -.003, .045}) {
                assertTrue(sees.test(look(EYE, aim, yaw, pitch)), "lost source near " + aim);
            }
        }
    }

    @Test void openWaterKeepsItsLowReclaimAngleAndOcclusionIsNeverPermission() {
        var low = Vec3d.ofBottomCenter(SOURCE).add(0, .08, 0);
        var near = EYE.add(1, 0, 0);
        assertEquals(low, BucketSight.find(near, SOURCE, true, low, end -> true));
        assertNull(BucketSight.find(near, SOURCE, true, low, end -> false));
        assertNull(BucketSight.find(EYE.add(-2, 0, 0), SOURCE, false, null, end -> true));
    }

    @Test void aNarrowRayRemainsAvailableWhenItIsTheOnlyOption() {
        var slit = new Vec3d(4.5, -.14, 1.32);
        assertEquals(slit, BucketSight.find(EYE, SOURCE, false, null,
            p -> p.squaredDistanceTo(slit) < 1e-10));
        var center = new Vec3d(4.5, -.15, 1.5);
        var near = EYE.add(1, 0, 0);
        var wider = WaterSearch.contact(near, SOURCE, p -> p.squaredDistanceTo(center) < 1e-10 || p.x < 4.2);
        assertNotNull(wider);
        assertTrue(wider.point().x < 4.2);
    }

    @Test void turnsFromTheOtherWallReachTheSameFluidAtDifferentRenderRates() {
        var pillar = new Box(2, 0, 1, 3, 1, 2);
        var fluid = new Box(4, -1, 1, 5, -1.0 / 9, 2);
        Predicate<Vec3d> sees = end -> pillar.raycast(EYE, end).isEmpty() && fluid.raycast(EYE, end).isPresent();
        var aim = BucketSight.find(EYE, SOURCE, false, null, sees);
        assertNotNull(aim);
        var delta = aim.subtract(EYE);
        float targetYaw = (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
        float targetPitch = (float) -Math.toDegrees(Math.atan2(delta.y, delta.horizontalLength()));
        for (int hz : new int[]{20, 30, 60, 144}) {
            for (int gesture = 0; gesture < 12; ++gesture) {
                var motion = new CameraMotion();
                float yaw = 78, pitch = -20;
                motion.observe(EYE, yaw);
                for (int frame = 0; frame < hz * 2; ++frame) {
                    motion.aim(yaw, pitch, targetYaw, targetPitch, Motor.LookMode.FINE, false, true,
                        frame * 20 / hz, 0x7d39a1L * gesture);
                    motion.step(motion.yawError(yaw, targetYaw), targetPitch - pitch, 1.0 / hz);
                    yaw += (float) motion.yawStep;
                    pitch += (float) motion.pitchStep;
                }
                assertTrue(sees.test(EYE.add(Vec3d.fromPolar(pitch, yaw).multiply(4.45))));
            }
        }
    }
}
