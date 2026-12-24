package io.gameharness.survival;

import io.gameharness.survival.mixin.AgentSprintAccess;
import java.util.HashMap;
import java.util.List;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.Pathfinder.MoveKind.*;
import static org.junit.jupiter.api.Assertions.*;

final class TravelGazeTest {
    @Test
    void centeringAndSwimmingInALocalLoopCannotWindUpTheCamera() {
        var motion = new CameraMotion();
        float yaw = 10;
        for (int tick = 0; tick < 240; tick++) {
            double angle = tick * Math.PI / 20;
            motion.observe(new Vec3d(Math.cos(angle), 0, Math.sin(angle)), yaw);
            float heading = (float) Math.toDegrees(angle);
            assertEquals(yaw, motion.travelYaw(yaw, heading, .45, tick), .001);
            float target = motion.travelYaw(yaw, heading, 1.3, tick);
            yaw = advance(motion, yaw, target, Motor.LookMode.NORMAL);
            assertTrue(Math.abs(yaw - 10) < 180, "local laps must not become camera laps");
        }
        // A real departure is not constrained by the old bank's gaze.
        for (int tick = 240; tick < 275; tick++) {
            motion.observe(new Vec3d(5 + (tick - 240) * .2, 0, 0), yaw);
            yaw = advance(motion, yaw, motion.travelYaw(yaw, 260, 6, tick), Motor.LookMode.NORMAL);
        }
        assertEquals(0, MathHelper.wrapDegrees(yaw - 260), .2);
    }

    @Test
    void repeatedQuarterTurnScansReturnThroughTheFront() {
        var motion = new CameraMotion();
        float yaw = 350, left = yaw, right = yaw;
        for (int tick = 0; tick < 320; tick++) {
            motion.observe(Vec3d.ZERO, yaw);
            float target = motion.scanYaw(yaw, 350 + 90 * (tick / 30));
            yaw = advance(motion, yaw, target, Motor.LookMode.SCAN);
            left = Math.min(left, yaw);
            right = Math.max(right, yaw);
        }
        assertTrue(left < 280 && right > 420, "inspect both flanks");
        assertTrue(right - left < 340, "do not circle the same stance");
    }

    @Test
    void aShieldCheckDoesNotStartAnotherTurnOnEveryRetreatTick() {
        var motion = new CameraMotion();
        float yaw = 0;
        motion.observe(Vec3d.ZERO, yaw);
        for (int tick = 0; tick < 25; tick++) {
            float target = tick % 3 == 2 ? 0 : motion.travelYaw(yaw, 179, 6, tick);
            yaw = advance(motion, yaw, target, Motor.LookMode.NORMAL);
        }
        assertEquals(0, yaw, .1);
        for (int tick = 25; tick < 50; tick++) {
            yaw = advance(motion, yaw, motion.travelYaw(yaw, 179, 6, tick), Motor.LookMode.NORMAL);
        }
        assertEquals(179, yaw, .2, "commit to a sustained retreat");
        for (int tick = 0; tick < 20; tick++) yaw = advance(motion, yaw, -3, Motor.LookMode.COMBAT);
        assertEquals(-3, yaw, .2, "reacquire a threat without completing a revolution");
    }

    private static float advance(CameraMotion motion, float yaw, float target, Motor.LookMode mode) {
        motion.aim(yaw, 0, target, 0, mode, false, 0, 153);
        for (int frame = 0; frame < 3; frame++) {
            motion.step(motion.yawError(yaw, target), 0, 1.0 / 60);
            yaw += (float) motion.yawStep;
        }
        return yaw;
    }

    @Test
    void climbingAndLightingCanReachBothHorizontalFacesWithoutChangingYaw() {
        var eye = new Vec3d(-.4, 2.62, .55);
        for (float yaw : new float[] {0, 90, 177, -66}) {
            for (var block : List.of(new BlockPos(-1, 0, 0), new BlockPos(-1, 3, 0))) {
                var point = Motor.columnAim(eye, block, yaw);
                assertEquals(block, BlockPos.ofFloored(point));
                assertEquals(0, MathHelper.wrapDegrees(Math.toDegrees(Math.atan2(eye.x - point.x, point.z - eye.z)) - yaw), .01);
            }
        }
        assertNull(Motor.columnAim(eye, new BlockPos(0, 3, 0), 0), "never borrow a neighbor's face");
    }

