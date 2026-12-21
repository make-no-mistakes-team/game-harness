package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class UphillRouteTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos base = new BlockPos(-8, 40, 4);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();
    private final UphillRoute uphill = new UphillRoute();

    private void seen(BlockPos at, Block block) {
        sight.recordObserved(at, block.getDefaultState(), false);
    }

    private void tread(BlockPos at) {
        seen(at.down(), Blocks.NETHERRACK);
        for (int h = 0; h <= 2; h++) seen(at.up(h), Blocks.AIR);
    }

    private Pathfinder.Plan climb(BlockPos feet, int y, boolean cuts) {
        return uphill.plan(paths, sight, null, feet, y, 10, 0, cuts, p -> true);
    }

    @Test void aDistantBearingOrDownhillExitDoesNotStartALocalClimb() {
        assertTrue(UphillRoute.highLandmark(base, base.east(20).up(32), 3));
        assertTrue(UphillRoute.highLandmark(base, base.up(15), 1.5));
        assertFalse(UphillRoute.highLandmark(base, base.east(120).up(15), 3));
        assertFalse(UphillRoute.highLandmark(base, base.east(5).up(3), 1.5));
        assertFalse(UphillRoute.highLandmark(base, base.east(12).up(8), 8));
        assertFalse(UphillRoute.highLandmark(base, base.down(25), 3));
    }

    @Test void anOpenPlainDoesNotBuyAnAscentByWalkingTheBearingOrPillaringIntoAir() {
        for (int i = 0; i <= 36; ++i) tread(base.east(i));
        var plain = paths.search(sight, null, base, Pathfinder.Goal.near(base.east(36).up(30), 2),
            Pathfinder.Options.mining(64, true, true));
        assertFalse(plain.isEmpty(), "unrestricted A* can spend blocks or follow the flat shelf");
        assertNull(climb(base, 70, true));
        assertNull(uphill.missingPick());
        var lip = base.east(2).up(3);
        tread(lip);
        assertNull(climb(base, 70, true), "even a visible high lip cannot authorize a tower");
        assertNull(climb(base, 38, true));
    }

    @Test void anApproachBeyondTheLocalClimbCanStillReachTheFarSideOfAHill() {
        for (int x = 0; x <= 10; ++x) tread(base.east(x));
        for (int i = 1; i <= 8; ++i) tread(base.east(10).south(i).up(i));
        for (int i = 1; i <= 8; ++i) tread(base.east(10 - i).south(8).up(8 + i));
        var target = base.east(2).south(8).up(16);
        assertTrue(UphillRoute.highLandmark(base, target, 1));
        assertNull(uphill.plan(paths, sight, null, base, target.getY(), 2, 8, true, p -> true));
        var walk = paths.search(sight, null, base, Pathfinder.Goal.near(target, 1),
            Pathfinder.Options.mining(0, true, true));
        assertTrue(walk.complete());
        assertTrue(walk.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertTrue(walk.bestNode().getSquaredDistance(target) <= 1);
    }

    @Test void aJumpIntoTheRadiusDoesNotCreditArrivalUntilThePlayerLands() {
        var route = new RouteExecutor(null, null, sight);
        var lip = base.east().up();
        var target = lip.up(2);
        var step = new Pathfinder.Step(base, lip, Pathfinder.MoveKind.STEP_UP, List.of(), List.of(), 7);
        route.setPlan(new Pathfinder.Plan(List.of(step), true, lip, true));
        assertFalse(TaskRunner.atWaypoint(route, lip, target, 2, false));
        assertFalse(TaskRunner.atWaypoint(route, base, target, 2, true));
        assertTrue(TaskRunner.atWaypoint(route, lip, target, 2, true));
        var pillar = new Pathfinder.Step(base, base.up(), Pathfinder.MoveKind.PILLAR, List.of(), List.of(base), 18);
        route.setPlan(new Pathfinder.Plan(List.of(pillar), true, base.up(), false));
        assertFalse(TaskRunner.atWaypoint(route, base.up(), base.up(), 1.5, false));
        assertFalse(TaskRunner.atWaypoint(route, base.up(), base.up(), 1.5, true));
        route.clear();
        assertTrue(TaskRunner.atWaypoint(route, base.up(), base.up(), 1.5, true));
    }

    @Test void aFullRiserFromSoulSandLeavesAnObservedStepBack() {
        tread(base);
        seen(base.down(), Blocks.SOUL_SAND);
        var feet = sight.walkingFeet(base.down(), base.getY() - .125, true);
        assertEquals(base, feet);
        var lip = base.east().up();
        tread(lip);
        var plan = climb(feet, 72, false);
        assertNotNull(plan);
        assertEquals(lip, plan.bestNode());
        assertEquals(Pathfinder.MoveKind.STEP_UP, plan.steps().getFirst().kind());
        var back = paths.search(sight, null, lip, Pathfinder.Goal.near(base, 0), Pathfinder.Options.travel(0, false));
        assertTrue(back.complete());
        assertEquals(Pathfinder.MoveKind.DROP, back.steps().getFirst().kind());
    }

    @Test void aNearbyRetreatOrLongSideTripCannotBeSoldAsAClimbAlongTheBearing() {
        for (int i = 0; i <= 6; i++) tread(base.north(i));
        tread(base.north(7).up());
        for (int i = 1; i <= 2; i++) tread(base.west(i));
        tread(base.west(3).up());
        assertNull(climb(base, 72, true));
        assertNotNull(uphill.plan(paths, sight, null, base, 72, 0, -1, false, p -> true));
    }

    @Test void aWalkableSwitchbackWinsOverCuttingAndEndsAtTheRequestedHeight() {
        var bend = base.east(3).up(3);
        var top = bend.north(2).west(2).up(2);
        for (var p : List.of(base, base.east().up(), base.east(2).up(2), bend,
                bend.north(), bend.north(2), bend.north(2).west().up(), top)) tread(p);
        for (int h = 0; h <= 2; ++h) seen(base.south().up(h), Blocks.DIRT);
        var feet = base;
        for (int leg = 0; leg < 4 && !feet.equals(top); leg++) {
            var plan = climb(feet, top.getY(), true);
            assertNotNull(plan);
            assertTrue(uphill.owns(plan) && plan.complete() && plan.observedTravel());
            assertTrue(plan.bestNode().getY() > feet.getY());
            assertTrue(plan.bestNode().getY() <= Math.min(top.getY(), feet.getY() + 3));
            for (var step : plan.steps()) {
                assertEquals(feet, step.from());
                assertTrue(step.toPlace().isEmpty() && step.toBreak().isEmpty());
                feet = step.to();
            }
        }
        assertEquals(top, feet);
        assertNull(climb(feet, top.getY(), true));
        var back = paths.search(sight, null, feet, Pathfinder.Goal.near(base, 0), Pathfinder.Options.travel(0, false));
        assertTrue(back.complete());
    }

    @Test void sparseLocalObservationsCanCutOneRealTreadAtATimeAndLeaveTheFlightWalkable() {
        tread(base);
        sight.recordTread(base);
        var feet = base;
        for (int h = 0; h < 32; ++h) {
            // Only the adjacent column and our own overhead are known.
            var next = feet.east().up();
            seen(feet.up(2), Blocks.SOUL_SOIL);
            seen(next.down(), Blocks.NETHERRACK);
            seen(next, Blocks.SOUL_SOIL);
            seen(next.up(), Blocks.SOUL_SOIL);
            assertNull(climb(feet, 72, false));
            var plan = climb(feet, 72, true);
            assertNotNull(plan, "lost the rise at " + feet);
            assertEquals(1, plan.steps().size());
            var step = plan.steps().getFirst();
            assertEquals(Pathfinder.MoveKind.STEP_UP, step.kind());
            assertEquals(next, step.to());
            assertTrue(step.toPlace().isEmpty());
            assertEquals(List.of(feet.up(2), next.up(), next), step.toBreak());
            for (var cut : step.toBreak()) seen(cut, Blocks.AIR);
            assertTrue(LavaSurvey.tread(sight, next));
            sight.recordTread(next);
            feet = next;
        }
        assertEquals(72, feet.getY());
        var travel = new TravelProgress();
        travel.begin(feet, base, 500);
        for (int tick = 501; tick <= 506 && feet.getSquaredDistance(base) > 1; ++tick) {
            var back = travel.returnToward(sight, feet, base, 1, tick);
            assertNotNull(back);
            var leg = back.plan(paths, sight, null, feet, 0, tick);
            assertNotNull(leg);
            assertTrue(leg.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
            feet = leg.bestNode();
        }
        assertTrue(feet.getSquaredDistance(base) <= 1);
    }

    @Test void aMissingPickIsPricedOnlyAtARealSupportedCut() {
        tread(base);
        var stand = base.east().up();
        seen(stand, Blocks.NETHER_BRICKS);
        seen(stand.up(), Blocks.NETHER_BRICKS);
        assertNull(climb(base, 68, true));
        assertNull(uphill.missingPick(), "never price an unknown floor");
        seen(stand.down(), Blocks.NETHER_BRICKS);
        assertNull(climb(base, 68, true));
        assertEquals(Blocks.NETHER_BRICKS.getDefaultState(), uphill.missingPick());
        seen(stand.north(), Blocks.LAVA);
        assertNull(climb(base, 68, true));
        assertNull(uphill.missingPick());
    }

    @Test void aLowFloorCanHideOnlyTheTopOfAnAdjacentWitnessedWall() {
        seen(base.down(), Blocks.SOUL_SAND);
        seen(base, Blocks.AIR);
        seen(base.up(), Blocks.AIR);
        var lip = base.east().up();
        seen(lip.down(), Blocks.NETHER_BRICKS);
        assertNull(climb(base, 70, true));
        assertNull(uphill.missingPick(), "a support alone cannot justify cutting into unknown space");
        seen(lip, Blocks.NETHER_BRICKS);
        assertNull(climb(base, 70, true), "no equipped tool");
        assertEquals(Blocks.NETHER_BRICKS.getDefaultState(), uphill.missingPick());
        seen(lip.up(), Blocks.LAVA);
        assertNull(climb(base, 70, true));
        assertNull(uphill.missingPick());
    }

    @Test void aNewObstructionOrRejectedEdgeRequiresAnotherSupportedApproach() {
        var memory = new RouteMemory();
        paths.setRouteMemory(memory);
        tread(base);
        var east = base.east().up();
        var north = base.north().up();
        tread(east);
        tread(north);
        var first = climb(base, 70, true);
        assertEquals(east, first.bestNode());
        memory.block(first.steps().getFirst(), 15);
        var next = climb(base, 70, true);
        assertFalse(uphill.owns(first));
        assertEquals(north, next.bestNode());
        assertNull(uphill.plan(paths, sight, null, base, 70, 1, 0, true, p -> !p.equals(north)));
        for (var obstruction : List.of(Blocks.BEDROCK, Blocks.WATER, Blocks.LAVA, Blocks.GRAVEL)) {
            seen(north.up(), obstruction);
            assertNull(climb(base, 70, true));
        }
        memory.expire(200);
        assertEquals(east, climb(base, 70, true).bestNode());
    }

    @Test void aDiagonalRiserOrAnOverhighFirstStepDoesNotLeaveAWayBack() {
        tread(base);
        var ramp = base.east().south().up();
        tread(ramp);
        assertNull(climb(base, 70, true));
        tread(base.east().up());
        seen(base.down(), Blocks.STONE_SLAB);
        assertNull(climb(base, 70, true));
    }
}
