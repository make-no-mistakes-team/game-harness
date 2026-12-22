package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.ButtonBlock;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class StrongholdRoomsTest {
    private final BlockPos start = BlockPos.ORIGIN;
    private final Perception sight = new Perception(null, false);
    private final RoomTrail trail = new RoomTrail();
    private final Map<BlockPos, BlockState> cells = new HashMap<>();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void onlyDirectUnpositionedOrdersCanPermitAnEntrance() {
        String raw = """
            {"v":2,"run":"s","planId":"r","basisLife":2,"basisVisit":4,"basisTick":40,
            "basisDimension":"minecraft:overworld","basisWorkIds":[],"replaceQueue":true,"goalComplete":false,
            "tasks":[{"kind":"search_rooms","target":"portal_room:entrance","count":1,
            "x":null,"y":null,"z":null,"dependsOnPrevious":false}]}
            """;
        var task = StrategistBridge.parsePlan(raw, "s").tasks().getFirst();
        assertTrue(StrongholdRooms.authorized(task));
        assertTrue(TaskRunner.handoffDue(task, TaskRunner.taskLimit(task, false) - 200, false, false));
        for (String invalid : new String[]{raw.replace("entrance","tunnel"), raw.replace("\"count\":1","\"count\":2"),
                raw.replace("\"x\":null,\"y\":null,\"z\":null","\"x\":1,\"y\":1,\"z\":1")})
            assertFalse(StrategistBridge.parsePlan(invalid, "s").invalid().isEmpty());
        assertFalse(StrongholdRooms.authorized(new TaskRunner.Task("bad", task.kind(), task.target(), 1, null, true, "field")));
    }

    private void tread(BlockPos at) {
        cells.put(at.down(), Blocks.STONE_BRICKS.getDefaultState());
        for (int i = 0; i <= 2; i++) cells.put(at.up(i), Blocks.AIR.getDefaultState());
    }

    private void see(BlockPos feet) {
        sight.enterDimension(World.OVERWORLD);
        for (var p : BlockPos.iterate(feet.add(-1,-1,-1), feet.add(1,2,1)))
            sight.recordObserved(p.toImmutable(), cells.getOrDefault(p, Blocks.STONE_BRICKS.getDefaultState()), false);
        trail.observe(feet, sight);
    }

    private void door(BlockPos pos, Direction d, Block block, boolean open) {
        var state = block.getDefaultState().with(DoorBlock.FACING, d).with(DoorBlock.OPEN, open);
        cells.put(pos, state.with(DoorBlock.HALF, DoubleBlockHalf.LOWER));
        cells.put(pos.up(), state.with(DoorBlock.HALF, DoubleBlockHalf.UPPER));
    }

    @Test void turnsBackFromABlindCorridorToAnEarlierDoorAndFindsTheFrame() {
        for (var d : Direction.Type.HORIZONTAL) {
            var run = new StrongholdRoomsTest();
            run.follow(d);
        }
    }

    private void follow(Direction ahead) {
        Direction side = ahead.rotateYClockwise();
        for (int i = 0; i <= 13; i++) tread(start.offset(ahead,i));
        var junction = start.offset(ahead,3);
        for (int i = 1; i <= 8; i++) tread(junction.offset(side,i));
        // Expose an ordinary side passage at the junction, the door only
        // after taking it. No access to cells beyond the current body sample.
        var door = junction.offset(side,3);
        door(door, side, Blocks.IRON_DOOR, false);
        var button = junction.offset(side,2).up().offset(ahead);
        cells.put(button, Blocks.STONE_BUTTON.getDefaultState().with(ButtonBlock.FACING,side.getOpposite()));
        var frame = junction.offset(side,8);
        cells.put(frame, Blocks.END_PORTAL_FRAME.getDefaultState());
        var feet = start;
        var heading = ahead;
        boolean opened = false, returned = false, reachedEnd = false;
        for (int i = 0; i < 45; i++) {
            if (!reachedEnd && feet.equals(start.offset(ahead,13)))
                sight.trimOldMemory(feet.east(60), 1000);
            see(feet);
            reachedEnd |= feet.equals(start.offset(ahead,13));
            if (StrongholdRooms.nearbyFrame(sight, feet, 0) != null) break;
            var route = trail.choose(feet, heading, sight, null);
            assertNotNull(route, "lost branch at " + feet);
            returned |= route.returning();
            var step = route.step();
            if (step.action() == RoomTrail.Action.OPEN) {
                assertEquals(button, RoomTrail.control(step, sight::remembered));
                assertFalse(opened);
                door(door, side, Blocks.IRON_DOOR, true);
                opened = true;
            } else {
                assertEquals(RoomTrail.Action.WALK, step.action());
                assertEquals(1, feet.getManhattanDistance(step.at()));
                heading = step.direction();
                feet = step.at();
            }
        }
        assertTrue(opened && returned && reachedEnd);
        assertEquals(frame, StrongholdRooms.nearbyFrame(sight, feet, 0));
        assertNull(StrongholdRooms.nearbyFrame(sight, feet, 6), "old frame alone cannot complete another order");
    }

    @Test void closedDoorNeedsItsOwnControlAndLiveClearance() {
        var at = start.west();
        tread(start);
        tread(at);
        door(at, Direction.WEST, Blocks.OAK_DOOR, false);
        see(start);
        var step = RoomTrail.edge(start, Direction.WEST, sight::remembered);
        assertEquals(RoomTrail.Action.OPEN, step.action());
        assertEquals(at.up(), RoomTrail.control(step, sight::remembered));
        door(at, Direction.WEST, Blocks.IRON_DOOR, false);
        see(start);
        assertNull(RoomTrail.control(step, sight::remembered));
        trail.reject(start, step);
        assertNull(trail.choose(start, Direction.WEST, sight, null));
        door(at, Direction.WEST, Blocks.IRON_DOOR, true);
        see(start);
        assertEquals(RoomTrail.Action.WALK, RoomTrail.edge(start, Direction.WEST, sight::remembered).action());
        var crossing = RoomTrail.crossing(at, sight.remembered(at));
        assertEquals(.5, crossing.x - at.getX(), 1e-6);
        assertEquals(3 / 32.0, Math.abs(crossing.z - at.getZ() - .5), 1e-6);
        cells.put(at.down(), Blocks.LAVA.getDefaultState());
        see(start);
        assertNull(RoomTrail.edge(start, Direction.WEST, sight::remembered));
    }

    @Test void nextStairNeedsSupportAndReturnHeadroom() {
        var next = start.north().down();
        tread(start);
        tread(next);
        see(start);
        var pending = new RoomTrail.Choice(RoomTrail.edge(start, Direction.NORTH, sight::remembered), next, false);
        assertEquals(RoomTrail.Action.CHECK_DROP, pending.step().action());
        sight.recordObserved(next.down(), Blocks.STONE_BRICK_STAIRS.getDefaultState(), false);
        var walking = pending.afterCheck(RoomTrail.edge(start, Direction.NORTH, sight::remembered));
        assertEquals(RoomTrail.Action.WALK, walking.step().action());
        assertEquals(next, walking.destination());
        assertEquals(next, trail.choose(start, Direction.NORTH, sight, null).step().at());
        see(next);
        assertEquals(start, RoomTrail.edge(next, Direction.SOUTH, sight::remembered).at());
        sight.recordObserved(next.up(2), Blocks.STONE_BRICKS.getDefaultState(), false);
        assertNull(RoomTrail.edge(start, Direction.NORTH, sight::remembered));
        sight.recordObserved(next.up(2), Blocks.AIR.getDefaultState(), false);
        for (Block block : new Block[]{Blocks.AIR, Blocks.WATER, Blocks.LAVA, Blocks.IRON_BARS, Blocks.MAGMA_BLOCK}) {
            sight.recordObserved(next.down(), block.getDefaultState(), false);
            assertNull(RoomTrail.edge(start, Direction.NORTH, sight::remembered));
            assertNull(walking.afterCheck(RoomTrail.edge(start, Direction.NORTH, sight::remembered)));
        }
    }

    @Test void wideHallWithSideExitAndTwoLowerLandingsAvoidsAnUnsupportedDrop() {
        for (int i = 0; i <= 16; i++)
            for (int lane = -1; lane <= 1; lane++) tread(start.east(i).south(lane));
        var exit = start.east(9).north(2);
        tread(exit);
        tread(exit.north().down());
        tread(exit.north(2).down(2));
        tread(exit.north(3).down(2));
        var frame = exit.north(3).down(2).up();
        cells.put(frame, Blocks.END_PORTAL_FRAME.getDefaultState());
        var drop = start.east(6).south(2);
        tread(drop.down(2));
        cells.put(drop.up(), Blocks.AIR.getDefaultState());
        cells.put(drop.down(3), Blocks.LAVA.getDefaultState());
        var feet = start;
        var heading = Direction.EAST;
        for (int moves = 0; moves < 85; moves++) {
            see(feet);
            if (StrongholdRooms.nearbyFrame(sight, feet, 0) != null) break;
            var route = trail.choose(feet, heading, sight, null);
            assertNotNull(route, "lost side exit at " + feet);
            var step = route.step();
            if (step.action() == RoomTrail.Action.CHECK_DROP) {
                var floor = step.at().down();
                sight.recordObserved(floor, cells.get(floor), false);
                continue;
            }
            assertEquals(RoomTrail.Action.WALK, step.action());
            assertNotEquals(drop.getZ(), step.at().getZ());
            assertTrue(Math.abs(step.at().getY() - feet.getY()) <= 1);
            feet = step.at();
            heading = step.direction();
        }
        assertEquals(frame, StrongholdRooms.nearbyFrame(sight, feet, 0));
        assertTrue(trail.positions() < 65, "do not pace around a known hallway");
    }

    @Test void resumeThroughASeenDoglegWithoutPacingTheApproachOrCuttingThroughIt() {
        sight.enterDimension(World.OVERWORLD);
        for (int i = 0; i <= 12; i++) {
            var p = start.east(Math.min(i, 7)).north(Math.max(0, i - 7));
            tread(p);
            if (i < 12) cells.put(p.down(), Blocks.STONE.getDefaultState());
        }
        cells.forEach((p, state) -> sight.recordObserved(p, state, false));
        var feet = start;
        for (int i = 1; i <= 12; i++) {
            trail.observe(feet, sight);
            var choice = trail.choose(feet, Direction.WEST, sight, null);
            assertNotNull(choice, "stranded at " + feet);
            assertEquals(RoomTrail.Action.WALK, choice.step().action());
            feet = choice.step().at();
            assertEquals(start.east(Math.min(i, 7)).north(Math.max(0, i - 7)), feet);
        }
        trail.observe(feet, sight);
        assertNull(trail.choose(feet, Direction.NORTH, sight, null));
        var bridge = start.east(4);
        for (var obstacle : new Block[]{Blocks.LAVA, Blocks.NETHER_PORTAL}) {
            sight.recordObserved(bridge, obstacle.getDefaultState(), false);
            assertNull(trail.choose(start, Direction.EAST, sight, null));
        }
        sight.recordObserved(bridge, Blocks.STONE.getDefaultState(), false);
        assertNotNull(trail.choose(start, Direction.EAST, sight, null), "one step up with clear headroom");
        sight.recordObserved(bridge.up(), Blocks.STONE.getDefaultState(), false);
        assertNull(trail.choose(start, Direction.EAST, sight, null), "sealed passage");
        sight.recordObserved(bridge.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(bridge, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.down(), Blocks.STONE.getDefaultState(), false);
        assertNull(trail.choose(start, Direction.EAST, sight, null));
    }

    @Test void surveyKeepsTheSupportedHeelThroughACheckedDropAndAHandOff() {
        sight.enterDimension(World.OVERWORLD);
        var lower = start.south().down();
        tread(start);
        tread(lower);
        cells.forEach((p, state) -> sight.recordObserved(p, state, false));
        var onLip = new Box(.3, 0, .8, .9, 1.8, 1.4);
        var at = lower.up();
        assertEquals(start, StrongholdRooms.support(at, onLip, sight));
        assertEquals(lower, RoomTrail.edge(start, Direction.SOUTH, sight::remembered).at());
        assertNull(StrongholdRooms.support(at, onLip.offset(0, 0, .25), sight));
        var pending = new RoomTrail.Choice(new RoomTrail.Step(lower, Direction.SOUTH, RoomTrail.Action.CHECK_DROP), lower, false);
        assertFalse(StrongholdRooms.leavingLip(at, start, pending, sight, cells::get));
        var checked = pending.afterCheck(RoomTrail.edge(start, Direction.SOUTH, sight::remembered));
        assertTrue(StrongholdRooms.leavingLip(at, start, checked, sight, cells::get));
        assertFalse(StrongholdRooms.leavingLip(lower, start, checked, sight, cells::get));
        assertFalse(StrongholdRooms.leavingLip(at, start, checked, sight, p -> p.equals(lower.down())
            ? Blocks.LAVA.getDefaultState() : cells.get(p)));
        assertEquals(lower, StrongholdRooms.support(lower, onLip.offset(0, -1, .4), sight));
        sight.recordObserved(start.down(), Blocks.LAVA.getDefaultState(), false);
        assertNull(StrongholdRooms.support(at, onLip, sight));
    }

    @Test void entranceNeedsTwoSafeBricksAndAConfirmedFloor() {
        tread(start);
        cells.put(start.down(), Blocks.STONE.getDefaultState());
        see(start);
        var wall = start.north();
        assertEquals(wall, StrongholdRooms.entrance(start, Direction.NORTH, sight, p -> true));
        assertNull(StrongholdRooms.entrance(start, Direction.NORTH, sight, p -> p.equals(wall.up())));
        sight.recordObserved(wall.down(), Blocks.LAVA.getDefaultState(), false);
        assertNull(StrongholdRooms.entrance(start, Direction.NORTH, sight, p -> p.getZ() < 0));
        sight.recordObserved(wall.down(), Blocks.STONE_BRICKS.getDefaultState(), false);
        sight.recordObserved(wall.up(), Blocks.SPAWNER.getDefaultState(), false);
        assertNull(StrongholdRooms.entrance(start, Direction.NORTH, sight, p -> p.getZ() < 0));
        assertNull(StrongholdRooms.nearbyFrame(sight, start, 0));
    }
}
