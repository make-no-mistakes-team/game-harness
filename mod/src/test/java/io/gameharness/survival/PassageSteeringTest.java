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

final class PassageSteeringTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos entry = new BlockPos(-11, 72, -3);
    private final Perception sight = new Perception(null, false);
    private final FootingGuard guard = new FootingGuard(sight::getObserved, sight::getObserved);
    private final Locomotion motor = new Locomotion(guard, sight, new Motor.WorkStance());

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void passage(Direction forward, Direction wall, Block obstacle) {
        for (int i = -1; i <= 5; i++) for (int side = -1; side <= 1; side++) {
            var p = entry.offset(forward, i).offset(wall, side);
            see(p.down(), Blocks.NETHER_BRICKS);
            see(p, Blocks.AIR);
            see(p.up(), Blocks.AIR);
            see(p.up(2), Blocks.NETHER_BRICKS);
        }
        var face = entry.offset(forward).offset(wall);
        see(face, obstacle);
        if (Perception.isSolidSupport(obstacle.getDefaultState())) see(face.up(), obstacle);
    }

    private Vec3d along(Direction dir, double distance) {
        return new Vec3d(dir.getOffsetX() * distance, 0, dir.getOffsetZ() * distance);
    }

    private Locomotion.Keys press(Vec3d pos, Vec3d velocity, float yaw, float course, boolean reflex) {
        motor.beginTick();
        motor.toward(Locomotion.Mode.ROUTE, 4, course, yaw, false, false, false, null);
        if (reflex) motor.protectReflex();
        return motor.resolve(new Locomotion.Body(pos, velocity, yaw, 20, true, false, false, false),
            false, false, false);
    }

    @Test void turnPastTheShoulderOfATreeOrFlameWithoutWaitingForImpact() {
        for (var dir : Direction.Type.HORIZONTAL) for (int sign : new int[]{-1, 1}) {
            var side = sign > 0 ? dir.rotateYClockwise() : dir.rotateYCounterclockwise();
            for (var obstacle : List.of(Blocks.DARK_OAK_LOG, Blocks.BASALT, Blocks.SOUL_FIRE, Blocks.FIRE)) {
                passage(dir, side, obstacle);
                var axis = along(dir, 1);
                var center = Vec3d.ofBottomCenter(entry);
                var pos = center.add(along(side, .18)).add(axis.multiply(.15));
                var velocity = axis.multiply(.10);
                float heading = dir.getPositiveHorizontalDegrees();
                for (int tick = 0; tick < 14; tick++) {
                    float yaw = heading - sign * Math.max(0, 20 - 3 * tick);
                    var keys = press(pos, velocity, yaw, heading, false);
                    assertTrue(keys.moving(), obstacle + " blocked the approach at " + tick);
                    assertFalse(keys.jump() || keys.sprint());
                    var motion = velocity.add(keys.direction(yaw).multiply(.098));
                    assertEquals(StridePassage.Clearance.OPEN, StridePassage.check(sight, pos, motion.x, motion.z),
                        obstacle + " caught the shoulder on tick " + tick);
                    pos = pos.add(motion);
                    velocity = motion.multiply(.546);
                }
                assertTrue(pos.subtract(center).dotProduct(axis) > 2.4);
            }
        }
    }

    @Test void theOpeningCannotBorrowAnUnseenFloorOrOverrideAReflex() {
        passage(Direction.SOUTH, Direction.WEST, Blocks.FIRE);
        var pos = Vec3d.ofBottomCenter(entry).add(-.18, 0, .15);
        var v = new Vec3d(0, 0, .1);
        assertFalse(press(pos, v, -20, 0, true).moving());
        assertEquals(FootingGuard.Action.BRAKE, motor.guard());
        see(entry.south(), Blocks.FIRE);
        assertFalse(press(pos, v, -20, 0, false).moving());
        see(entry.south(), Blocks.AIR);
        see(entry.south().down(), Blocks.AIR);
        assertFalse(press(pos, v, -20, 0, false).moving());
        see(entry.south().down(), Blocks.NETHER_BRICKS);
        assertTrue(press(pos, v, -20, 0, false).moving());
    }

    @Test void chooseTheOnlyDryFlankAroundFireButDoNotWalkThroughAFullyBurningSpan() {
        passage(Direction.SOUTH, Direction.WEST, Blocks.NETHER_BRICKS);
        see(entry.south(2), Blocks.SOUL_FIRE);
        see(entry.south(2).west(), Blocks.FIRE);
        var paths = new Pathfinder();
        var goal = Pathfinder.Goal.near(entry.south(5), 0);
        var plan = paths.search(sight, null, entry, goal, TerrainPassage.WALK);
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().anyMatch(s -> s.to().equals(entry.south(2).east())));
        assertTrue(plan.steps().stream().allMatch(s -> Pathfinder.dry(sight.getObserved(s.to()))
            && s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        see(entry.south(2).east(), Blocks.SOUL_FIRE);
        assertFalse(paths.search(sight, null, entry, goal, Pathfinder.Options.travel(8, true)).complete());
    }

    @Test void aRecessedFloorUnderALowArchStillAllowsTheLevelLane() {
        passage(Direction.SOUTH, Direction.WEST, Blocks.BASALT);
        for (int i = 0; i <= 3; i++) see(entry.south(i).down(), Blocks.SOUL_SAND);
        var pos = Vec3d.ofBottomCenter(entry).add(0, -.125, 0);
        assertEquals(StridePassage.Clearance.OPEN, StridePassage.check(sight, pos, 0, 1));
        see(entry.south().up(), Blocks.NETHER_BRICKS);
        assertEquals(StridePassage.Clearance.BLOCKED, StridePassage.check(sight, pos, 0, 1));
        see(entry.south().up(), Blocks.AIR);
        see(entry.south(), Blocks.FIRE);
        assertEquals(StridePassage.Clearance.BLOCKED, StridePassage.check(sight, pos, 0, 1));
    }

    @Test void theLastKeyGuardStillSeesNewFireEvenIfThePlanAndItsShoulderWereClear() {
        passage(Direction.SOUTH, Direction.WEST, Blocks.BASALT);
        var live = new FootingGuard(p -> p.equals(entry.south()) ? Blocks.SOUL_FIRE.getDefaultState()
            : sight.getObserved(p), sight::getObserved);
        var drive = new Locomotion(live, sight, new Motor.WorkStance());
        var pos = Vec3d.ofBottomCenter(entry).add(-.18, 0, .15);
        drive.toward(Locomotion.Mode.ROUTE, 4, 0, -20, false, false, false, null);
        var keys = drive.resolve(new Locomotion.Body(pos, new Vec3d(0, 0, .10), -20, 20, true, false, false, false),
            false, false, false);
        assertFalse(keys.moving());
        assertTrue(keys.sneak());
        assertEquals(FootingGuard.Action.BRAKE, drive.guard());
    }
}
