package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.Pathfinder.MoveKind.*;
import static org.junit.jupiter.api.Assertions.*;

final class GazeContinuityTest {
    private static final Motor.RouteAim AIM = new Motor.RouteAim(71);

    private static Pathfinder.Step step(BlockPos from, BlockPos to, Pathfinder.MoveKind kind) {
        List<BlockPos> places = switch (kind) {
            case PILLAR, BRIDGE, PLACE_STEP -> List.of(to.down());
            default -> List.of();
        };
        return new Pathfinder.Step(from, to, kind, List.of(), places, 6);
    }

    @Test
    void aLevelApproachFromTheTableKeepsTheNextCutInSightUntilTheSwing() {
        var a = BlockPos.ORIGIN;
        var stone = a.south(5).down();
        var goal = MiningFace.quarryApproach(stone, null);
        var steps = List.of(step(a, a.south(), WALK), step(a.south(), a.south(2), WALK),
            step(a.south(2), a.south(3), WALK));
        var path = new Pathfinder.Plan(steps, true, a.south(3), true);
        var eye = Vec3d.ofBottomCenter(a).add(0, 1.62, 0);
        var gaze = Vec3d.fromPolar(43, 0);
        for (int tick = 0; tick < 15; tick++) {
            var from = eye.add(0, 0, tick * .21);
            var target = RouteExecutor.approachView(path, tick / 5, goal.workTarget(), from);
            assertEquals(Vec3d.ofCenter(stone), target);
            assertFalse(Motor.previewNeeded(from, gaze, target), "continue looking down on stride " + tick);
        }
        var trunk = a.south(5).up();
        var tree = new MiningFace.Pursuit().stance(trunk, false, null);
        assertEquals(Vec3d.ofCenter(trunk), RouteExecutor.approachView(path, 0, tree.workTarget(), eye));
        assertNull(RouteExecutor.approachView(path, 0, Pathfinder.Goal.near(stone, 2).workTarget(), eye));
        assertNull(RouteExecutor.approachView(path, 0, a.north(), eye));
        assertNull(RouteExecutor.approachView(path, 0, a.south(8), eye));
        assertNull(RouteExecutor.approachView(new Pathfinder.Plan(steps, false, a.south(3), true), 0, stone, eye));
        for (var kind : List.of(BRIDGE, STEP_UP, DROP, SWIM, DIG_WALK, OPEN_DOOR)) {
            var uneven = new Pathfinder.Plan(List.of(steps.getFirst(), step(a.south(), a.south(2), kind)),
                true, a.south(2), true);
            assertNull(RouteExecutor.approachView(uneven, 0, stone, eye), "protect " + kind);
        }
    }

    @Test
    void wallAndOpenSpansStayOnTheWorkSideWhileSneakingOntoEachNewBlock() {
        for (Direction forward : List.of(Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST)) {
            int dx = forward.getOffsetX(), dz = forward.getOffsetZ();
            var a = BlockPos.ORIGIN;
            var b = a.offset(forward);
            var c = b.offset(forward);
            var chain = List.of(step(a, b, BRIDGE), step(b, c, BRIDGE), step(c, c.offset(forward), WALK));
            Direction side = dx == 0 ? Direction.EAST : Direction.NORTH;
            var wall = new Motor.PlacementHit(b.down().offset(side), side.getOpposite(),
                Vec3d.ofCenter(b.down()).add(.51 * side.getOffsetX(), 0, .51 * side.getOffsetZ()));
            var lip = new Motor.PlacementHit(a.down(), forward, Vec3d.ofCenter(a.down()).add(.49 * dx, 0, .49 * dz));
            for (double stride : new double[] {-.96, -.55, -.34, 0, .43, .56, .72}) {
                Vec3d eye = Vec3d.ofBottomCenter(b).add(stride * dx, 1.27, stride * dz);
                var target = RouteExecutor.workPreview(chain, 0, eye, 0, wall, AIM);
                assertEquals(wall.point().add(dx, 0, dz), target, "anticipate the next wall contact");
                assertTrue(pitch(eye, target) > 37, "no return to horizon while walking");
                Vec3d behind = RouteExecutor.workPreview(chain, 0, eye, 0, lip, AIM).subtract(eye);
                assertTrue(behind.x * dx + behind.z * dz < 0 && behind.y < -1);
                assertEquals(0, behind.x * dz - behind.z * dx, .001, "no spin while crossing the lip");
                assertNull(RouteExecutor.workPreview(chain, 1, eye, 0, wall, AIM), "release on the way ashore");
            }
        }
    }

