package io.gameharness.survival;

import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class DryTravelTest {
    private static final BlockPos START = new BlockPos(0, 64, 0);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();

    @BeforeAll
    static void bootstrap() {
        VanillaTags.load();
    }

    private void seen(BlockPos at, Block block) {
        sight.recordObserved(at, block.getDefaultState(), false);
    }

    private void tread(BlockPos feet) {
        seen(feet.down(), Blocks.STONE);
        for (int i = 0; i < 4; i++) seen(feet.up(i), Blocks.AIR);
    }

    private Pathfinder.Plan route(BlockPos end, int blocks) {
        return paths.search(sight, null, START, Pathfinder.Goal.near(end, 0), Pathfinder.Options.travel(blocks, true));
    }

    @Test
    void aBlockedWaypointCanAdvanceToAHigherWitnessedCanopyVantage() {
        tread(START);
        seen(START.down(), Blocks.OAK_LEAVES);
        BlockPos lip = START.east().up();
        tread(lip);
        seen(lip.down(), Blocks.OAK_LEAVES);
        BlockPos end = START.east(4).down(3);
        var progress = new TravelProgress();
        progress.begin(START, end, 0);
        assertTrue(route(end, 0).isEmpty(), "Up one moves farther from the lower destination");
        assertTrue(progress.tryAnotherApproach(1));
        var alternate = progress.approach(START, end, 1.5, true);
        var plan = paths.search(sight, null, START, alternate, Pathfinder.Options.travel(0, true));
        assertFalse(plan.complete());
        assertEquals(lip, plan.bestNode());
        assertEquals(Pathfinder.MoveKind.STEP_UP, plan.steps().getFirst().kind());
        assertTrue(plan.steps().getFirst().toBreak().isEmpty());
        seen(lip.up(), Blocks.WATER);
        assertTrue(paths.search(sight, null, START, alternate, Pathfinder.Options.travel(0, true)).isEmpty());
    }

    @Test
    void notchesAnObservedTwoHighWallFromTheTopInsteadOfRemovingTheStep() {
        tread(START);
        BlockPos step = START.east().up();
        tread(step);
        seen(step, Blocks.DIRT);
        seen(step.up(), Blocks.DIRT);
        tread(step.east().up());
        var plan = route(step.east().up(), 0);
        assertTrue(plan.complete());
        var first = plan.steps().getFirst();
        assertEquals(Pathfinder.MoveKind.STEP_UP, first.kind());
        assertEquals(List.of(step.up(), step), first.toBreak());
        assertFalse(first.toBreak().contains(step.down()));
        seen(step.up(2), Blocks.SAND);
        assertFalse(route(step.east().up(), 0).complete(), "Never release the sand over the cut");
    }

    @Test
    void takesTheShortWalkInsteadOfCuttingAndNeverTunnelsThroughSuccessiveWalls() {
        tread(START);
        BlockPos door = START.east();
        tread(door);
        seen(door.up(), Blocks.DIRT);
        tread(door.east());
        for (int x = 0; x <= 2; x++) tread(START.east(x).south());
        var plan = route(door.east(), 0);
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().allMatch(step -> step.toBreak().isEmpty()));
        for (int x = 0; x <= 2; x++) seen(START.east(x).south().up(), Blocks.BEDROCK);
        seen(door, Blocks.DIRT);
        seen(door.east().up(), Blocks.DIRT);
        seen(door.east().up(2), Blocks.BEDROCK);
        assertFalse(route(door.east(), 0).complete());
    }

    @Test
    void missingSupportWaterAndUnsuitableToolsAreNotShortcutPermission() {
        tread(START);
        var to = START.east();
        seen(to, Blocks.DIRT);
        seen(to.up(), Blocks.AIR);
        assertFalse(route(to, 0).complete());
        seen(to.down(), Blocks.STONE);
        assertTrue(route(to, 0).complete());
        seen(to.north(), Blocks.WATER);
        assertFalse(route(to, 0).complete());
        seen(to.north(), Blocks.AIR);
        seen(to, Blocks.STONE);
        assertFalse(route(to, 0).complete());
        seen(to, Blocks.WATER);
        assertFalse(route(to, 0).complete());
        assertTrue(RouteExecutor.supportsPlayer(new Box(.68, 64, .1, 1.28, 65.8, .7), to.down()));
        assertFalse(RouteExecutor.supportsPlayer(new Box(.3, 64, .1, .9, 65.8, .7), to.down()));
    }

    @Test
    void doesNotStartAnUnboundedTunnelButOpensAShortKnownDoorway() {
        tread(START);
        var door = START.east();
        tread(door);
        seen(door, Blocks.DIRT);
        seen(door.up(), Blocks.DIRT);
        seen(door.up(2), Blocks.BEDROCK);
        assertTrue(route(door.east(), 0).isEmpty());
        tread(door.east());
        var plan = route(door.east(), 0);
        assertTrue(plan.complete());
        assertEquals(List.of(door.up(), door), plan.steps().getFirst().toBreak());
    }

    @Test
    void placesARealStepAgainstASheerRiseOnlyWithASpareBlock() {
        tread(START);
        tread(START.east());
        BlockPos top = START.east(2).up(2);
        tread(top);
        seen(top.down(2), Blocks.STONE);
        assertFalse(route(top, 0).complete());
        var plan = route(top, 1);
        assertTrue(plan.complete());
        assertEquals(List.of(START.east()), plan.steps().getFirst().toPlace());
        assertEquals(1, plan.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
    }

    @Test
    void diagonalAscentRequiresBothShouldersAndSafeFloorAtEachCorner() {
        tread(START);
        tread(START.south());
        tread(START.east());
        var top = START.south().east().up();
        tread(top);
        assertEquals(top, route(top, 0).steps().getFirst().to());
        seen(START.south().up(), Blocks.BEDROCK);
        assertEquals(START.east(), route(top, 0).steps().getFirst().to());
        seen(START.south().up(), Blocks.AIR);
        seen(START.south().down(), Blocks.MAGMA_BLOCK);
        assertEquals(START.east(), route(top, 0).steps().getFirst().to());
    }

    @Test
    void runningJumpRequiresWitnessedArcRecoverableMissAndRunout() {
        tread(START);
        BlockPos gap = START.east();
        BlockPos landing = START.east(2).up();
        tread(landing);
        tread(gap.down());
        seen(gap.up(3), Blocks.AIR);
        assertFalse(DryJump.safe(sight::getObserved, START, landing));
        tread(landing.east());
        assertTrue(DryJump.safe(sight::getObserved, START, landing));
        seen(gap.up(3), Blocks.STONE);
        assertFalse(DryJump.safe(sight::getObserved, START, landing));
        seen(gap.up(3), Blocks.AIR);
        seen(gap.down(2), Blocks.AIR);
        assertFalse(DryJump.safe(sight::getObserved, START, landing));
        seen(gap.down(2), Blocks.WATER);
        assertFalse(DryJump.safe(sight::getObserved, START, landing));
        seen(gap.down(2), Blocks.STONE);
        seen(landing.down(), Blocks.MAGMA_BLOCK);
        assertFalse(DryJump.safe(sight::getObserved, START, landing));
        assertFalse(DryJump.safe(sight::getObserved, START, landing.up()));
    }

    @Test
    void waitsForActualForwardMomentumWithoutRunningOffTheTakeoff() {
        assertEquals(DryJump.Takeoff.TURN, DryJump.takeoff(.1, 0, 40, .1, 0, true));
        assertEquals(DryJump.Takeoff.TURN, DryJump.takeoff(.1, 0, 0, .1, .1, true));
        assertEquals(DryJump.Takeoff.RUN, DryJump.takeoff(-.15, 0, 0, 0, 0, false));
        assertEquals(DryJump.Takeoff.CENTER, DryJump.takeoff(.35, 0, 0, 0, 0, false));
        assertEquals(DryJump.Takeoff.CENTER, DryJump.takeoff(.48, 0, 0, .12, 0, true));
        assertEquals(DryJump.Takeoff.JUMP, DryJump.takeoff(.12, -.04, 2, .12, .01, true));
    }

    @Test
    void alternatingGoalsAndWallJumpsCannotEraseLocalFailuresButCooldownCan() {
        var executor = new RouteExecutor(null, null, sight);
        var memory = executor.memory();
        paths.setRouteMemory(memory);
        tread(START);
        tread(START.east());
        tread(START.east(2));
        boolean stuck = false;
        for (int tick = 0; tick < 40 && !stuck; tick++) {
            var plan = route(START.east(1 + tick % 2), 0);
            executor.setPlan(plan);
            stuck = memory.stalled(new Vec3d(.5 + .21 * (tick % 2), 64 + tick % 2, .5), tick % 2 == 0, tick);
            executor.clear();
        }
        assertTrue(stuck);
        var approach = route(START.east(), 0).steps().getFirst();
        assertFalse(memory.block(approach, 40));
        assertFalse(route(START.east(2), 0).complete());
        tread(START.south());
        tread(START.south().east());
        var detour = route(START.east(), 0);
        assertTrue(detour.complete());
        assertEquals(START.south(), detour.steps().getFirst().to());
        assertTrue(memory.block(detour.steps().getFirst(), 60), "Changing destination cannot buy another retry budget");
        memory.stalled(new Vec3d(.5, 64, .5), true, 250);
        assertEquals(START.east(), route(START.east(), 0).steps().getFirst().to());
    }

    @Test
    void pacingBackAndForthTripsTheWideWatchdogButContinuousTravelDoesNot() {
        var memory = new RouteMemory();
        int stalls = 0;
        for (int t = 0; t < 100; t++) {
            if (memory.stalled(new Vec3d(Math.abs(12 - t % 24) * .2, 64, 0), true, t)) stalls++;
        }
        assertTrue(stalls > 0);
        memory.reset();
        for (int t = 0; t < 200; t++) assertFalse(memory.stalled(new Vec3d(t * .08, 64, 0), true, t));
    }
}
