package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.Pathfinder.MoveKind.*;
import static org.junit.jupiter.api.Assertions.*;

final class SteeringTest {
    private static final BlockPos FROM = new BlockPos(-8, 24, 1);

    private static Pathfinder.Step step(BlockPos to, Pathfinder.MoveKind kind) {
        return new Pathfinder.Step(FROM, to, kind, List.of(), List.of(), 6);
    }

    @Test
    void nearbyTreadCentersDoNotSteerTheCameraAcrossTheStairwell() {
        for (var edge : List.of(step(FROM.west().down(), STAIR_DOWN), step(FROM.west().down(), DROP),
                step(FROM.west().up(), STEP_UP), step(FROM.west(), WALK))) {
            for (double offset : new double[] {-.10, .09, -.04, .11}) {
                // The center is now nearly underfoot. Its bearing can be sideways or even behind us.
                Vec3d pos = Vec3d.ofBottomCenter(edge.to()).add(-.05, 0, offset);
                assertEquals(90, RouteExecutor.travelYaw(edge, pos), .01);
            }
        }
        assertEquals(-180, MathHelper.wrapDegrees(RouteExecutor.travelYaw(step(FROM.north().up(), STEP_UP),
            Vec3d.ofBottomCenter(FROM))), .01, "a bend must change heading immediately");
        assertEquals(-45, RouteExecutor.travelYaw(step(FROM.south().east(), DIAGONAL),
            Vec3d.ofBottomCenter(FROM)), .01);
        assertTrue(RouteExecutor.travelYaw(step(FROM.west(), WALK), Vec3d.ofBottomCenter(FROM).add(0, 0, .4)) > 90,
            "steer back toward the lane after a real sideways displacement");
    }

    @Test
    void straightCutsVaryAcrossTheFaceWithoutAlternatingLeftAndRight() {
        Vec3d eye = Vec3d.ofBottomCenter(FROM).add(-.12, 1.62, .08);
        var down = step(FROM.west().down(), STAIR_DOWN);
        for (int i = 0; i < 3; i++) {
            BlockPos cut = down.to().up(i);
            Vec3d hit = Motor.routeCutPoint(eye, cut, down, i % 2 == 0 ? .31 : .69);
            assertEquals(eye.z, hit.z, 1e-8);
            assertTrue(hit.x < eye.x);
            assertEquals(cut, BlockPos.ofFloored(hit));
            assertNotEquals(Vec3d.ofCenter(cut), hit);
        }
        var up = step(FROM.north().up(), STEP_UP);
        Vec3d ceiling = Motor.routeCutPoint(eye, FROM.up(2), up, .66);
        assertEquals(eye.x, ceiling.x, 1e-8);
        assertTrue(ceiling.z < eye.z, "break headroom looking forward, not back");
        assertEquals(FROM.up(2), BlockPos.ofFloored(ceiling));
        assertNull(Motor.routeCutPoint(eye, FROM.east(), down, .36), "a side target needs its own visible face");
        assertNull(Motor.routeCutPoint(eye.add(0, 0, .75), down.to(), down, .36), "outside the tread, use normal face search");
    }

    @Test
    void aVerticalSwingDoesNotGenerateSidewaysMotionAndFineAimSettlesAfterARetarget() {
        for (double dt : new double[] {1.0 / 120, 1.0 / 60, .05}) {
            var motion = new CameraMotion();
            double pitch = 0;
            for (int i = 0; i < 1 / dt; i++) {
                motion.step(0, 65 - pitch, dt, Motor.LookMode.NORMAL, 1, 65, .16);
                assertEquals(0, motion.yawStep, 1e-8);
                pitch += motion.pitchStep;
            }
            assertEquals(65, pitch, .1);
            for (int i = 0; i < .10 / dt; i++) motion.step(100, 8, dt, Motor.LookMode.NORMAL, 1, 100, -.15);
            double yawError = .25, pitchError = -50;
            for (int i = 0; i < 1 / dt; i++) {
                motion.step(yawError, pitchError, dt, Motor.LookMode.FINE, .88, 50, .14);
                yawError -= motion.yawStep;
                pitchError -= motion.pitchStep;
                assertTrue(yawError >= -1e-8 && yawError <= .25, "sideways momentum cannot carry through a new support face");
            }
            assertEquals(0, Math.hypot(yawError, pitchError), .1);
        }
    }

    @Test
    void briefClearingsAndInterruptedPursuitDoNotPumpTheSprintKey() {
        var gait = new Motor.SprintCadence();
        for (int i = 0; i < 30; i++) {
            assertFalse(gait.sprint(i % 4 != 3, false, false), "short approach followed by a walk or aim gap");
        }
        boolean running = false;
        for (int i = 0; i < 12; i++) running = gait.sprint(true, running, false);
        assertTrue(running);
        assertFalse(gait.sprint(true, false, false), "vanilla cancelled sprint despite a held request");
        for (int i = 0; i < 8; i++) assertFalse(gait.sprint(true, false, false));
        running = false;
        for (int i = 0; i < 4; i++) running = gait.sprint(true, running, false);
        assertTrue(running);
        assertFalse(gait.sprint(false, true, false), "footing or sneak can always veto sprint immediately");
        assertFalse(gait.sprint(true, true, false), "a lingering vanilla sprint does not re-arm the key");
        for (int i = 0; i < 7; i++) assertFalse(gait.sprint(true, false, false));
        for (int i = 0; i < 30; i++) assertFalse(gait.sprint(true, false, i % 7 == 0), "attacks or collisions");
        running = false;
        for (int i = 0; i < 14; i++) running = gait.sprint(true, running, false);
        assertTrue(running, "a sustained clear chase still runs");
    }

    @Test
    void restartingAnOrdinaryWalkCannotAccidentallyDoubleTapForward() {
        var gait = new Motor.SprintCadence();
        gait.recordForward(true, true);
        assertFalse(gait.wouldDoubleTap(), "holding forward does not cause a second tap");
        gait.recordForward(true, true);
        gait.recordForward(false, true);
        assertTrue(gait.wouldDoubleTap());
        for (int i = 0; i < 4; i++) gait.recordForward(false, true);
        assertFalse(gait.wouldDoubleTap(), "the original tap is now seven ticks old");
        gait.recordForward(true, false);
        gait.recordForward(false, false);
        assertFalse(gait.wouldDoubleTap(), "midair steering is not a grounded tap");
    }
}