    @Test
    void pillarSeriesPreservesBearingInTheAirButFirstAcquiresRequiredHeadroom() {
        var a = BlockPos.ORIGIN;
        var first = step(a, a.up(), PILLAR);
        var next = step(a.up(), a.up(2), PILLAR);
        var obstructed = new Pathfinder.Step(next.from(), next.to(), PILLAR, List.of(a.up(3)), next.toPlace(), 8);
        for (float yaw : new float[] {13, 118, 270, -355}) {
            for (double height : new double[] {1.27, 1.62, 2.8}) {
                Vec3d eye = Vec3d.ofBottomCenter(a.up()).add(.11, height, -.09);
                Vec3d floor = RouteExecutor.workPreview(List.of(first, next), 0, eye, yaw, null, AIM);
                assertEquals(a, BlockPos.ofFloored(floor));
                assertEquals(0, MathHelper.wrapDegrees(Math.toDegrees(Math.atan2(eye.x - floor.x, floor.z - eye.z)) - yaw), .01);
                double pitch = pitch(eye, floor);
                assertTrue(pitch > 79 && pitch < 89);
                assertFalse(RouteExecutor.isPillarFloorAimed((float) pitch, false), "a preview cannot authorize the jump");
                Vec3d ceiling = RouteExecutor.workPreview(List.of(first, obstructed), 0, eye, yaw, null, AIM);
                assertEquals(a.up(3), BlockPos.ofFloored(ceiling));
            }
        }
    }

    @Test
    void descendingCutsStayWithinTheTreadWithoutSharingOneExactYaw() {
        double min = 180, max = -180;
        for (int i = 1; i <= 20; i++) {
            BlockPos a = BlockPos.ORIGIN.east(i).down(i);
            BlockPos b = a.east().down();
            var walk = step(a.west().up(), a, STAIR_DOWN);
            var cut = new Pathfinder.Step(a, b, STAIR_DOWN, List.of(b.up(2), b.up(), b), List.of(), 10);
            Vec3d eye = Vec3d.ofBottomCenter(a).add(0, 1.62, 0);
            var initial = RouteExecutor.workPreview(List.of(walk, cut), 0, eye, -90, null, AIM);
            assertEquals(b.up(2), BlockPos.ofFloored(initial));
            for (BlockPos block : cut.toBreak()) {
                var point = AIM.cut(eye, block, cut, -90);
                assertEquals(block, BlockPos.ofFloored(point));
                assertEquals(Math.signum(initial.z - eye.z), Math.signum(point.z - eye.z));
                double deviation = Math.toDegrees(Math.atan2(point.z - eye.z, point.x - eye.x));
                assertTrue(Math.abs(deviation) < 7, "face along the stair, not the opposite wall");
                min = Math.min(min, deviation);
                max = Math.max(max, deviation);
            }
        }
        assertTrue(max - min > 4, "a long excavation is not a single locked sight plane");
    }

    @Test
    void risingCourseLooksUpBeforeTakeoffAndRelaxesAtTheCrest() {
        var a = BlockPos.ORIGIN;
        var b = a.south();
        var c = b.south().up();
        var d = c.south().up();
        var steps = List.of(step(a, b, WALK), step(b, c, STEP_UP), step(c, d, STEP_UP), step(d, d.south(), WALK));
        float level = RouteExecutor.travelPitch(steps, 3);
        float climb = RouteExecutor.travelPitch(steps, 1);
        assertTrue(RouteExecutor.travelPitch(steps, 0) < level - 5);
        assertTrue(climb < RouteExecutor.travelPitch(steps, 2));
        assertTrue(RouteExecutor.travelPitch(steps, 2) < level);
        var back = List.of(steps.getFirst(), step(b, a, BRIDGE));
        assertNull(RouteExecutor.workPreview(back, 0, Vec3d.ofCenter(b), 0, null, AIM));
        assertEquals(level, RouteExecutor.travelPitch(back, 0), .001);
    }