    @Test
    void stairGazeAnticipatesTheBendButNotAnImmediateBacktrack() {
        var a = BlockPos.ORIGIN;
        var b = a.south().up();
        var first = step(a, b, STEP_UP);
        var eye = Vec3d.ofBottomCenter(a);
        float bend = RouteExecutor.travelYaw(List.of(first, step(b, b.west().up(), STEP_UP)), 0, eye);
        assertTrue(bend > 10 && bend < 45);
        assertEquals(0, RouteExecutor.travelYaw(List.of(first, step(b, a, STAIR_DOWN)), 0, eye), .01);
    }

    @Test
    void startRequiresSpaceBeyondTheNextTreadButARunnerCanFinishTheStraight() {
        var a = BlockPos.ORIGIN;
        var straight = List.of(step(a, a.east(), WALK), step(a.east(), a.east(2), WALK),
            step(a.east(2), a.east(3), WALK), step(a.east(3), a.east(4), WALK));
        assertTrue(RouteExecutor.sprintRunway(straight, 0, false));
        assertFalse(RouteExecutor.sprintRunway(straight, 2, false));
        assertTrue(RouteExecutor.sprintRunway(straight, 2, true));
        assertFalse(RouteExecutor.sprintRunway(straight, 3, true));
        for (var last : List.of(step(a.east(3), a.east(3).north(), WALK), step(a.east(3), a.east(4).up(), STEP_UP))) {
            assertFalse(RouteExecutor.sprintRunway(List.of(straight.get(0), straight.get(1), straight.get(2), last), 0, false));
        }
    }

    @Test
    void walkingDisarmsVanillasSecondTapWithoutDelayingTheStride() {
        int[] tapTimer = {7};
        AgentSprintAccess driver = ticks -> tapTimer[0] = ticks;
        assertFalse(Motor.sprintInput(driver, true, false));
        assertEquals(0, tapTimer[0], "the next forward edge must not become a sprint");
        assertTrue(Motor.sprintInput(driver, true, true), "retain a deliberate launch");
        assertFalse(Motor.sprintInput(driver, false, true), "no sprint while braking");
    }

    @Test void broadDiagonalBendsAreNotTheEndOfAContinuousRun() {
        var a = BlockPos.ORIGIN;
        var along = List.of(step(a, a.east(), WALK), step(a.east(), a.east(2).north(), DIAGONAL),
            step(a.east(2).north(), a.east(3).north(), WALK),
            step(a.east(3).north(), a.east(4).north(2), DIAGONAL));
        assertTrue(RouteExecutor.sprintRunway(along, 0, false));
        var turn = List.of(along.getFirst(), along.get(1),
            step(a.east(2).north(), a.east(2).north(2), WALK),
            step(a.east(2).north(2), a.east(2).north(3), WALK));
        assertFalse(RouteExecutor.sprintRunway(turn, 0, false), "a right angle needs a fresh approach");
    }

