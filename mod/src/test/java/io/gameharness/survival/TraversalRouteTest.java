package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TraversalRouteTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos start = new BlockPos(-7, 63, 12);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void tread(BlockPos p) {
        see(p.down(), Blocks.STONE);
        for (int h = 0; h <= 3; h++) see(p.up(h), Blocks.AIR);
    }

    private Pathfinder.Plan travel(BlockPos goal, int blocks) {
        return paths.search(sight, null, start, Pathfinder.Goal.near(goal, 0), Pathfinder.Options.travel(blocks, true));
    }

    @Test void approachAHighDoorwayAlongTheWideDeckBeforeTakingTheLastRise() {
        for (int i = 0; i <= 23; i++) {
            var center = start.south(i).west();
            for (int x = -1; x <= 1; x++) tread(center.east(x));
            for (int side : new int[]{-1, 1}) {
                var rim = center.east(2 * side).up();
                tread(rim);
                for (int h = 0; h <= 3; h++) see(rim.east(side).down(h), Blocks.AIR);
                assertTrue(Pathfinder.besideCliff(sight, rim));
            }
        }
        var top = start.south(24).up();
        tread(top);
        tread(top.south().up());
        var goal = Pathfinder.Goal.near(top.south().up(3), 2);
        var plan = paths.search(sight, null, start, goal, Pathfinder.Options.mining(12, true, true));
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().allMatch(s -> s.toPlace().isEmpty() && s.toBreak().isEmpty()));
        for (int i = 0; i < 20; i++) {
            assertEquals(start.south(i + 1), plan.steps().get(i).to());
            assertTrue(RouteExecutor.sprintRunway(plan.steps(), i, false));
        }
        runDeck(plan);
        for (int x = -2; x <= 0; x++) see(start.south(10).east(x), Blocks.LAVA);
        var bypass = paths.search(sight, null, start, goal, TerrainPassage.WALK);
        assertTrue(bypass.complete(), "real cliff steps remain usable when the main deck is lost");
        assertTrue(bypass.steps().stream().anyMatch(s -> Pathfinder.besideCliff(sight, s.to())));
    }

    // Approximate straight, level movement under the route's actual key
    // selection, footing veto, launch cadence and ground drag.
    private void runDeck(Pathfinder.Plan plan) {
        var guard = new FootingGuard(sight::getObserved, sight::getObserved);
        var gait = new Motor.SprintCadence();
        var pos = Vec3d.ofBottomCenter(start);
        var v = Vec3d.ZERO;
        var steps = plan.steps();
        boolean running = false;
        int at = 0;
        for (int tick = 0; tick < 90; tick++) {
            if (RouteExecutor.reached(pos, true, steps.get(at), false, false)) at++;
            if (at == 20) return;
            boolean open = RouteExecutor.sprintRunway(steps, at, running);
            assertFalse(Pathfinder.besideCliff(sight, steps.get(at).to()));
            var aim = RouteExecutor.computeLookaheadTarget(steps, at, false, null).subtract(pos);
            var keys = Motor.walkKeys((float) Math.toDegrees(Math.atan2(-aim.x, aim.z)), 0);
            assertEquals(new Motor.WalkKeys(1, 0), keys);
            var action = guard.check(pos, v, -keys.right(), keys.forward(), false, false, null, true, 20);
            assertEquals(FootingGuard.Action.FREE, action);
            boolean launch = running || Motor.clearRunway(sight, pos, 0, 1);
            running = gait.sprint(open && launch, running, false, open);
            if (tick >= 2) assertTrue(running);
            v = v.add(0, 0, keys.forward() * (running ? .1274 : .098));
            pos = pos.add(v);
            v = v.multiply(.546);
        }
        fail("did not traverse the deck");
    }

    @Test void noThreeBlockDropOntoARecessedFloorWithoutCheckingTheActualFall() {
        tread(start);
        var lower = start.south().down(3);
        tread(lower);
        see(lower.up(4), Blocks.AIR);
        assertTrue(travel(lower, 0).complete());
        see(lower.down(), Blocks.SOUL_SAND);
        assertFalse(travel(lower, 0).complete());
        see(start.down(), Blocks.SOUL_SAND);
        assertTrue(travel(lower, 0).complete());
    }

    @Test void aNarrowNaturalPassageStillNeedsTheRightToolAndADryExit() {
        for (var rock : List.of(Blocks.NETHERRACK, Blocks.BASALT, Blocks.BLACKSTONE)) {
            var face = rock.getDefaultState();
            assertEquals(RouteExecutor.CutTool.READY, RouteExecutor.routeTool(face, true, true, false, b -> false));
            assertEquals(RouteExecutor.CutTool.REFUSE, RouteExecutor.routeTool(face, true, false, false, b -> false));
        }
        for (var protectedFace : List.of(Blocks.SPAWNER, Blocks.NETHER_QUARTZ_ORE, Blocks.NETHER_GOLD_ORE,
                Blocks.OBSIDIAN, Blocks.ANCIENT_DEBRIS))
            assertFalse(Pathfinder.travelObstacle(protectedFace.getDefaultState(), true));
        tread(start);
        var throat = start.east();
        tread(throat);
        see(throat, Blocks.SOUL_SAND);
        see(throat.up(), Blocks.SOUL_SOIL);
        see(throat.up(2), Blocks.BEDROCK);
        assertTrue(travel(throat.east(), 0).isEmpty());
        tread(throat.east());
        assertEquals(List.of(throat.up(), throat), travel(throat.east(), 0).steps().getFirst().toBreak());
        see(throat.south(), Blocks.LAVA);
        assertTrue(travel(throat.east(), 0).isEmpty());
    }

    @Test void aSurveyCanMakeProgressAlongTheBearingWhileMovingAwayFromAnUnreachableSighting() {
        var journey = new CaveJourney();
        var seek = new TaskRunner.Task("view", TaskRunner.TaskKind.EXPLORE,
            "seek:passage", 48, start.east(48), true, "model");
        assertTrue(journey.admit(seek, Vec3d.ofBottomCenter(start), true, true));
        journey.observe(Vec3d.ofBottomCenter(start), "basalt_deltas", 0, 1);
        var across = start.east(4).north(8);
        journey.plan(start, List.of(new Perception.CaveSight(across, 0, 0, false, 1)), p -> p, p -> true, false);
        assertEquals(across, journey.target());
        for (int t = 0; t < 115; t++) {
            var alongShelf = start.east(t / 18).south(t / 20);
            assertFalse(journey.stalled(alongShelf, 0));
        }
        boolean stalled = false;
        for (int t = 0; t < 100; t++) stalled |= journey.stalled(start.east(6 - t % 3).south(5), 0);
        assertTrue(stalled, "circling among old treads is not forward progress");
    }

    @Test void surveyingTheHighSideCannotThrowAwayTheWholeClimbBeforeTryingTheShelf() {
        var trip = new CaveJourney();
        var order = new TaskRunner.Task("view", TaskRunner.TaskKind.EXPLORE,
            "seek:high side", 48, start.east(48).up(6), true, "model");
        assertTrue(trip.admit(order, Vec3d.ofBottomCenter(start), true, true));
        var rim = start.east(10).up(7);
        trip.observe(Vec3d.ofBottomCenter(rim), "nether_wastes", 0, 1);
        for (int i = 0; i <= 10; i++) tread(rim.east(i).down(Math.min(i, 7)));
        var high = rim.south(4).east(10);
        tread(high);
        var low = rim.east(10).down(7);
        var views = List.of(high, low).stream().map(p -> new Perception.CaveSight(p, 0, 0, false, 1)).toList();
        trip.plan(rim, views, p -> p, p -> true, false, sight);
        var first = paths.search(sight, null, rim, trip.goal(rim, sight, p -> true), TerrainPassage.WALK);
        assertTrue(first.isEmpty(), "first check the upper shelf before committing to a deep descent");
        for (int i = 0; i < 10; i++) tread(rim.south(4).east(i));
        for (int i = 1; i < 4; i++) tread(rim.south(i));
        var upper = paths.search(sight, null, rim, trip.goal(rim, sight, p -> true), TerrainPassage.WALK);
        assertTrue(upper.complete());
        assertEquals(rim.getY(), upper.bestNode().getY());
        see(rim.south(), Blocks.LAVA);
        trip.reject();
        trip.plan(rim, views, p -> p, p -> true, false, sight);
        var lower = paths.search(sight, null, rim, trip.goal(rim, sight, p -> true), TerrainPassage.WALK);
        assertTrue(lower.complete(), "a blocked shelf may require the lower passage");
        assertTrue(lower.bestNode().getY() < rim.getY());
    }

    @Test void preserveTheFreeFlankWhenAnEarlyLeafShortcutWouldSpendTheDoorwayBudget() {
        for (int i = 0; i <= 5; i++) tread(start.east(i));
        for (int i = 1; i <= 3; i++) {
            tread(start.south(i));
            tread(start.east(2).south(i));
        }
        tread(start.east().south(3));
        see(start.east().up(), Blocks.OAK_LEAVES);
        var door = start.east(4);
        see(door, Blocks.DIRT);
        see(door.up(), Blocks.DIRT);
        see(door.up(2), Blocks.BEDROCK);
        var plan = travel(door.east(), 0);
        assertTrue(plan.complete());
        assertEquals(start.south(), plan.steps().getFirst().to());
        assertEquals(List.of(door.up(), door), plan.steps().stream().flatMap(s -> s.toBreak().stream()).toList());
        see(start.south(), Blocks.LAVA);
        assertFalse(travel(door.east(), 0).complete(), "do not raise the cut limit");
    }

    @Test void aGlimpseOfAHighShelfDoesNotBuyAnUnfinishedPillar() {
        tread(start);
        var ledge = start.east().up(2);
        see(start.east(), Blocks.BEDROCK);
        tread(ledge);
        var partial = travel(ledge.east(8), 1);
        assertFalse(partial.complete());
        assertTrue(partial.steps().stream().noneMatch(s -> !s.toPlace().isEmpty()));
        var complete = travel(ledge, 1);
        assertTrue(complete.complete());
        assertEquals(Pathfinder.MoveKind.PILLAR, complete.steps().getFirst().kind());
        assertEquals(ledge, complete.steps().getLast().to());
    }

    @Test void useARealStepInsteadOfJumpingOneAndAHalfBlocksFromASlab() {
        tread(start);
        see(start.down(), Blocks.STONE_SLAB);
        var ledge = start.east().up();
        tread(ledge);
        assertFalse(travel(ledge, 0).complete());
        tread(start.north());
        tread(ledge.north());
        var flank = travel(ledge, 0);
        assertTrue(flank.complete());
        assertEquals(start.north(), flank.steps().getFirst().to());
        see(start.down(), Blocks.SOUL_SAND);
        assertEquals(ledge, travel(ledge, 0).steps().getFirst().to(), "a one and one eighth rise is reachable");
    }

    @Test void aRecessedFloorStillNeedsShoulderClearanceAndAnAlignedDescent() {
        for (var dir : Direction.Type.HORIZONTAL) {
            var side = dir.rotateYClockwise();
            var at = start.offset(dir, 5);
            var next = at.offset(dir);
            tread(at);
            see(at.down(), Blocks.SOUL_SAND);
            tread(at.offset(side));
            tread(next);
            see(next.offset(side), Blocks.BASALT);
            var pos = Vec3d.ofBottomCenter(at).add(0, -.125, 0);
            var walk = new Pathfinder.Step(at, next, Pathfinder.MoveKind.WALK, List.of(), List.of(), 4);
            assertNotNull(RouteExecutor.cornerClearance(walk,
                pos.add(.35 * side.getOffsetX(), 0, .35 * side.getOffsetZ()), Vec3d.ZERO, sight::getObserved));
            var lower = next.down();
            for (var lane : List.of(lower, lower.offset(side.getOpposite()))) {
                tread(lane);
                tread(lane.offset(dir));
            }
            var drop = new Pathfinder.Step(at, lower, Pathfinder.MoveKind.DROP, List.of(), List.of(), 9);
            var body = Box.of(pos.add(0, .9, 0), .6, 1.8, .6);
            assertEquals(RouteExecutor.LandingInput.ADVANCE, RouteExecutor.landingInput(drop, pos, body,
                Vec3d.ZERO, RouteExecutor.landingYaw(drop), sight::getObserved, sight::getObserved));
            assertNotEquals(RouteExecutor.LandingInput.ADVANCE, RouteExecutor.landingInput(drop, pos, body,
                Vec3d.ZERO, RouteExecutor.landingYaw(drop), sight::getObserved,
                p -> p.equals(at.down()) ? Blocks.STONE.getDefaultState() : sight.getObserved(p)));
        }
    }
}
