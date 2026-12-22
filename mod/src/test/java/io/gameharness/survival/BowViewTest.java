package io.gameharness.survival;

import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class BowViewTest {
    @Test void lateralMotionStillAllowsAReleaseBetweenDiscreteLooks() {
        for (double[] frame : new double[][]{{.05}, {.05, .003, .027, .004}, {1. / 60}, {1. / 144}}) {
            for (double speed : new double[]{-.22, .22}) {
                var view = new BowView();
                var camera = new CameraMotion();
                float yaw = 75, pitch = 14;
                double time = 0;
                int looks = 0, index = 0, release = -1;
                Vec3d previous = null, velocity = Vec3d.ZERO;
                for (int tick = 0; tick <= 40; tick++) {
                    Vec3d point = new Vec3d((tick - 24) * speed, 1, 21);
                    velocity = RangedSkill.observedMotion(previous, point, 1, velocity);
                    previous = point;
                    var target = BowShot.intercept(Vec3d.ZERO, Vec3d.ZERO, point, velocity);
                    var look = view.draw(tick, tick, yaw, pitch, target, .22);
                    if (look != null) {
                        assertTrue(Vec3d.fromPolar(look.pitch(), look.yaw()).distanceTo(target.direction()) > .001);
                        camera.aim(yaw, pitch, look.yaw(), look.pitch(), Motor.LookMode.COMBAT, false, tick, 3241 + tick);
                        looks++;
                    }
                    if (target.ready(tick, Vec3d.fromPolar(pitch, yaw), .22)) {
                        release = tick;
                        break;
                    }
                    while (time < (tick + 1) * .05 - 1e-8) {
                        double dt = frame[index++ % frame.length];
                        time += dt;
                        if (!camera.active) continue;
                        camera.step(camera.yawError(yaw, camera.targetYaw), camera.targetPitch - pitch, dt);
                        yaw += (float) camera.yawStep;
                        pitch += (float) camera.pitchStep;
                    }
                }
                assertTrue(release >= 20 && release < 36, "no safe release on a crossing target");
                assertTrue(looks > 1 && looks <= 8);
            }
        }
    }

    @Test void crossingOverheadWithinTheHitAreaDoesNotCauseAHalfTurn() {
        var view = new BowView();
        var overhead = shot(180, -89, 15);
        for (int tick = 0; tick <= 25; tick++)
            assertNull(view.draw(tick, tick, 0, -89, overhead, .65));
    }

    @Test void aGridAlignedTargetIsApproachedFromTheNearSide() {
        var view = new BowView();
        var target = shot(60, -10, 25);
        for (int tick = 0; tick < 3; tick++) assertNull(view.draw(tick, tick, 0, 0, target, .25));
        var turn = view.draw(3, 3, 0, 0, target, .25);
        assertNotNull(turn);
        assertTrue(turn.yaw() > 50 && turn.yaw() < 60);
        assertTrue(turn.pitch() > -10 && turn.pitch() < 0);
    }

    @BeforeAll static void init() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    private static BowShot shot(double yaw, double pitch, double reach) {
        return new BowShot(Vec3d.ZERO, Vec3d.ZERO, Vec3d.fromPolar((float) pitch, (float) yaw), 12, reach);
    }

    @Test void noContinuousInterceptionOrAfterShotTracking() {
        var view = new BowView();
        int turns = 0;
        for (int tick = 0; tick < 24; tick++) {
            var look = view.draw(tick, tick, 0, 0, shot(24 + tick * .7, -5, 24), .25);
            if (tick < 3) assertNull(look);
            if (look != null) turns++;
        }
        assertEquals(5, turns);
        for (int tick = 24; tick < 55; tick++)
            assertNull(view.watch(tick, 30, -5, Vec3d.fromPolar(-3f, 20 + .45f * tick)));
        var glance = view.watch(59, 30, -5, Vec3d.fromPolar(-4f, 92));
        assertNotNull(glance);
        assertNotEquals(92, glance.yaw());
        assertNull(view.watch(60, 30, -5, Vec3d.fromPolar(-4f, 124)));
    }

    @Test void holdsAcrossTinyMotionInsideReleaseWindow() {
        var view = new BowView();
        for (int tick = 0; tick < 30; tick++) {
            var transverse = shot(23 + Math.sin(.4 * tick) * .5, -12.1, 16);
            assertNull(view.draw(tick, tick, 23, -12, transverse, .22));
        }
    }

    @Test void correctsARealMissAndCanStillReleaseOnTheVisibleCrosshair() {
        for (int rate : new int[]{20,30,60,144}) {
            var view = new BowView();
            var camera = new CameraMotion();
            float yaw = 176, pitch = -5;
            var target = BowShot.intercept(Vec3d.ZERO, Vec3d.ZERO, new Vec3d(22, 5, -14), Vec3d.ZERO);
            int turns = 0;
            int releasedAt = -1;
            for (int tick = 0; tick <= 60; tick++) {
                var look = view.draw(tick, tick, yaw, pitch, target, .22);
                if (look != null) {
                    assertTrue(Math.abs(look.yaw() - yaw) < 100);
                    camera.aim(yaw,pitch,look.yaw(),look.pitch(),Motor.LookMode.COMBAT,false,tick,3113 + tick);
                    turns++;
                }
                if (target.ready(tick,Vec3d.fromPolar(pitch,yaw),.22)) {
                    releasedAt = tick;
                    break;
                }
                for (int i = tick * rate / 20; i < (tick + 1) * rate / 20 && camera.active; i++) {
                    camera.step(camera.yawError(yaw,camera.targetYaw), camera.targetPitch - pitch, 1.0 / rate);
                    yaw += camera.yawStep;
                    pitch += camera.pitchStep;
                }
            }
            assertTrue(releasedAt >= 20 && releasedAt < 46, rate + " Hz, released " + releasedAt);
            assertTrue(turns > 0 && turns < 9);
        }
    }
}