    @Test
    void changesOfVantageNotElapsedTimeShiftAQuietLaneFixation() {
        var motion = new CameraMotion();
        motion.observe(Vec3d.ZERO, 0);
        motion.focusTravel(Vec3d.ZERO, 0, 0, 6, 8, 0, 0);
        float firstYaw = motion.travelYaw, firstPitch = motion.travelPitch;
        for (int tick = 1; tick < 100; tick++) {
            motion.focusTravel(new Vec3d(0, 0, .05), 0, 1, 5, 8, tick, tick * 99999L);
            assertEquals(firstYaw, motion.travelYaw);
            assertEquals(firstPitch, motion.travelPitch);
        }
        motion.focusTravel(new Vec3d(0, 0, 4), 0, 0, 6, 8, 101, 0xffffff);
        assertTrue(motion.travelYaw > firstYaw + 4 && motion.travelPitch > firstPitch + 4);
        assertTrue(Math.abs(motion.travelYaw) < 6);
    }

    @Test
    void aReleasedPreviewCannotFinishTurningOrCancelTheClutchThatReplacedIt() {
        var motion = new CameraMotion();
        motion.aim(0, 0, 100, -20, Motor.LookMode.NORMAL, true, 1, 11);
        motion.step(100, -20, .04);
        motion.releaseUnclaimedTravel(2);
        assertFalse(motion.active);
        assertEquals(0, motion.yawStep);
        motion.aim(0, 0, 100, -20, Motor.LookMode.NORMAL, true, 3, 21);
        motion.step(100, -20, .04);
        motion.aim(0, 0, 0, 86, Motor.LookMode.COMBAT, false, 4, 33);
        motion.releaseUnclaimedTravel(4);
        assertTrue(motion.active);
        double pitch = 0;
        for (int i = 0; i < 30; i++) {
            motion.step(0, 86 - pitch, 1.0 / 60);
            assertEquals(0, motion.yawStep);
            assertTrue(motion.pitchStep >= 0);
            pitch += motion.pitchStep;
        }
        assertEquals(86, pitch, .1);
        motion.reset();
        assertFalse(motion.active);
    }

    @Test
    void longVerticalTransfersHaveAVelocityPeakAndThenRest() {
        double slow = transferPeak(0x0202), brisk = transferPeak(0xff03);
        assertTrue(brisk > slow * 1.15, "successive gestures need not use the same tempo");
    }

    private static double transferPeak(long sample) {
        var motion = new CameraMotion();
        double yaw = 0, pitch = -75, peak = 0, cruiseMin = Double.POSITIVE_INFINITY;
        for (int frame = 0; frame < 180; frame++) {
            if (frame % 6 == 0) motion.aim((float) yaw, (float) pitch, 0, 75,
                Motor.LookMode.NORMAL, false, frame / 6, sample);
            motion.step(-yaw, 75 - pitch, 1.0 / 120);
            if (pitch > -39 && pitch < 24) {
                peak = Math.max(peak, motion.pitchStep * 120);
                cruiseMin = Math.min(cruiseMin, motion.pitchStep * 120);
            }
            if (frame >= 155) {
                assertEquals(0, motion.yawStep, "no tremor after acquisition");
                assertEquals(0, motion.pitchStep);
            }
            yaw += motion.yawStep;
            pitch += motion.pitchStep;
        }
        assertEquals(75, pitch, .1);
        assertEquals(0, yaw, .1);
        assertTrue(peak - cruiseMin > 18, "avoid a flat speed cap across the middle of a long stroke");
        return peak;
    }

    @Test
    void aComfortableTravelFixationIsNotEnoughForAPreciseAction() {
        var motion = new CameraMotion();
        motion.aim(0, 0, .45f, .3f, Motor.LookMode.NORMAL, true, 1, 21);
        motion.step(.45, .3, .03);
        assertEquals(0, motion.yawStep);
        assertEquals(0, motion.pitchStep);
        motion.aim(0, 0, .45f, .3f, Motor.LookMode.FINE, false, 2, 13);
        motion.step(.45, .3, .03);
        assertTrue(motion.yawStep > 0 && motion.pitchStep > 0);
    }

    private static double pitch(Vec3d eye, Vec3d point) {
        return Math.toDegrees(Math.atan2(eye.y - point.y, Math.hypot(point.x - eye.x, point.z - eye.z)));
    }
}
