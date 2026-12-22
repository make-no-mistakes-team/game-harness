package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.enums.DoorHinge;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class DoorwayTravelTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos entry = new BlockPos(-22, 38, 6);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void tread(BlockPos p) {
        see(p.down(), Blocks.STONE);
        see(p, Blocks.AIR);
        see(p.up(), Blocks.AIR);
        see(p.up(2), Blocks.BEDROCK);
    }

    private void panel(BlockPos p, Direction facing, DoorHinge hinge, Block block, boolean open) {
        var state = block.getDefaultState().with(DoorBlock.FACING, facing).with(DoorBlock.HINGE, hinge)
            .with(DoorBlock.OPEN, open);
        sight.recordObserved(p, state.with(DoorBlock.HALF, DoubleBlockHalf.LOWER), false);
        sight.recordObserved(p.up(), state.with(DoorBlock.HALF, DoubleBlockHalf.UPPER), false);
    }

    private Pathfinder.Plan path(BlockPos from, BlockPos to, Pathfinder.Options options) {
        return paths.search(sight, null, from, Pathfinder.Goal.near(to, 0), options);
    }

    @Test void crossingAnOpenPanelIsAxialWithARealExitAndNoSprintOrSpend() {
        for (var dir : Direction.Type.HORIZONTAL) for (var hinge : DoorHinge.values()) {
            var threshold = entry.offset(dir);
            var exit = entry.offset(dir, 2);
            for (int i = 0; i <= 5; i++) tread(entry.offset(dir, i));
            for (var door : List.of(Blocks.OAK_DOOR, Blocks.IRON_DOOR)) {
                panel(threshold, dir, hinge, door, true);
                var through = path(entry, entry.offset(dir, 5), TerrainPassage.WALK);
                assertTrue(through.complete());
                assertTrue(through.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
                assertFalse(RouteExecutor.sprintRunway(through.steps(), 0, true));
                assertTrue(path(exit, entry, TerrainPassage.WALK).complete());
                assertTrue(path(threshold, exit, TerrainPassage.WALK).complete());
                panel(threshold, dir.rotateYClockwise(), hinge, door, true);
                assertFalse(path(entry, exit, TerrainPassage.WALK).complete());
            }
        }
    }

    @Test void noChoppingThroughADoorAndNoUsingAnUnrelatedControl() {
        var door = entry.east();
        var exit = door.east();
        for (var at : List.of(entry, door, exit)) tread(at);
        panel(door, Direction.WEST, DoorHinge.RIGHT, Blocks.IRON_DOOR, false);
        var mining = Pathfinder.Options.mining(6, false, true);
        assertTrue(path(entry, exit, mining).isEmpty());
        panel(door, Direction.WEST, DoorHinge.RIGHT, Blocks.OAK_DOOR, false);
        assertTrue(path(entry, exit, TerrainPassage.WALK).isEmpty());
        var walk = path(entry, exit, Pathfinder.Options.travel(2, false));
        assertTrue(walk.complete());
        assertTrue(walk.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        see(exit.down(), Blocks.LAVA);
        assertTrue(path(entry, exit, mining).isEmpty());
    }

    @Test void lostHeadroomMixedHalvesAndSpillsVetoTheInteractionBeforeTheFirstKey() {
        var at = entry.south();
        var exit = at.south();
        for (var p : List.of(entry, at, exit)) tread(p);
        panel(at, Direction.SOUTH, DoorHinge.RIGHT, Blocks.OAK_DOOR, false);
        var step = path(entry, exit, Pathfinder.Options.travel(0, false)).steps().getFirst();
        assertEquals(Pathfinder.MoveKind.OPEN_DOOR, step.kind());
        assertEquals(Doorway.Action.OPEN, Doorway.check(entry, at, sight::getObserved, true));
        assertEquals(Doorway.Action.BLOCKED, Doorway.check(entry, at, sight::getObserved, false));
        assertEquals(Doorway.Action.BLOCKED, Doorway.check(entry, at,
            p -> p.equals(at.up()) ? sight.getObserved(p).cycle(DoorBlock.HINGE) : sight.getObserved(p), true));
        assertEquals(Doorway.Action.BLOCKED, Doorway.check(entry, at,
            p -> p.equals(exit.up()) ? Blocks.STONE.getDefaultState() : sight.getObserved(p), true));
        assertTrue(Doorway.safe(step, sight::getObserved, true));
        see(exit.up(2), Blocks.LAVA);
        assertFalse(Doorway.safe(step, sight::getObserved, true));
        assertTrue(path(entry, exit, Pathfinder.Options.travel(0, false)).isEmpty());
        see(exit.up(2), Blocks.STONE);
        panel(at, Direction.SOUTH, DoorHinge.RIGHT, Blocks.OAK_DOOR, true);
        assertEquals(Doorway.Action.CROSS, Doorway.check(entry, at, sight::getObserved, false));
        see(at.up(2), Blocks.LAVA);
        assertFalse(Doorway.safe(step, sight::getObserved, true));
    }

    @Test void turnIntoBothHingesWithoutGettingStuckAgainstTheJamb() {
        for (var dir : Direction.Type.HORIZONTAL) for (var hinge : DoorHinge.values()) {
            var at = entry.offset(dir);
            for (var p : List.of(entry, at, at.offset(dir), entry.offset(dir.rotateYClockwise()),
                    entry.offset(dir.rotateYCounterclockwise()))) tread(p);
            panel(at, dir, hinge, Blocks.OAK_DOOR, true);
            var step = path(entry, at.offset(dir), TerrainPassage.WALK).steps().getFirst();
            for (int angle = -45; angle <= 45; angle += 5)
                for (double offset : new double[]{-.42, -.19, 0, .19, .42})
                    cross(step, dir, offset, angle);
        }
    }

    @Test void anOpenDoorIsStillAnEscapeWhenTheTunnelBehindStartsToFlood() {
        var door = entry.east();
        var exit = door.east();
        for (var p : List.of(entry, door, exit)) tread(p);
        panel(door, Direction.WEST, DoorHinge.RIGHT, Blocks.IRON_DOOR, true);
        see(entry.up(2), Blocks.LAVA);
        var escape = new LavaBreach();
        var pos = Vec3d.ofBottomCenter(entry);
        assertEquals(door, escape.escape(pos, true, sight::getObserved, true).step());
        var next = escape.escape(Vec3d.ofBottomCenter(door), true, sight::getObserved, true);
        assertNotNull(next);
        assertEquals(exit, next.step());
        assertNull(escape.escape(Vec3d.ofBottomCenter(exit), true, sight::getObserved, true));
        panel(door, Direction.WEST, DoorHinge.RIGHT, Blocks.IRON_DOOR, false);
        assertNull(escape.escape(pos, true, sight::getObserved, true).step());
        panel(door, Direction.WEST, DoorHinge.RIGHT, Blocks.IRON_DOOR, true);
        see(exit, Blocks.LAVA);
        assertNull(escape.escape(pos, true, sight::getObserved, true).step());
    }

    // Approximate level drag and a collision with the 3/16 panel or
    // opposite jamb. A player fits inside the remaining 13/16 corridor.
    private void cross(Pathfinder.Step step, Direction dir, double offset, float angle) {
        var heading = new Vec3d(dir.getOffsetX(), 0, dir.getOffsetZ());
        var side = new Vec3d(-heading.z, 0, heading.x);
        var pos = Vec3d.ofBottomCenter(entry).add(side.multiply(offset));
        var velocity = side.multiply(.06);
        var panel = sight.getObserved(step.to());
        var center = RoomTrail.crossing(step.to(), panel);
        var guard = new FootingGuard(p -> {
            var state = sight.getObserved(p);
            return state == null ? Blocks.STONE.getDefaultState() : state;
        }, sight::getObserved);
        float straight = RouteExecutor.landingYaw(step);
        for (int t = 0; t < 24; t++) {
            float yaw = straight + Math.copySign(Math.max(0, Math.abs(angle) - t * 5), angle);
            var aim = Doorway.steer(step, panel, pos, velocity).subtract(pos);
            var keys = aim.horizontalLengthSquared() < .0025 ? new Motor.WalkKeys(0, 0)
                : Motor.walkKeys((float) Math.toDegrees(Math.atan2(-aim.x, aim.z)), yaw);
            double sin = Math.sin(Math.toRadians(yaw)), cos = Math.cos(Math.toRadians(yaw));
            var input = new Vec3d(-keys.forward()*sin - keys.right()*cos, 0,
                keys.forward()*cos - keys.right()*sin).normalize();
            var guardAction = guard.check(pos, velocity, input.x, input.z, false, false, null, true, 20);
            assertTrue(guardAction == FootingGuard.Action.FREE || guardAction == FootingGuard.Action.WALK);
            var next = velocity.add(input.multiply(.098));
            var gap = pos.add(next).subtract(center);
            double along = gap.dotProduct(heading), cross = gap.dotProduct(side);
            if (along > -.8 && Math.abs(cross) > .10625) {
                if (pos.subtract(center).dotProduct(heading) <= -.799999) {
                    gap = gap.subtract(heading.multiply(along + .8));
                    next = next.subtract(heading.multiply(next.dotProduct(heading)));
                } else {
                    gap = gap.subtract(side.multiply(cross - Math.copySign(.10625, cross)));
                    next = next.subtract(side.multiply(next.dotProduct(side)));
                }
            }
            pos = center.add(gap);
            velocity = next.multiply(.546);
            if (RouteExecutor.reached(pos, true, step, false, false)) return;
        }
        fail("blocked through " + dir + " at " + offset + ", yaw offset " + angle);
    }
}