    @Test void startOnARealShortRouteAndKeepTheBrakeForTheEnd() {
        VanillaTags.load();
        var sight = new Perception(null, false);
        var from = BlockPos.ORIGIN;
        var steps = new java.util.ArrayList<Pathfinder.Step>();
        for (int x = 0; x <= 6; x++) {
            var p = from.east(x);
            if (x != 0) steps.add(step(p.west(), p, WALK));
            for (int z = -1; z <= 1; z++) {
                sight.recordObserved(p.south(z).down(), Blocks.SOUL_SAND.getDefaultState(), false);
                sight.recordObserved(p.south(z), Blocks.AIR.getDefaultState(), false);
                sight.recordObserved(p.south(z).up(), Blocks.AIR.getDefaultState(), false);
            }
        }
        var gait = new Motor.SprintCadence();
        boolean running = false;
        for (int tick = 0; tick < 25; tick++) {
            int idx = tick / 5;
            var pos = new Vec3d(.5 + tick * .2, -.125, .5);
            boolean open = RouteExecutor.sprintRunway(steps, idx, running);
            boolean permitted = open && (running || Motor.clearRunway(sight, pos, 1, 0));
            running = gait.sprint(permitted, running, false, open);
            if (tick >= 2) assertTrue(running, "hold along solid ground at " + tick);
        }
        assertFalse(gait.sprint(RouteExecutor.sprintRunway(steps, 5, true), true, false, false));
        sight.recordObserved(from.east(3).down(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(Motor.clearRunway(sight, new Vec3d(.5, -.125, .5), 1, 0));
    }

    @Test void checkedTravelResumesAfterARealBrakeButNotAfterALostSprint() {
        for (boolean hit : new boolean[]{false, true}) {
            var gait = new Motor.SprintCadence();
            boolean running = false;
            for (int i = 0; i < 21; i++) running = gait.sprint(true, running, false, true);
            assertTrue(running);
            assertFalse(gait.sprint(false, true, hit, false));
            for (int i = 1; i < 4; i++) assertFalse(gait.sprint(true, false, false, true));
            assertEquals(!hit, gait.sprint(true, false, false, true));
        }
    }

    @Test void straightObservedSegmentCanStartTheNextRunButAStopStillWins() {
        var a = BlockPos.ORIGIN;
        var lane = List.of(step(a, a.east(), WALK), step(a.east(), a.east(2), WALK),
            step(a.east(2), a.east(3), WALK));
        assertTrue(RouteExecutor.sprintRunway(lane, 0, false));
        assertFalse(RouteExecutor.sprintRunway(lane, 1, false));
        assertFalse(RouteExecutor.sprintRunway(lane, 2, true));
        var edge = new java.util.ArrayList<>(lane);
        edge.add(step(a.east(3), a.east(4).down(), DROP));
        assertFalse(RouteExecutor.sprintRunway(edge, 0, false));
    }

    @Test void oneStepUpWithAWideExitCarriesMomentumUntilActualTouchdown() {
        VanillaTags.load();
        var a = BlockPos.ORIGIN;
        var lip = a.south().up();
        var map = new HashMap<BlockPos, BlockState>();
        var walk = new java.util.ArrayList<Pathfinder.Step>();
        walk.add(step(a, lip, STEP_UP));
        for (int i = 0; i < 4; i++) {
            var p = lip.south(i);
            if (i > 0) walk.add(step(p.north(), p, WALK));
            for (int dx = -1; dx <= 1; dx++) {
                var land = p.east(dx);
                map.put(land.down(), Blocks.NETHERRACK.getDefaultState());
                for (int j = 0; j < 3; j++) map.put(land.up(j), Blocks.AIR.getDefaultState());
            }
        }
        var pos = Vec3d.ofBottomCenter(a);
        assertTrue(RouteExecutor.riseLane(walk, 0, pos, 0, map::get, null));
        assertFalse(RouteExecutor.riseLane(walk, 0, pos, 40, map::get, null));
        assertEquals(3, RouteExecutor.afterRise(walk, 0));
        var touchdown = Vec3d.ofBottomCenter(lip.south(2));
        assertFalse(RouteExecutor.reached(touchdown, false, walk.get(2), false, false));
        assertTrue(RouteExecutor.reached(touchdown, true, walk.get(2), false, false));
        var shelf = lip.south(2).east().down();
        map.remove(shelf);
        assertFalse(RouteExecutor.riseLane(walk, 0, pos, 0, map::get, null));
        map.put(shelf, Blocks.LAVA.getDefaultState());
        assertFalse(RouteExecutor.riseLane(walk, 0, pos, 0, map::get, null));
        walk.set(2, step(lip.south(), lip.south().east(), WALK));
        assertEquals(1, RouteExecutor.afterRise(walk, 0));
        assertFalse(RouteExecutor.riseLane(walk, 0, pos, 0, map::get, null));
    }

    @Test
    void runningClimbLeavesRoomForTheFirstTwoTicksAndKeepsAFullLanding() {
        VanillaTags.load();
        for (var face : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            double dx = face.getOffsetX(), dz = face.getOffsetZ();
            var start = new BlockPos(-7, 63, 23);
            var terrain = new HashMap<BlockPos, BlockState>();
            for (int i = 0; i <= 5; i++) {
                var land = start.offset(face, i).up(i < 2 ? 0 : 1);
                for (int side = -1; side <= 1; side++)
                    terrain.put(land.offset(face.rotateYClockwise(), side).down(), Blocks.SAND.getDefaultState());
            }
            java.util.function.Function<BlockPos, BlockState> live = p ->
                terrain.getOrDefault(p, Blocks.AIR.getDefaultState());
            var pos = Vec3d.ofBottomCenter(start);
            var velocity = new Vec3d(.15 * dx, 0, .15 * dz);
            for (double offset : new double[]{-.30, -.03, .17}) {
                var run = pos.add(dx * offset, 0, dz * offset);
                assertTrue(DryJump.runningRise(run, velocity, dx, dz, dx, dz, terrain::get, live));
                assertTrue(1.5 - offset > .48 + .29 + .3, "the shoulder clears the lip");
            }
            // Full vanilla sprint speed (~0.28 b/tick) must still qualify for a running rise.
            var fullSprint = new Vec3d(.28 * dx, 0, .28 * dz);
            assertTrue(DryJump.runningRise(pos, fullSprint, dx, dz, dx, dz, terrain::get, live));
            assertFalse(DryJump.runningRise(pos, velocity, dx, dz, dz, -dx, terrain::get, live));
            assertFalse(DryJump.runningRise(pos, Vec3d.ZERO, dx, dz, dx, dz, terrain::get, live));
            var far = pos.add(-dx, 0, -dz);
            assertFalse(DryJump.runningRise(far, velocity, dx, dz, dx, dz, terrain::get, live));
            var landing = start.offset(face, 3);
            assertFalse(DryJump.runningRise(pos, velocity, dx, dz, dx, dz,
                p -> p.equals(landing) ? null : terrain.get(p), live), "missing landing");
            for (var hazard : List.of(Blocks.AIR, Blocks.LAVA, Blocks.ICE, Blocks.CACTUS, Blocks.POWDER_SNOW)) {
                for (var risk : List.of(landing, landing.offset(face.rotateYClockwise()))) {
                    assertFalse(DryJump.runningRise(pos, velocity, dx, dz, dx, dz, terrain::get,
                        p -> p.equals(risk) ? hazard.getDefaultState() : live.apply(p)));
                }
            }
            terrain.put(start.offset(face, 2).up(3), Blocks.OAK_LEAVES.getDefaultState());
            assertFalse(DryJump.runningRise(pos, velocity, dx, dz, dx, dz, terrain::get, live));
        }
    }

    @Test
    void aSprintCannotStartInMidairAboveARollingSeriesOfLedges() {
        VanillaTags.load();
        var sight = new Perception(null, false);
        var a = BlockPos.ORIGIN;
        var pos = Vec3d.ofBottomCenter(a);
        for (int i = 1; i <= 3; i++) {
            var feet = a.east(i);
            sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(feet.down(), Blocks.STONE.getDefaultState(), false);
        }
        assertTrue(Motor.clearRunway(sight, pos, 1, 0));
        assertFalse(Motor.clearRunway(sight, pos.add(0, 1, 0), 1, 0));
        sight.recordObserved(a.east(3).down(), Blocks.AIR.getDefaultState(), false);
        assertFalse(Motor.clearRunway(sight, pos, 1, 0));
    }

    @Test
    void terrainRunwayAllowsSafeSingleBlockStepsButRejectsDropsAndHazards() {
        VanillaTags.load();
        var sight = new Perception(null, false);
        var a = BlockPos.ORIGIN;
        var pos = Vec3d.ofBottomCenter(a);
        // Step up 1 block at +1, level at +2, step down 1 block at +3.
        sight.recordObserved(a.east(1), Blocks.SAND.getDefaultState(), false);
        sight.recordObserved(a.east(1).up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(a.east(1).up(2), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(a.east(2).down(), Blocks.SAND.getDefaultState(), false);
        sight.recordObserved(a.east(2), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(a.east(2).up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(a.east(3).down(2), Blocks.SAND.getDefaultState(), false);
        sight.recordObserved(a.east(3).down(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(a.east(3), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(a.east(3).up(), Blocks.AIR.getDefaultState(), false);
        assertFalse(Motor.clearRunway(sight, pos, 1, 0), "strict level runway still rejects dunes");
        assertTrue(Motor.clearTerrainRunway(sight, pos, 1, 0), "open-country runway allows +/- 1 block steps");
        // Two-block drop at +3 must be rejected.
        sight.recordObserved(a.east(3).down(2), Blocks.AIR.getDefaultState(), false);
        assertFalse(Motor.clearTerrainRunway(sight, pos, 1, 0));
        // Water hazard at +3 must be rejected.
        sight.recordObserved(a.east(3).down(2), Blocks.SAND.getDefaultState(), false);
        sight.recordObserved(a.east(3).down(), Blocks.WATER.getDefaultState(), false);
        assertFalse(Motor.clearTerrainRunway(sight, pos, 1, 0));
    }

    @Test
    void lavaSideStepDownRequiresAlignmentAndTwoDryLanesAllTheWayThrough() {
        VanillaTags.load();
        var a = BlockPos.ORIGIN;
        var drop = step(a, a.east().down(), DROP);
        var center = Vec3d.ofBottomCenter(a);
        assertTrue(RouteExecutor.terraceAligned(drop, center, Vec3d.ZERO, -90));
        assertFalse(RouteExecutor.terraceAligned(drop, center, Vec3d.ZERO, -75));
        assertFalse(RouteExecutor.terraceAligned(drop, center.add(0, 0, .28), Vec3d.ZERO, -90));
        assertFalse(RouteExecutor.terraceAligned(drop, center, new Vec3d(0, 0, -.05), -90));
        var map = new HashMap<BlockPos, BlockState>();
        var b = drop.to();
        for (var feet : List.of(b, b.east(), b.south(), b.east().south())) {
            map.put(feet.down(), Blocks.STONE.getDefaultState());
            map.put(feet, Blocks.AIR.getDefaultState());
            map.put(feet.up(), Blocks.AIR.getDefaultState());
        }
        map.put(b.north(), Blocks.LAVA.getDefaultState());
        assertTrue(RouteExecutor.dryTerrace(drop, map::get, map::get));
        var changed = new HashMap<>(map);
        changed.put(b.east(), Blocks.LAVA.getDefaultState());
        assertFalse(RouteExecutor.dryTerrace(drop, map::get, changed::get), "fresh lava across the runout");
        map.remove(b.south().down());
        assertFalse(RouteExecutor.dryTerrace(drop, map::get, map::get), "one-wide ledge");
    }

    @Test void turnTowardAnExposedLandingOnceWithoutShufflingOnTheApproach() {
        var lip = BlockPos.ORIGIN;
        var drop = step(lip, lip.south().down(), DROP);
        assertTrue(RouteExecutor.liningUp(drop, true, true, false, 0));
        assertFalse(RouteExecutor.liningUp(drop, false, true, false, 0));
        assertFalse(RouteExecutor.liningUp(drop, true, false, false, -.2));
        assertFalse(RouteExecutor.liningUp(drop, true, true, true, 0));
        assertFalse(RouteExecutor.onApproach(drop, new Vec3d(.74, 0, .48)));
        var center = new Vec3d(.54, 0, .48);
        assertTrue(RouteExecutor.onApproach(drop, center));
        for (int hz : new int[]{20, 30, 60, 144}) {
            for (float initial : new float[]{-124, 135, 174, -168}) {
                var motion = new CameraMotion();
                float yaw = initial, pitch = 66;
                int frame = 0;
                for (; frame < hz * 1.5 && !RouteExecutor.terraceAligned(drop, center, Vec3d.ZERO, yaw); frame++) {
                    if (frame == 0 || frame * 20 / hz != (frame - 1) * 20 / hz)
                        motion.aim(yaw, pitch, 0, 28, Motor.LookMode.NORMAL, false, true, frame * 20 / hz, frame + 1);
                    motion.step(MathHelper.wrapDegrees(-yaw), 28 - pitch, 1.0 / hz);
                    yaw += (float) motion.yawStep;
                    pitch += (float) motion.pitchStep;
                }
                assertTrue(RouteExecutor.terraceAligned(drop, center, Vec3d.ZERO, yaw), "landing turn at " + hz);
                assertTrue(frame * 20.0 / hz < 29, "start walking within the travel budget");
            }
        }
    }

    @Test void theFarCornerOfARecessCanBrakeASkewedStepEvenWithAClearCenter() {
        VanillaTags.load();
        for (var dir : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            var sight = new Perception(null, false);
            var side = dir.rotateYCounterclockwise();
            var from = BlockPos.ORIGIN;
            var lower = from.offset(dir).down();
            var drop = step(from, lower, DROP);
            for (var stand : List.of(from, lower, lower.offset(side), lower.offset(side.getOpposite()))) {
                sight.recordObserved(stand.down(), Blocks.OBSIDIAN.getDefaultState(), false);
                for (int h = 0; h < 3; h++) sight.recordObserved(stand.up(h), Blocks.AIR.getDefaultState(), false);
            }
            for (var stop : List.of(lower.offset(dir), lower.offset(dir).offset(side.getOpposite()))) {
                sight.recordObserved(stop, Blocks.OBSIDIAN.getDefaultState(), false);
                sight.recordObserved(stop.up(), Blocks.AIR.getDefaultState(), false);
            }
            var lava = lower.offset(dir).offset(side);
            sight.recordObserved(lava, Blocks.LAVA.getDefaultState(), false);
            var guard = new FootingGuard(p -> {
                var cell = sight.getObserved(p);
                return cell == null ? Blocks.AIR.getDefaultState() : cell;
            }, sight::getObserved);
            var pos = Vec3d.ofBottomCenter(from).add(.71 * dir.getOffsetX(), 0, .71 * dir.getOffsetZ());
            int dx = dir.getOffsetX(), dz = dir.getOffsetZ();
            float straight = (float) Math.toDegrees(Math.atan2(-dx, dz));
            double yaw = Math.toRadians(straight - 70);
            var keys = Motor.walkKeys(straight, (float) Math.toDegrees(yaw));
            double x = (-keys.forward() * Math.sin(yaw) - keys.right() * Math.cos(yaw)) * Math.sqrt(.5);
            double z = (keys.forward() * Math.cos(yaw) - keys.right() * Math.sin(yaw)) * Math.sqrt(.5);
            assertEquals(FootingGuard.Action.BRAKE, guard.check(pos, Vec3d.ZERO, x, z, false, false, lower, true, 20));
            assertTrue(PortalWorksite.exposedDrop(sight, from, lower), "align before the diagonal corner");
            assertTrue(RouteExecutor.dryTerrace(drop, sight::getObserved, sight::getObserved));
            assertTrue(RouteExecutor.terraceAligned(drop, pos, Vec3d.ZERO, straight));
            assertEquals(FootingGuard.Action.WALK, guard.check(pos, Vec3d.ZERO, dx, dz, false, false, lower, true, 20));
            sight.recordObserved(lower.offset(dir), Blocks.LAVA.getDefaultState(), false);
            assertFalse(PortalWorksite.dryApproach(sight, lower).allowsStep(drop));
        }
    }

    @Test void aSingleStepHollowWithAnIntactFarWallCanBeEnteredFromEverySide() {
        VanillaTags.load();
        for (var dir : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            var drop = step(BlockPos.ORIGIN, BlockPos.ORIGIN.offset(dir).down(), DROP);
            var b = drop.to();
            var map = new HashMap<BlockPos, BlockState>();
            for (var lane : List.of(b, b.offset(dir.rotateYClockwise()))) {
                map.put(lane.down(), Blocks.OBSIDIAN.getDefaultState());
                map.put(lane, Blocks.AIR.getDefaultState());
                map.put(lane.up(), Blocks.AIR.getDefaultState());
                map.put(lane.offset(dir), Blocks.STONE.getDefaultState());
                map.put(lane.offset(dir).up(), lane.equals(b) ? Blocks.AIR.getDefaultState() : Blocks.COBBLESTONE.getDefaultState());
            }
            assertTrue(RouteExecutor.dryTerrace(drop, map::get, map::get));
            var changed = new HashMap<>(map);
            changed.put(b.offset(dir), Blocks.AIR.getDefaultState());
            assertFalse(RouteExecutor.dryTerrace(drop, map::get, changed::get));
            changed.put(b.offset(dir), Blocks.STONE.getDefaultState());
            changed.put(b.offset(dir).up(), Blocks.LAVA.getDefaultState());
            assertFalse(RouteExecutor.dryTerrace(drop, map::get, changed::get));
            map.remove(b);
            assertFalse(RouteExecutor.dryTerrace(drop, map::get, map::get));
        }
    }

    private static Pathfinder.Step step(BlockPos from, BlockPos to, Pathfinder.MoveKind kind) {
        return new Pathfinder.Step(from, to, kind, List.of(), List.of(), 6);
    }
}
