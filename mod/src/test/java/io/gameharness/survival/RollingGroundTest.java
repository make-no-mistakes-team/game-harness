package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.Pathfinder.MoveKind.*;
import static org.junit.jupiter.api.Assertions.*;

final class RollingGroundTest {
    private static Pathfinder.Step stride(BlockPos start, BlockPos end) {
        var type = start.getY() < end.getY() ? STEP_UP : start.getY() > end.getY() ? DROP : WALK;
        return new Pathfinder.Step(start, end, type, List.of(), List.of(), 6);
    }

    private static List<Pathfinder.Step> hill(int side) {
        var steps = new ArrayList<Pathfinder.Step>();
        var feet = new BlockPos(-4, 97, 8);
        // A diagonal route among hummocks. Consecutive turns change the
        // next foot placement, though the broad course remains the same.
        int[] rises = {1, 1, -1, 1, 0, -1, 1, -1, -1, 0};
        for (int i = 0; i < rises.length; i++) {
            var next = ((i & 1) == 0 ? feet.south() : feet.east(side)).up(rises[i]);
            steps.add(stride(feet, next));
            feet = next;
        }
        return steps;
    }

    private record Trip(double pan, double tilt, int strafes, int forward, double high, double low) {}

    private static Trip walk(List<Pathfinder.Step> steps, float yaw, double hz, boolean shortPlans) {
        var camera = new CameraMotion();
        var rng = new SplittableRandom(106);
        float pitch = 7;
        double pan = 0, tilt = 0, low = pitch, high = pitch;
        int strafes = 0, forward = 0, last = -1;
        double dt = 1 / hz;
        for (double t = 0; t < steps.size() * .5 - .0001; t += dt) {
            int tick = (int) Math.floor(t * 20 + .00001), index = tick / 10;
            var step = steps.get(index);
            var view = shortPlans ? steps.subList(0, index + 1) : steps;
            if (tick != last) {
                var pos = Vec3d.ofBottomCenter(step.from()).lerp(Vec3d.ofBottomCenter(step.to()), (tick % 10) * .1);
                last = tick;
                camera.observe(pos, yaw);
                camera.focusTravel(pos, yaw, RouteExecutor.travelYaw(view, index, pos),
                    RouteExecutor.travelPitch(view, index), Double.POSITIVE_INFINITY, tick, rng.nextLong());
                camera.aim(yaw, pitch, camera.travelYaw, camera.travelPitch, Motor.LookMode.NORMAL, true, tick, rng.nextLong());
                var keys = Motor.walkKeys(RouteExecutor.travelYaw(step, pos), yaw);
                if (keys.forward() > 0) forward++;
                if (keys.right() != 0) strafes++;
            }
            camera.step(camera.yawError(yaw, camera.targetYaw), camera.targetPitch - pitch, dt);
            yaw += (float) camera.yawStep;
            pitch += (float) camera.pitchStep;
            low = Math.min(low, pitch);
            high = Math.max(high, pitch);
            pan += Math.abs(camera.yawStep);
            tilt += Math.abs(camera.pitchStep);
        }
        return new Trip(pan, tilt, strafes, forward, high, low);
    }

    @Test void lookAlongTheRouteInsteadOfFollowingEveryRiseAndFall() {
        for (int side : new int[]{1, -1}) for (int hz : new int[]{20, 30, 60, 120, 144}) {
            var trip = walk(hill(side), -45 * side, hz, false);
            assertTrue(trip.pan < 175 && trip.tilt < 87, trip.toString());
            assertTrue(trip.high - trip.low < 32, trip.toString());
            assertTrue(trip.forward > 75 && trip.strafes > 30, trip.toString());
        }
    }

    @Test void aSingleVisibleRiserNeverDemandsAWholeCameraReversal() {
        var trip = walk(hill(1), -45, 60, true);
        assertTrue(trip.tilt < 100 && trip.pan < 235, trip.toString());
        assertTrue(trip.forward > 70, trip.toString());
    }

    @Test void faceTheNewBearingAtARealCornerAndInspectALargeDrop() {
        var start = BlockPos.ORIGIN;
        var motion = new CameraMotion();
        float yaw = 0;
        for (int i = 0; i < 30; i++) {
            var p = new Vec3d(i > 3 ? (i - 3) * .2 : 0, 0, Math.min(3, i) * .2);
            motion.observe(p, yaw);
            motion.focusTravel(p, yaw, i < 3 ? 0 : -90, 8, 8, i, 0x7f7f7f);
            motion.aim(yaw, 8, motion.travelYaw, 8, Motor.LookMode.NORMAL, true, i, 0x8080);
            motion.step(motion.yawError(yaw, motion.travelYaw), 0, .05);
            yaw += (float) motion.yawStep;
        }
        assertEquals(0, MathHelper.wrapDegrees(yaw + 90), 3);
        assertTrue(RouteExecutor.travelPitch(List.of(stride(start, start.east().down(3))), 0) >= 26);
    }

    @Test void descendingHillsideKeepsPitchCalmWithoutFloorWhiplash() {
        var steps = new ArrayList<Pathfinder.Step>();
        var feet = new BlockPos(0, 108, 0);
        for (int i = 0; i < 12; i++) {
            var next = feet.add(1, -1, (i & 1) == 0 ? 1 : 0);
            steps.add(stride(feet, next));
            feet = next;
        }
        var trip = walk(steps, -45, 60, false);
        assertTrue(trip.high <= 24, "downhill travel pitch must stay calm near human ~10-20 deg, got " + trip);
        assertTrue(trip.high - trip.low <= 16, "downhill pitch must not bob violently per step, got " + trip);
        assertTrue(trip.tilt < 40, "downhill total pitch travel must stay calm, got " + trip);
    }
}
