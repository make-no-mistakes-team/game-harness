package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class StairFlightTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos start = new BlockPos(-8, 41, 12);
    private final Perception sight = new Perception(null, false);

    private List<Pathfinder.Step> stairs(Direction dir) {
        var side = dir.rotateYClockwise();
        for (int i = 0; i <= 8; i++) {
            var p = start.offset(dir, i).down(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int y = 0; y <= 2; y++) {
                sight.recordObserved(p.up(y), Blocks.AIR.getDefaultState(), false);
                for (int x : new int[]{-1, 1})
                    sight.recordObserved(p.up(y).offset(side, x), Blocks.BASALT.getDefaultState(), false);
            }
        }
        var end = start.offset(dir, 8).down(8);
        var plan = new Pathfinder().search(sight, null, start, Pathfinder.Goal.near(end, 0), TerrainPassage.WALK);
        assertTrue(plan.complete());
        assertEquals(8, plan.steps().size());
        return plan.steps();
    }

    record Run(int ticks, int brakes) {}

    // Approximate normal gravity, landing contact under the trailing
    // heel and key acceleration. Every rise/drop needs an actual contact
    // in the target cell. Do not waive arrival for a later stair.
    private Run descend(Direction dir, float angle, double offset) {
        var steps = stairs(dir);
        var guard = new FootingGuard(sight::getObserved, sight::getObserved);
        var drive = new Locomotion(guard, sight, new Motor.WorkStance());
        var axis = new Vec3d(dir.getOffsetX(), 0, dir.getOffsetZ());
        var side = new Vec3d(-axis.z, 0, axis.x);
        var origin = Vec3d.ofBottomCenter(start);
        var pos = origin.add(side.multiply(offset));
        var velocity = axis.multiply(.10).add(0, -.0784, 0);
        boolean grounded = true;
        int idx = 0, brakes = 0;
        for (int tick = 0; tick < 100; tick++) {
            if (RouteExecutor.reached(pos, grounded, steps.get(idx), false, idx == steps.size() - 1)) {
                assertEquals(steps.get(idx).to(), BlockPos.ofFloored(pos));
                if (++idx == steps.size()) return new Run(tick, brakes);
            }
            var step = steps.get(idx);
            drive.beginTick();
            float yaw = RouteExecutor.travelYaw(steps, idx, pos) + angle;
            var next = idx + 1 < steps.size() ? steps.get(idx + 1) : null;
            var target = grounded ? Vec3d.ofBottomCenter(step.to())
                : RouteExecutor.descentTarget(step, next, pos, velocity, sight::getObserved);
            var delta = target.subtract(pos);
            drive.toward(grounded ? Locomotion.Mode.LANDING : Locomotion.Mode.WALK, delta.horizontalLength(),
                (float) Math.toDegrees(Math.atan2(-delta.x, delta.z)), yaw, false, false, false,
                grounded ? step.to() : null);
            var keys = drive.resolve(new Locomotion.Body(pos, velocity, yaw, 20, grounded, false, false, false),
                false, false, false);
            assertFalse(keys.jump() || keys.sprint() || keys.sneak());
            if (keys.forward() < 0) brakes++;
            var motion = velocity.add(keys.direction(yaw).multiply(grounded ? .098 : .0196));
            double drag = grounded ? .546 : .91;
            var projected = pos.add(motion);
            double lateral = projected.subtract(origin).dotProduct(side);
            if (Math.abs(lateral) > .2) {
                projected = projected.subtract(side.multiply(lateral - Math.copySign(.2, lateral)));
                motion = motion.subtract(side.multiply(motion.dotProduct(side)));
            }
            int floor = (int) Math.floor(projected.subtract(origin).dotProduct(axis) + .2);
            assertTrue(floor >= 0 && floor <= 8);
            double top = origin.y - floor;
            grounded = projected.y <= top && pos.y >= top;
            pos = grounded ? projected.withAxis(Direction.Axis.Y, top) : projected;
            velocity = new Vec3d(motion.x * drag, grounded ? -.0784 : (motion.y - .08) * .98, motion.z * drag);
        }
        throw new AssertionError("missed stair " + idx + " at " + pos);
    }

    @Test void noRepeatedReverseKeyOnAContinuousProtectedFlight() {
        for (var dir : Direction.Type.HORIZONTAL) {
            for (int angle : new int[]{0, -4, 4}) {
                var result = descend(dir, angle, .06);
                assertTrue(result.brakes() <= 7, dir + " yaw " + angle + " " + result);
                assertTrue(result.ticks() <= 62, result.toString());
            }
        }
    }

    @Test void keepBrakingForAChangedLandingExposedShoulderOrTurn() {
        var steps = stairs(Direction.SOUTH);
        var first = steps.get(0);
        var next = steps.get(1);
        var pos = Vec3d.ofBottomCenter(start).add(0, -.0784, .85);
        var v = new Vec3d(0, -.155232, .11);
        var brake = RouteExecutor.flightTarget(first, v);
        assertEquals(pos, RouteExecutor.descentTarget(first, next, pos, v, sight::getObserved));
        assertEquals(brake, RouteExecutor.descentTarget(first, null, pos, v, sight::getObserved));
        var turn = new Pathfinder.Step(first.to(), first.to().west().down(), Pathfinder.MoveKind.DROP,
            List.of(), List.of(), 8);
        assertEquals(brake, RouteExecutor.descentTarget(first, turn, pos, v, sight::getObserved));
        for (var changed : List.of(first.to().west(), next.to().east(), next.to().up(2), next.to().down())) {
            assertEquals(brake, RouteExecutor.descentTarget(first, next, pos, v,
                p -> p.equals(changed) ? Blocks.LAVA.getDefaultState() : sight.getObserved(p)));
            assertEquals(brake, RouteExecutor.descentTarget(first, next, pos, v,
                p -> p.equals(changed) ? null : sight.getObserved(p)));
        }
        for (var changed : List.of(v.add(.07, 0, 0), v.add(0, .3, 0), v.add(0, 0, .20))) {
            assertEquals(RouteExecutor.flightTarget(first, changed),
                RouteExecutor.descentTarget(first, next, pos, changed, sight::getObserved));
        }
    }
}
