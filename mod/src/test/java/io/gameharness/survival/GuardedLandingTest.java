package io.gameharness.survival;

import static io.gameharness.survival.RouteExecutor.LandingInput.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class GuardedLandingTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static Box body(Vec3d pos) { return Box.of(pos.add(0, .9, 0), .6, 1.8, .6); }

    private static final class Bank {
        final Perception sight = new Perception(null, false);
        final ObsidianCut work = new ObsidianCut();
        final BlockPos rim = new BlockPos(-7, 62, 15);
        final BlockPos lower, stack, flow;
        final Direction dir, side;
        final FootingGuard guard = new FootingGuard(this::live, sight::getObserved);

        Bank(Direction dir, boolean mirror) {
            this.dir = dir;
            side = mirror ? dir.rotateYClockwise() : dir.rotateYCounterclockwise();
            lower = rim.offset(dir).down();
            stack = lower.offset(side, 3).offset(dir);
            flow = lower.offset(side).offset(dir);
            var cut = rim.offset(side).down(2);
            work.begin(cut, Items.OBSIDIAN, 0, 1);
            work.confirm(cut, 2);
            work.reclaimed(3);
            tread(rim);
            tread(lower);
            tread(lower.offset(dir));
            tread(lower.offset(side));
            // The route to the drop goes around the opposite side of the
            // pool. The nearest turn on the stack side is not safe.
            for (int i = 0; i <= 3; i++) tread(lower.offset(side.getOpposite()).offset(dir, i));
            for (int i = 0; i <= 3; i++) tread(lower.offset(dir, 3).offset(side, i));
            tread(stack.offset(dir));
            tread(stack);
            sight.recordObserved(flow, Blocks.LAVA.getDefaultState(), false);
            see(cut.up(), 4);
            see(stack, 5);
        }

        void tread(BlockPos p) {
            sight.recordObserved(p.down(), Blocks.OBSIDIAN.getDefaultState(), false);
            for (int dy = 0; dy <= 2; dy++) sight.recordObserved(p.up(dy), Blocks.AIR.getDefaultState(), false);
        }

        BlockState live(BlockPos p) {
            var value = sight.getObserved(p);
            return value == null ? Blocks.AIR.getDefaultState() : value;
        }

        void see(BlockPos p, int tick) {
            var pos = Vec3d.ofBottomCenter(p);
            work.observe(Items.OBSIDIAN, 7, pos, Box.of(pos.add(0, .125, 0), .25, .25, .25), tick);
        }

        BlockPos follow(Vec3d pos, int tick) {
            return work.followDrift(sight, pos, body(pos), tick, 0, true,
                p -> current(p) && current(p.up()) && current(p.down()), this::current);
        }

        boolean current(BlockPos p) { return ObsidianCut.unchanged(sight, this::live, p); }

        Vec3d edge() {
            return Vec3d.ofBottomCenter(rim).add(.7 * dir.getOffsetX(), 0, .7 * dir.getOffsetZ());
        }
    }

    private static Vec3d keys(Vec3d pos, Vec3d target, float yaw) {
        double dx = target.x - pos.x, dz = target.z - pos.z;
        if (Math.hypot(dx, dz) < .05) return Vec3d.ZERO;
        var keys = Motor.walkKeys((float) Math.toDegrees(Math.atan2(-dx, dz)), yaw);
        double angle = Math.toRadians(yaw);
        return new Vec3d(-keys.forward() * Math.sin(angle) - keys.right() * Math.cos(angle), 0,
            keys.forward() * Math.cos(angle) - keys.right() * Math.sin(angle)).normalize();
    }

    @Test void theItemFacingKeysBrakeButTheSelectedLandingCanFinishThroughTheSameGuard() {
        for (var dir : Direction.Type.HORIZONTAL) for (boolean mirror : List.of(false, true)) {
            var scene = new Bank(dir, mirror);
            var pos = scene.edge();
            var step = new Pathfinder.Step(scene.rim, scene.lower, Pathfinder.MoveKind.DROP, List.of(), List.of(), 9);
            float yaw = RouteExecutor.landingYaw(step) + (mirror ? 67 : -67);
            var old = keys(pos, Vec3d.ofBottomCenter(scene.lower), yaw);
            assertEquals(FootingGuard.Action.BRAKE, scene.guard.check(pos, Vec3d.ZERO, old.x, old.z,
                false, false, scene.lower, true, 20));
            descend(scene, yaw);
            descend(new Bank(dir, mirror), RouteExecutor.landingYaw(step) + (mirror ? -150 : 150));
        }
    }

    /** Exercise the same selector, camera, stance, discrete keys, guard and
     * route clock. Approximate a normal boot stride on a full cube. */
    private static void descend(Bank scene, float initial) {
        Vec3d pos = scene.edge(), v = Vec3d.ZERO;
        var executor = new RouteExecutor(null, null, scene.sight);
        var memory = executor.memory();
        var camera = new CameraMotion();
        var sight = scene.sight;
        float yaw = initial, pitch = 12;
        assertEquals(scene.lower, scene.follow(Vec3d.ofBottomCenter(scene.rim), 6));
        var plan = scene.work.descent();
        assertNotNull(plan);
        var step = plan.steps().getFirst();
        assertTrue(PortalWorksite.dryApproach(sight, scene.lower).allowsStep(step));
        assertTrue(PortalWorksite.exposedDrop(sight, step.from(), step.to()));
        assertTrue(TaskRunner.stageDriftLanding(executor, plan, 6));
        for (int t = 0; t < 24; t++) {
            assertFalse(memory.stalled(pos, true, t, step, RouteExecutor.landingYaw(step)));
            assertFalse(executor.stepTimedOut(step, 42));
        }
        assertNull(scene.follow(pos, 27));
        boolean grounded = true;
        for (int tick = 28; tick <= 68; tick++) {
            Vec3d target;
            if (grounded) {
                scene.see(scene.stack, tick);
                assertEquals(scene.lower, scene.follow(pos, tick));
                assertSame(plan, scene.work.descent());
                assertTrue(TaskRunner.stageDriftLanding(executor, scene.work.descent(), tick));
                assertTrue(RouteExecutor.liningUp(step, true, true, false, pos.y));
                assertFalse(memory.stalled(pos, true, tick, step, yaw), "turn interrupted at " + tick);
                var input = RouteExecutor.landingInput(step, pos, body(pos), v, yaw, sight::getObserved, scene::live);
                assertNotEquals(CENTER, input);
                target = input == ADVANCE ? RouteExecutor.landingStride(step, pos) : pos;
                camera.aim(yaw, pitch, RouteExecutor.landingYaw(step), 28, Motor.LookMode.NORMAL, false, true, tick, tick);
            } else {
                assertFalse(memory.stalled(pos, false, tick));
                target = RouteExecutor.flightTarget(step, v);
            }
            assertFalse(executor.stepTimedOut(step, 42), "step clock expired at " + tick);
            var input = keys(pos, target, yaw);
            var action = scene.guard.check(pos, v, input.x, input.z, false, false, null, grounded, 20);
            assertNotEquals(FootingGuard.Action.BRAKE, action);
            assertNotEquals(FootingGuard.Action.EDGE, action);
            if (action == FootingGuard.Action.STEER) input = keys(pos, pos.add(scene.guard.steering()), yaw);
            v = v.add(input.multiply(grounded ? .098 : .0196));
            pos = pos.add(v);
            assertFalse(body(pos).intersects(new Box(scene.flow)));
            boolean heel = RouteExecutor.supportsPlayer(body(pos), scene.rim.down());
            if (!grounded && pos.y <= scene.lower.getY()) {
                pos = new Vec3d(pos.x, scene.lower.getY(), pos.z);
                assertTrue(RouteExecutor.reached(pos, true, step, false, true), "missed touchdown " + pos);
                scene.see(scene.stack, tick);
                assertEquals(scene.lower.offset(scene.side.getOpposite()), scene.follow(pos, tick));
                assertNull(scene.work.descent());
                return;
            }
            double drag = grounded ? .546 : .91;
            grounded = heel;
            v = new Vec3d(v.x * drag, grounded ? 0 : (v.y - .08) * .98, v.z * drag);
            camera.step(camera.yawError(yaw, camera.targetYaw), camera.targetPitch - pitch, .05);
            yaw += camera.yawStep;
            pitch += camera.pitchStep;
        }
        fail("never landed");
    }

    @Test void noReleaseOverLostFootingChangedLavaOrAnUnconfirmedRunout() {
        var scene = new Bank(Direction.SOUTH, false);
        var pos = scene.edge();
        assertEquals(scene.lower, scene.follow(Vec3d.ofBottomCenter(scene.rim), 6));
        var step = scene.work.descent().steps().getFirst();
        assertEquals(HOLD, RouteExecutor.landingInput(step, pos, body(pos), Vec3d.ZERO, -67,
            scene.sight::getObserved, scene::live));
        for (BlockPos changed : List.of(scene.lower, scene.lower.down(), scene.rim.down(), scene.lower.south(),
                scene.lower.west().south())) {
            assertEquals(HOLD, RouteExecutor.landingInput(step, pos, body(pos), Vec3d.ZERO, 0,
                scene.sight::getObserved, p -> p.equals(changed) ? Blocks.LAVA.getDefaultState() : scene.live(p)));
        }
        assertEquals(HOLD, RouteExecutor.landingInput(step, pos, body(pos), Vec3d.ZERO, 0,
            p -> p.equals(scene.lower.south()) ? null : scene.sight.getObserved(p), scene::live));
        assertEquals(HOLD, RouteExecutor.landingInput(step, pos, body(pos).offset(0, 0, .2), Vec3d.ZERO, 0,
            scene.sight::getObserved, scene::live));
        scene.sight.recordObserved(scene.lower.south(), Blocks.LAVA.getDefaultState(), false);
        scene.see(scene.stack, 28);
        assertNull(scene.follow(pos, 28));
        assertEquals(scene.rim, scene.work.heldRim(body(pos)));
        assertFalse(PortalWorksite.dryApproach(scene.sight, scene.lower).allowsStep(step));
    }

    @Test void aLostStackOrChangedPathCannotAuthorizeTheOldDropOrRestartItsDeadline() {
        var scene = new Bank(Direction.SOUTH, false);
        var pos = scene.edge();
        assertEquals(scene.lower, scene.follow(Vec3d.ofBottomCenter(scene.rim), 6));
        var plan = scene.work.descent();
        assertNull(scene.follow(pos, 27));
        assertEquals(scene.rim, scene.work.heldRim(body(pos)));
        scene.see(scene.stack, 28);
        assertEquals(scene.lower, scene.follow(pos, 28));
        assertSame(plan, scene.work.descent());
        scene.sight.recordObserved(scene.lower.west(), Blocks.WATER.getDefaultState(), false);
        assertNull(scene.follow(pos, 29));
        scene.tread(scene.lower.west());
        scene.see(scene.stack, 130);
        assertEquals(scene.lower, scene.follow(pos, 130));
        assertSame(plan, scene.work.descent());
        assertNull(scene.follow(pos, 133));
    }

    @Test void unchangedOrOscillatingAimAndRepeatedPlansCannotBuyAnUnlimitedTurn() {
        for (int change : new int[]{0, 1, 2}) {
            var scene = new Bank(Direction.SOUTH, false);
            var pos = scene.edge();
            var executor = new RouteExecutor(null, null, scene.sight);
            var memory = executor.memory();
            assertEquals(scene.lower, scene.follow(Vec3d.ofBottomCenter(scene.rim), 6));
            var original = scene.work.descent().steps().getFirst();
            int timeout = -1;
            for (int t = 1; t <= 60; t++) {
                float yaw = change == 0 ? 150 : 150 - t % 5;
                Pathfinder.Step step = change == 2 ? new Pathfinder.Step(original.from(), original.to(),
                    original.kind(), List.of(), List.of(), 1 + t) : original;
                if (memory.stalled(pos, true, t, step, yaw)) {
                    timeout = t;
                    assertFalse(memory.block(step, t));
                    assertTrue(memory.blocks(original));
                    assertFalse(TaskRunner.stageDriftLanding(executor, scene.work.descent(), t + 1));
                    assertTrue(memory.block(original, t + 1));
                    break;
                }
            }
            assertTrue(timeout > 0 && timeout <= 56);
            if (change == 0) assertEquals(32, timeout);
        }
    }
}
