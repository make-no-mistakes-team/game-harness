package io.gameharness.survival;

import java.util.HashMap;
import java.util.List;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.Pathfinder.MoveKind.*;
import static org.junit.jupiter.api.Assertions.*;

final class CornerWalkTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos start = new BlockPos(-7, 64, 13);
    private final HashMap<BlockPos, BlockState> seen = new HashMap<>();

    private Pathfinder.Step lane(Direction forward, Direction wall) {
        seen.clear();
        for (int z = 0; z < 3; z++) for (int x = -1; x <= 1; x++) {
            var foot = start.offset(forward, z).offset(wall, x);
            seen.put(foot.down(), Blocks.STONE.getDefaultState());
            seen.put(foot, x == 1 && z > 0 ? Blocks.OBSIDIAN.getDefaultState() : Blocks.AIR.getDefaultState());
            seen.put(foot.up(), Blocks.AIR.getDefaultState());
        }
        return new Pathfinder.Step(start, start.offset(forward), WALK, List.of(), List.of(), 4.2);
    }

    private static Vec3d along(Direction dir, double distance) {
        return new Vec3d(dir.getOffsetX() * distance, 0, dir.getOffsetZ() * distance);
    }

    // Approximate level stone under constant gaze. Use actual key selection,
    // friction and a solid corner. This tests drift and repeated key requests,
    // not vanilla collision timing or the footing guard.
    private int cross(Direction forward, Direction wall, double sideways, double drift, float yaw,
                      boolean correct, boolean longLook) {
        return cross(forward, wall, sideways, drift, yaw, correct, longLook ? 2 : 1, false);
    }

    private int cross(Direction forward, Direction wall, double sideways, double drift, float yaw,
                      boolean correct, int look, boolean lowerShoulder) {
        var step = lane(forward, wall);
        if (lowerShoulder) {
            var adjacent = start.offset(wall);
            seen.put(adjacent.down(), Blocks.AIR.getDefaultState());
            seen.put(adjacent.down(2), Blocks.STONE.getDefaultState());
        }
        Vec3d center = Vec3d.ofBottomCenter(start), normal = along(forward, 1), side = along(wall, 1);
        Vec3d pos = center.add(normal.multiply(.2)).add(side.multiply(sideways));
        Vec3d velocity = side.multiply(drift);
        double sin = Math.sin(Math.toRadians(yaw)), cos = Math.cos(Math.toRadians(yaw));
        for (int t = 0; t < 24; t++) {
            var target = correct ? RouteExecutor.cornerClearance(step, pos, velocity, seen::get) : null;
            if (target == null) target = center.add(normal.multiply(look));
            Vec3d d = target.subtract(pos);
            var keys = Motor.walkKeys((float) Math.toDegrees(Math.atan2(-d.x, d.z)), yaw);
            double f = keys.forward(), r = keys.right();
            Vec3d keysWorld = new Vec3d(-f * sin - r * cos, 0, f * cos - r * sin).normalize();
            Vec3d next = velocity.add(keysWorld.multiply(.098));
            Vec3d projected = pos.add(next).subtract(center);
            if (projected.dotProduct(side) > .20 && projected.dotProduct(normal) > .20) {
                if (pos.subtract(center).dotProduct(normal) <= .200001) {
                    projected = projected.subtract(normal.multiply(projected.dotProduct(normal) - .2));
                    next = next.subtract(normal.multiply(next.dotProduct(normal)));
                } else {
                    projected = projected.subtract(side.multiply(projected.dotProduct(side) - .2));
                    next = next.subtract(side.multiply(next.dotProduct(side)));
                }
            }
            velocity = next.multiply(.546);
            pos = center.add(projected);
            if (RouteExecutor.reached(pos, true, step, false, false)) return t + 1;
        }
        return 24;
    }

    @Test void turnOffAStairWhileTheTrailingFootStillOverhangsTheLowerTread() {
        assertEquals(24, cross(Direction.EAST, Direction.SOUTH, .36, 0, 246, false, 4, true));
        for (var dir : Direction.Type.HORIZONTAL) {
            var side = dir.rotateYClockwise();
            float yaw = dir.getPositiveHorizontalDegrees() - 24;
            for (double offset : new double[]{.23, .36, .44}) {
                assertTrue(cross(dir, side, offset, 0, yaw, true, 4, true) < 10, "blocked at " + dir);
                assertTrue(cross(dir, side.getOpposite(), offset, 0, yaw + 48, true, 4, true) < 10);
            }
        }
    }

    @Test void thePreviousKeysCanPushIntoBothCornersUntilTimeout() {
        assertEquals(24, cross(Direction.NORTH, Direction.WEST, .80, 0, 134, false, true));
        assertEquals(24, cross(Direction.WEST, Direction.SOUTH, .21, .011, 40, false, true));
        assertTrue(cross(Direction.NORTH, Direction.WEST, .80, 0, 134, true, true) < 10);
        assertTrue(cross(Direction.WEST, Direction.SOUTH, .21, .011, 40, true, true) < 10);
    }

    @Test void aHeldWorkBearingCannotStrandALateralApproach() {
        for (var dir : Direction.Type.HORIZONTAL) for (var wall : List.of(dir.rotateYClockwise(), dir.rotateYCounterclockwise())) {
            for (float yaw = 0; yaw < 360; yaw += 5) for (double offset : new double[] { .18, .32, .80 }) {
                for (boolean longLook : List.of(false, true)) {
                    int steps = cross(dir, wall, offset, .07, yaw, true, longLook);
                    assertTrue(steps < 12, dir + " " + wall + " yaw " + yaw + " offset " + offset + " long " + longLook + " ticks " + steps);
                }
            }
        }
    }

    @Test void doNotRecenterAWideBendOrOverrideAFlightOrUnseenFloor() {
        var step = lane(Direction.EAST, Direction.SOUTH);
        var pos = Vec3d.ofBottomCenter(start).add(0, 0, .35);
        assertNotNull(RouteExecutor.cornerClearance(step, pos, Vec3d.ZERO, seen::get));
        assertNull(RouteExecutor.cornerClearance(step, pos, new Vec3d(0, 0, -.13), seen::get));
        assertNull(RouteExecutor.cornerClearance(step, pos.add(0, .7, 0), Vec3d.ZERO, seen::get));
        assertNull(RouteExecutor.cornerClearance(new Pathfinder.Step(start, step.to().down(), DROP, List.of(), List.of(), 7),
            pos, Vec3d.ZERO, seen::get));
        seen.put(step.to().south(), Blocks.AIR.getDefaultState());
        assertNull(RouteExecutor.cornerClearance(step, pos, Vec3d.ZERO, seen::get));
        seen.put(step.to().south().up(), Blocks.STONE.getDefaultState());
        assertNotNull(RouteExecutor.cornerClearance(step, pos, Vec3d.ZERO, seen::get));
        seen.remove(start.down());
        assertNull(RouteExecutor.cornerClearance(step, pos, Vec3d.ZERO, seen::get));
    }

    @Test void aDryRunoutCannotRearmSwimmingOnTheSameStride() {
        var first = lane(Direction.EAST, Direction.SOUTH);
        var next = new Pathfinder.Step(first.to(), first.to().east(), WALK, List.of(), List.of(), 4.2);
        var steps = List.of(first, next);
        seen.put(start.north(), Blocks.WATER.getDefaultState());
        var guard = new FootingGuard(seen::get, seen::get);
        var pos = Vec3d.ofBottomCenter(start).add(0, 0, -.22);
        assertEquals(Vec3d.ofBottomCenter(next.to()), RouteExecutor.computeLookaheadTarget(steps, 0, false, null));
        var target = RouteExecutor.computeLookaheadTarget(steps, 0, true, null);
        assertEquals(Vec3d.ofBottomCenter(first.to()), target);
        assertFalse(Motor.waterStroke(guard, true, true, false, false, pos, target, .20));
        assertFalse(Motor.waterStroke(guard, true, true, false, false, pos, target, .25));
    }
}
