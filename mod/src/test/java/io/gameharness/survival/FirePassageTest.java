package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class FirePassageTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos entry = new BlockPos(-28, 73, 4);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private BlockPos corridor(Direction dir, Direction side, Block floor) {
        var site = entry.offset(dir, 12);
        for (int i = -1; i <= 11; i++) {
            var p = entry.offset(dir, i);
            see(p.down(), floor);
            see(p, Blocks.AIR);
            see(p.up(), Blocks.AIR);
            see(p.up(2), Blocks.NETHER_BRICKS);
            for (int x : new int[]{-1, 1}) {
                var wall = p.offset(side, x);
                see(wall.down(), floor);
                see(wall, Blocks.BASALT);
                see(wall.up(), Blocks.BASALT);
            }
        }
        see(site, Blocks.SPAWNER);
        for (int i : new int[]{4, 5}) {
            var flame = entry.offset(dir, i).offset(side);
            see(flame, i == 4 ? Blocks.SOUL_FIRE : Blocks.FIRE);
            see(flame.up(), Blocks.AIR);
        }
        return site;
    }

    @Test void passAFlameOnOneSideOnlyThroughTheWitnessedFlatOpening() {
        for (var dir : Direction.Type.HORIZONTAL) for (var side : List.of(dir.rotateYClockwise(), dir.rotateYCounterclockwise())) {
            for (var floor : List.of(Blocks.NETHER_BRICKS, Blocks.SOUL_SAND)) {
                var site = corridor(dir, side, floor);
                var plan = BlazeAccess.walk(paths, sight, entry, site, false);
                assertNotNull(plan);
                assertTrue(plan.complete());
                assertTrue(BlazeHunt.lookout(sight, plan.bestNode(), site));
                assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
                assertTrue(plan.steps().stream().allMatch(s -> s.to().equals(s.from().offset(dir))));
                var lane = plan.steps().stream().filter(s -> s.kind() == Pathfinder.MoveKind.FIRE_LANE).toList();
                assertEquals(3, lane.size());
                assertEquals(entry.offset(dir, 6), lane.getLast().to());
                cross(lane, side, floor == Blocks.SOUL_SAND);
            }
        }
    }

    // Starting off center with lateral velocity requires a correction
    // before contact. Approximate a guarded walk with ground drag.
    private void cross(List<Pathfinder.Step> lane, Direction side, boolean recessed) {
        var guard = new FootingGuard(sight::getObserved, sight::getObserved);
        var motor = new Locomotion(guard, sight, new Motor.WorkStance());
        var memory = new RouteMemory();
        var across = new Vec3d(side.getOffsetX(), 0, side.getOffsetZ());
        var center = Vec3d.ofBottomCenter(lane.getFirst().from()).add(0, recessed ? -.125 : 0, 0);
        var pos = center.add(across.multiply(.16));
        var speed = across.multiply(.01);
        int index = 0, onStep = 0;
        for (int tick = 0; tick < 110; tick++) {
            var step = lane.get(index);
            if (RouteExecutor.reached(pos, true, step, false, false)) {
                if (++index == lane.size()) return;
                step = lane.get(index);
                onStep = 0;
            }
            assertTrue(++onStep <= 42);
            assertFalse(memory.stalled(pos, true, tick));
            assertTrue(FirePassage.valid(step, sight::getObserved));
            float yaw = RouteExecutor.landingYaw(step);
            var aim = FirePassage.steer(step, pos, speed, yaw).subtract(pos);
            motor.beginTick();
            motor.toward(Locomotion.Mode.WALK, aim.horizontalLength(),
                (float) Math.toDegrees(Math.atan2(-aim.x, aim.z)), yaw, false, false, true, null);
            var keys = motor.resolve(new Locomotion.Body(pos, speed, yaw, 20, true, false, false, false),
                false, false, false);
            assertTrue(keys.sneak());
            assertFalse(keys.jump() || keys.sprint());
            var displacement = speed.add(keys.direction(yaw).multiply(.098 * .3));
            pos = pos.add(displacement);
            assertTrue(pos.subtract(center).dotProduct(across) < .20, "shoulder entered fire");
            speed = displacement.multiply(.546 * (recessed ? .4 : 1));
        }
        fail("did not clear the final flame");
    }

    @Test void recheckTheExitBeforeMovingAndCounterAKnockbackTowardTheFlame() {
        var site = corridor(Direction.SOUTH, Direction.EAST, Blocks.SOUL_SAND);
        var plan = BlazeAccess.walk(paths, sight, entry, site, false);
        var first = plan.steps().get(3);
        var exit = entry.south(6);
        var changed = new LavaBreach.Sight(first.from(), sight::getObserved,
            p -> p.equals(exit) ? Blocks.FIRE.getDefaultState() : sight.getObserved(p));
        assertFalse(FirePassage.valid(first, changed));
        var pos = Vec3d.ofBottomCenter(first.to()).add(.05, -.125, 0);
        var guard = new FootingGuard(sight::getObserved, sight::getObserved);
        assertEquals(FootingGuard.Action.FREE, guard.check(pos, Vec3d.ZERO, 0, 0, false, false, null, true, 20));
        var kick = new Vec3d(.10, .03, -.01);
        assertEquals(FootingGuard.Action.STEER, guard.check(pos.add(0, .35, 0), kick,
            0, 0, false, false, null, false, 20));
        assertTrue(guard.steering().x < 0);
        assertEquals(FootingGuard.Action.FREE, guard.check(pos.add(0, .35, 0), new Vec3d(-.01, .03, 0),
            0, 0, false, false, null, false, 20));
    }

    @Test void doNotPivotAlongTheFlameOrLoseTheEscapeAtTheFarEnd() {
        var site = corridor(Direction.SOUTH, Direction.EAST, Blocks.NETHER_BRICKS);
        var hot = entry.south(4);
        see(hot.west(), Blocks.AIR);
        see(hot.west().up(), Blocks.AIR);
        var turn = new Pathfinder.Step(hot, hot.west(), Pathfinder.MoveKind.WALK, List.of(), List.of(), 4);
        assertFalse(FirePassage.allows(turn, sight, entry));
        assertTrue(FirePassage.allows(turn, sight, hot), "a new escape can still walk away from the flame");
        see(entry.south(6).down(), Blocks.AIR);
        assertNull(BlazeAccess.walk(paths, sight, entry, site, false));
    }

    @Test void theEndOfAReachableSegmentCannotBeTheHotTread() {
        var site = corridor(Direction.SOUTH, Direction.WEST, Blocks.NETHER_BRICKS);
        see(entry.south(6), Blocks.BASALT);
        var plan = BlazeAccess.walk(paths, sight, entry, site, true);
        assertNotNull(plan);
        assertFalse(plan.complete());
        assertEquals(entry.south(3), plan.bestNode());
    }

    @Test void seeingTheSpawnerWhileCrossingCannotCancelTheLastGuardedStride() {
        var site = corridor(Direction.SOUTH, Direction.WEST, Blocks.NETHER_BRICKS);
        var hot = site.north(3);
        see(hot.west(), Blocks.FIRE);
        see(hot.west().up(), Blocks.AIR);
        assertTrue(BlazeHunt.lookout(sight, hot, site), "already visible at the old handoff radius");
        assertFalse(BlazeAccess.canWatch(sight, hot, site));
        var route = BlazeAccess.walk(paths, sight, entry, site, true);
        assertTrue(route.complete());
        assertEquals(hot.south(), route.bestNode());
        assertEquals(Pathfinder.MoveKind.FIRE_LANE, route.steps().getLast().kind());
        for (var step : route.steps()) {
            assertEquals(step == route.steps().getLast(), BlazeAccess.canWatch(sight, step.to(), site));
        }
        see(hot.south().west(), Blocks.SOUL_FIRE);
        assertFalse(BlazeAccess.canWatch(sight, route.bestNode(), site));
    }

    @Test void neverBorrowClearanceFromAnUnseenFloorOrALavaChannel() {
        for (var obstacle : List.of(Blocks.LAVA, Blocks.AIR, Blocks.MAGMA_BLOCK, Blocks.WATER)) {
            var site = corridor(Direction.SOUTH, Direction.WEST, Blocks.SOUL_SAND);
            see(entry.south(4).west().down(), obstacle);
            assertNull(BlazeAccess.walk(paths, sight, entry, site, false));
        }
        for (var p : List.of(entry.south(4), entry.south(4).up(), entry.south(5).east(), entry.south(6))) {
            var site = corridor(Direction.SOUTH, Direction.WEST, Blocks.SOUL_SAND);
            see(p, Blocks.SOUL_FIRE);
            assertNull(BlazeAccess.walk(paths, sight, entry, site, false));
        }
    }
}
