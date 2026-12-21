package io.gameharness.survival;

import java.util.List;
import java.util.UUID;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class TeammatePursuitTest {
    @BeforeAll static void boot() { VanillaTags.load(); }

    @Test void noNameHintFromTheBackOfTheCameraOrAHiddenPlayer() {
        assertTrue(SpeakerTrail.readable(false, false, false, 63.99 * 63.99));
        assertFalse(SpeakerTrail.readable(false, false, false, 64 * 64));
        assertFalse(SpeakerTrail.readable(true, false, false, 4));
        assertFalse(SpeakerTrail.readable(false, true, false, 4));
        assertFalse(SpeakerTrail.readable(false, false, true, 4));
        assertTrue(SpeakerTrail.onScreen(.5f, -.7f, .9f, 1));
        assertFalse(SpeakerTrail.onScreen(0, 0, 0, -1));
        assertFalse(SpeakerTrail.onScreen(1.1f, 0, 0, 1));
        assertFalse(SpeakerTrail.onScreen(0, -2, 0, 1));
    }

    private static ChatPlan.Sighting sight(int x, int y, int z, int tick, boolean direct) {
        return new ChatPlan.Sighting(new Vec3d(x, y, z), 23, "overworld", tick, direct);
    }

    @Test void labelCanGuideButNeverAuthorizesAHandoffOrArrival() {
        var trail = new SpeakerTrail();
        var plan = new ChatPlan(UUID.randomUUID(), List.of(new ChatStep("give", "bread", 1, null)));
        trail.note(sight(1, 0, 0, 10, false));
        plan.observe(trail.latest());
        assertTrue(plan.recentLabel(11));
        assertFalse(plan.recentLabel(20));
        for (boolean give : new boolean[]{true, false})
            assertFalse(TeammatePursuit.reached(Vec3d.ZERO, plan.lastSeen, plan.bodyVisible(10), give));
        trail.note(sight(1, 0, 0, 11, true));
        trail.note(sight(1, 0, 0, 11, false));
        plan.observe(trail.latest());
        assertTrue(TeammatePursuit.reached(Vec3d.ZERO, plan.lastSeen, plan.bodyVisible(11), true));
        assertFalse(TeammatePursuit.reached(Vec3d.ZERO, plan.lastSeen, plan.bodyVisible(12), true));
        assertFalse(TeammatePursuit.reached(Vec3d.ZERO, new Vec3d(0, -2, 0), true, false));
    }

    @Test void aTrailFollowsTheBendWithoutReplayingOldWorldOrEntityPositions() {
        var trail = new SpeakerTrail();
        trail.note(sight(0, 70, 0, 1, true));
        trail.note(sight(0, 68, 3, 12, true));
        trail.note(sight(0, 65, 6, 20, false));
        trail.note(sight(4, 65, 6, 30, false));
        var feet = new BlockPos(0, 68, 3);
        assertEquals(List.of(new BlockPos(0, 65, 6)), trail.leads(feet, 31));
        assertTrue(trail.leads(feet, 900).isEmpty());
        trail.note(new ChatPlan.Sighting(Vec3d.ZERO, 51, "overworld", 32));
        assertTrue(trail.leads(feet, 32).isEmpty());
        trail.note(new ChatPlan.Sighting(new Vec3d(4, 0, 1), 51, "the_nether", 33));
        assertTrue(trail.leads(feet, 33).isEmpty());
        assertFalse(trail.latest().usable("overworld", 34));
        assertFalse(trail.latest().usable("the_nether", 32));
    }

    @Test void aCliffBehindTheAgentDoesNotOutrankAnEntranceOnThePlayersSide() {
        var feet = new BlockPos(2, 75, 4);
        var target = feet.east(8).south(8).down(9);
        assertFalse(TeammatePursuit.usefulRim(feet, feet.north(), target, java.util.Set.of()));
        assertTrue(TeammatePursuit.usefulRim(feet, feet.south(), target, java.util.Set.of()));
        assertFalse(TeammatePursuit.usefulRim(feet, feet.south(), target, java.util.Set.of(feet.south().east(2))));
        assertTrue(TeammatePursuit.usefulRim(feet, feet.south(), target, java.util.Set.of(feet.south().up())));
    }

    @Test void undergroundDestinationInvalidatesOldRouteBeforeTheHorizontalThreshold() {
        assertTrue(TeammatePursuit.retarget(BlockPos.ORIGIN, BlockPos.ORIGIN.down(2)));
        assertTrue(TeammatePursuit.retarget(BlockPos.ORIGIN, BlockPos.ORIGIN.west(4)));
        assertFalse(TeammatePursuit.retarget(BlockPos.ORIGIN, BlockPos.ORIGIN.up()));
    }

    @Test void aReachableStairCanStartAwayFromThePlayersNameTag() {
        var sight = new Perception(null, false);
        var start = new BlockPos(0, 80, 0);
        for (int i = 0; i <= 5; i++) {
            var cell = start.west(i);
            sight.recordObserved(cell.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(cell, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(cell.down(), (i < 5 ? Blocks.STONE : Blocks.AIR).getDefaultState(), false);
        }
        var target = start.east(7).down(10);
        var options = TeammatePursuit.walking(20);
        assertFalse(options.allowHypotheses());
        assertFalse(options.allowDigging());
        assertFalse(options.allowPlacing());
        var pathfinder = new Pathfinder();
        var floor = start.west(5).down(2);
        assertNull(TeammatePursuit.lowerExit(sight, pathfinder, null, start, target, options));
        sight.recordObserved(floor, Blocks.STONE.getDefaultState(), false);
        var plan = TeammatePursuit.lowerExit(sight, pathfinder, null, start, target, options);
        assertNotNull(plan);
        assertTrue(plan.complete());
        assertEquals(floor.up(), plan.bestNode());
        assertEquals(Pathfinder.MoveKind.DROP, plan.steps().getLast().kind());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        sight.recordObserved(floor, Blocks.LAVA.getDefaultState(), false);
        assertNull(TeammatePursuit.lowerExit(sight, pathfinder, null, start, target, options));
        sight.close();
    }

    private static SafeDescent.Overlook edge(boolean known, boolean lava, int hostileCount) {
        return new SafeDescent.Overlook(BlockPos.ORIGIN, Direction.EAST, BlockPos.ORIGIN.east(),
            -9, 9, known, SafeDescent.LandingSurface.DRY_SOLID, lava, false, hostileCount, null, null, false);
    }

    @Test void onlyAnObservedNonhazardousDropTowardTheSpeakerIsACandidate() {
        BlockPos start = BlockPos.ORIGIN;
        BlockPos target = start.east(8).down(10);
        assertTrue(TeammatePursuit.relevantDrop(edge(true, false, 0), start, target));
        assertFalse(TeammatePursuit.relevantDrop(edge(true, false, 0), start, start.west(8).down(10)));
        assertFalse(TeammatePursuit.relevantDrop(edge(true, false, 0), start, start.east(8).down(4)));
        assertFalse(TeammatePursuit.relevantDrop(edge(false, false, 0), start, target));
        assertFalse(TeammatePursuit.relevantDrop(edge(true, true, 0), start, target));
        assertFalse(TeammatePursuit.relevantDrop(edge(true, false, 1), start, target));
    }

    @Test void aMovingSpeakerGivesContinuousSprintInputAcrossReplansAndAnImmediateBrakeAtTheLip() {
        var sight = new Perception(null, false);
        var gait = new Motor.SprintCadence();
        for (int x = -2; x < 20; x++) for (int z = -2; z < 12; z++) {
            var at = new BlockPos(x, 64, z);
            sight.recordObserved(at.down(), Blocks.GRASS_BLOCK.getDefaultState(), false);
            sight.recordObserved(at, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(at.up(), Blocks.AIR.getDefaultState(), false);
        }
        boolean running = false;
        Vec3d feet = new Vec3d(.5, 64, .5);
        for (int tick = 0; tick < 40; tick++) {
            feet = feet.add(.23, 0, .11);
            Vec3d moving = feet.add(4.5, 0, 2.2);
            running = gait.sprint(TeammatePursuit.runway(sight, feet, moving, running), running, false);
            if (tick >= 7) assertTrue(running);
        }
        assertFalse(TeammatePursuit.runway(sight, feet, feet.add(3, 0, 0), true));
        assertFalse(TeammatePursuit.runway(sight, feet, feet.add(6, -5, 0), true));
        assertFalse(TeammatePursuit.runway(sight, feet.add(9, 0, 0), feet.add(16, 0, 0), true));
        for (var obstacle : List.of(Blocks.AIR, Blocks.LAVA, Blocks.WATER)) {
            sight.recordObserved(BlockPos.ofFloored(feet).east(3).down(), obstacle.getDefaultState(), false);
            assertFalse(TeammatePursuit.runway(sight, feet, feet.add(7, 0, 0), true));
        }
        sight.close();
    }

    @Test void turningStairReturnsToThePitAtSafeHeightAndChecksEveryTreadBeforeCutting() {
        var lip = new BlockPos(0, 80, 0);
        for (var side : List.of(Direction.NORTH, Direction.SOUTH)) {
            var sight = new Perception(null, false);
            var stair = new PursuitStair(lip, Direction.EAST, side, 69);
            var feet = lip;
            for (int depth = 1; depth <= 8; depth++) {
                var to = stair.tread(depth);
                assertEquals(2, feet.getManhattanDistance(to));
                assertTrue(to.getX() <= 0);
                for (int i = 0; i <= 2; i++) sight.recordObserved(to.up(i), Blocks.DIRT.getDefaultState(), false);
                var tread = stair.next(sight, null, feet, 3);
                assertNotNull(tread);
                assertTrue(tread.observedTravel());
                assertEquals(List.of(to.up(2), to.up(), to), tread.steps().getFirst().toBreak());
                assertFalse(tread.steps().getFirst().toBreak().contains(feet.down()));
                feet = tread.bestNode();
            }
            assertEquals(lip.down(8), feet);
            assertNull(stair.next(sight, null, feet, 3));
            assertNull(stair.next(sight, null, feet.east(), 3));
            var next = stair.tread(9);
            for (int i = 0; i <= 2; i++) sight.recordObserved(next.up(i), Blocks.DIRT.getDefaultState(), false);
            assertNotNull(stair.next(sight, null, feet, 1));
            for (var block : List.of(Blocks.CHEST, Blocks.STONE, Blocks.SAND, Blocks.WATER, Blocks.LAVA)) {
                sight.recordObserved(next, block.getDefaultState(), false);
                assertNull(stair.next(sight, null, feet, 1));
            }
            sight.recordObserved(next, Blocks.DIRT.getDefaultState(), false);
            sight.recordObserved(next.down(), Blocks.AIR.getDefaultState(), false);
            assertNull(stair.next(sight, null, feet, 1));
            sight.close();
        }
    }

    @Test void aBlockedFollowerRestsReportsOnceAndCanReacquire() {
        var progress = new TeammatePursuit.Progress();
        var target = new Vec3d(0, -9, 8);
        for (int i = 0; i < 240; i++) {
            assertFalse(progress.rest(new Vec3d(i % 2, 0, 0), target, true, i));
        }
        assertTrue(progress.rest(Vec3d.ZERO, target, true, 240));
        assertTrue(progress.takeNotice());
        assertFalse(progress.takeNotice());
        assertTrue(progress.rest(Vec3d.ZERO, target, true, 300));
        assertFalse(progress.rest(Vec3d.ZERO, target, true, 380));
        assertTrue(progress.rest(Vec3d.ZERO, target, true, 620));
        assertFalse(progress.takeNotice());
        assertFalse(progress.rest(Vec3d.ZERO, new Vec3d(5, 0, 1), true, 621));
        assertFalse(progress.rest(Vec3d.ZERO, null, false, 650));
        assertTrue(progress.rest(Vec3d.ZERO, null, false, 900));
        assertFalse(progress.rest(Vec3d.ZERO, new Vec3d(5, 0, 1), true, 901));
    }

    @Test void repeatingFollowRequiresOnlyOneCancellationAndDoesNotStealAnotherPlayersRequest() {
        var orders = new PlayerTasks();
        var first = UUID.randomUUID();
        var other = UUID.randomUUID();
        var follow = new ChatStep("follow", "speaker", 1, null);
        for (var id : List.of(first, first, other, other)) {
            var plan = new ChatPlan(id, List.of(follow));
            assertTrue(orders.add(new PlayerTasks.Request(null, 1, PlayerTasks.After.RESUME, plan.speaker, plan, ""), ignored -> 0));
        }
        assertEquals(2, orders.revision());
        assertTrue(orders.active().request.plan().following(other));
        orders.cancel(ignored -> 0);
        assertTrue(orders.active().request.plan().following(first));
        orders.cancel(ignored -> 0);
        assertNull(orders.active());
    }
}
