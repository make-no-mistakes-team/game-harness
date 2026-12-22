package io.gameharness.survival;

import static io.gameharness.survival.ViewControl.Source.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class ViewControlTest {
    private final CameraMotion motion = new CameraMotion();
    private final ViewControl view = new ViewControl(motion);
    private int issued;

    private void aim(ViewControl.Source owner, float yaw, float pitch, Motor.LookMode mode, int tick) {
        view.submit(owner, yaw, pitch, ignored -> {
            issued++;
            motion.aim(0, 0, yaw, pitch, mode, owner == COURSE, tick, 3271);
        });
    }

    @Test void onlyOneGestureReachesTheFrameAndContactChecksSeeTheProposedBearing() {
        for (boolean contactFirst : new boolean[]{true, false}) {
            view.beginTick();
            int before = issued;
            if (contactFirst) aim(CONTACT, 170, 15, Motor.LookMode.FINE, 7);
            aim(COURSE, -42, 0, Motor.LookMode.NORMAL, 7);
            aim(SCAN, -50, 0, Motor.LookMode.SCAN, 7);
            if (!contactFirst) aim(CONTACT, 170, 15, Motor.LookMode.FINE, 7);
            long revision = view.revision();
            aim(EDGE, 0, 25, Motor.LookMode.NORMAL, 7);
            assertEquals(20, view.error(-170, 15), .001);
            assertEquals(0, view.error(170, 15), .001);
            assertEquals(revision, view.revision());
            assertEquals(before, issued);
            view.resolve(7, null);
            assertEquals(before + 1, issued);
            assertEquals(170, motion.targetYaw);
        }
    }

    @Test void theGuardEvenWhenQuietOwnsTheTickThroughLateSettlement() {
        view.beginTick();
        aim(COURSE, 110, 0, Motor.LookMode.NORMAL, 1);
        aim(GUARD, -60, 12, Motor.LookMode.COMBAT, 1);
        view.protectReflex();
        long revision = view.revision();
        aim(RESCUE, 125, 3, Motor.LookMode.COMBAT, 1);
        view.cancel();
        assertEquals(revision, view.revision());
        view.resolve(1, null);
        assertEquals(-60, motion.targetYaw);
        assertEquals(1, issued);
        view.beginTick();
        view.protectReflex();
        aim(CONTACT, 45, 50, Motor.LookMode.FINE, 2);
        view.resolve(2, null);
        assertFalse(motion.active);
        assertEquals(1, issued);
    }

    @Test void heldGlancesCanOnlyContinueTheirOwnMotion() {
        for (var source : new ViewControl.Source[]{BOW, FLIGHT}) {
            view.beginTick();
            aim(source, 72, -15, Motor.LookMode.NORMAL, 1);
            view.resolve(1, null);
            motion.step(72, -15, .017);
            double previous = motion.yawStep;
            view.beginTick();
            aim(COURSE, -92, 0, Motor.LookMode.NORMAL, 2);
            view.hold(source);
            view.resolve(2, null);
            assertTrue(motion.active);
            assertEquals(72, motion.targetYaw);
            motion.step(72 - previous, -15 - motion.pitchStep, .017);
            assertTrue(motion.yawStep > 0);
            view.beginTick();
            view.hold(source == BOW ? FLIGHT : BOW);
            view.resolve(3, null);
            assertFalse(motion.active);
            assertEquals(0, motion.yawStep);
        }
    }

    @Test void theLastCourseSeesActualMovementOnlyIfNoFootingCheckTakesOver() {
        var path = new Locomotion.Course(35, 3.2);
        for (int tick = 0; tick < 3; tick++) {
            view.beginTick();
            view.submit(COURSE, course -> fail("replaced route"));
            view.submit(COURSE, course -> {
                assertSame(path, course);
                issued++;
            });
            if (tick == 1) {
                aim(FOOTING, 20, 54, Motor.LookMode.NORMAL, tick);
                view.submit(GLANCE, ignored -> fail("idle glance over footing"));
            }
            view.resolve(tick, path);
            if (tick == 1) assertEquals(54, motion.targetPitch);
        }
        assertEquals(3, issued);
    }

    @Test void openingAMenuRevokesPendingAndActiveTurnsBeforeTheFirstPointerFrame() {
        view.beginTick();
        aim(ENTITY, 55, 4, Motor.LookMode.COMBAT, 1);
        view.resolve(1, null);
        view.beginTick();
        aim(RESCUE, -135, 32, Motor.LookMode.COMBAT, 2);
        view.protectReflex();
        view.suspend();
        assertFalse(motion.active);
        view.resolve(2, null);
        assertEquals(1, issued);
        view.beginTick();
        aim(RESCUE, -90, 12, Motor.LookMode.COMBAT, 3);
        view.resolve(3, null);
        motion.step(-90, 12, .033);
        assertTrue(motion.yawStep < -1);
    }
}
