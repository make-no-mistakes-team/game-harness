package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.LedgeAction.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LowerTreadTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private static final BlockPos TOP = new BlockPos(-17, 74, 3);
    private final LedgeExit.Search search = new LedgeExit.Search();
    private final Perception sight = new Perception(null, false);

    private void tread(BlockPos at, Block material, boolean snow) {
        sight.recordObserved(at.down(), material.getDefaultState(), false);
        sight.recordObserved(at, (snow ? Blocks.SNOW : Blocks.AIR).getDefaultState(), false);
        sight.recordObserved(at.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(at.up(2), Blocks.AIR.getDefaultState(), false);
    }

    private void shelf(Block material, boolean snow) {
        for (int i = 0; i <= 2; i++) {
            var p = TOP.east(i);
            tread(p, material, snow);
            sight.recordObserved(p.down(2), Blocks.AIR.getDefaultState(), false);
        }
    }

    private void column(BlockPos edge, int cells) {
        for (int y = -cells; y <= 1; y++) sight.recordObserved(edge.up(y), Blocks.AIR.getDefaultState(), false);
    }

    private LedgeExit.Cell probe(BlockPos p) { return LedgeExit.cell(sight.getObserved(p)); }

    private TaskRunner.LedgePlan choose(BlockPos feet, int tick, Pathfinder.Plan route, Predicate<BlockPos> cut) {
        return TaskRunner.lowerTread(search, feet, null, 0, 20, tick, route, this::probe, cut,
            p -> sight.getObserved(p) == null);
    }

    @Test void distantRecoveryAndStairSearchTakeTheSameSideExitFromConnectedSnowOrStone() {
        var site = TOP.east(215).down(9);
        var order = new TaskRunner.Task("return", TaskRunner.TaskKind.RECOVER_ITEMS, "last_death", 1, site, true, "model");
        var lower = TOP.south().down(3);
        for (Block material : List.of(Blocks.STONE, Blocks.OAK_LEAVES, Blocks.OAK_PLANKS)) {
            for (boolean snow : List.of(true, false)) {
                search.clear();
                var journey = new DeathMemory.ReturnJourney();
                var stairs = new StairApproach();
                shelf(material, snow);
                column(TOP.south(), 3);
                tread(lower, Blocks.DIRT, snow);
                tread(lower.south(), Blocks.STONE, false);
                assertTrue(StairApproach.thin(sight, TOP));
                assertTrue(TaskRunner.seekStairSite(sight, TOP, true, this::probe));
                assertFalse(TaskRunner.seekStairSite(sight, lower, true, this::probe));
                assertFalse(LedgeExit.elevated(TOP, this::probe));
                assertFalse(LedgeExit.endsAhead(TOP, 0, this::probe));
                var paths = new Pathfinder();
                var goal = Pathfinder.Goal.near(site, 3);
                var partial = paths.search(sight, null, TOP, goal, Pathfinder.Options.travel(0, false));
                assertFalse(partial.complete());
                assertFalse(paths.search(sight, null, TOP, Pathfinder.Goal.near(lower, 0), TerrainPassage.WALK).complete());
                for (int tick = 1; tick <= 20; tick++) {
                    var feet = TOP.east(tick / 6 % 3);
                    assertEquals(DeathMemory.ReturnJourney.Result.CONTINUE,
                        journey.observe(order, null, Math.sqrt(feet.getSquaredDistance(site)), tick, tick));
                    assertEquals(KEEP_ROUTE, choose(feet, tick, partial, ignored -> false).action());
                }
                // A short interruption and a change of destination cannot
                // buy a new attempt on the same pair of supports.
                for (int tick = 81; tick <= 87; tick++) {
                    assertEquals(KEEP_ROUTE, choose(TOP, tick, null, ignored -> false).action());
                    assertEquals(StairApproach.Action.APPROACH, stairs.next(sight, TOP, true, 0, tick, p -> true));
                }
                var plan = choose(TOP, 88, partial, ignored -> false);
                assertEquals(new TaskRunner.LedgePlan(STEP, lower), plan);
                assertTrue(LedgeExit.valid(TOP, plan.target(), 20, this::probe));
                assertTrue(LedgeExit.aboveLanding(TOP, lower));
                assertFalse(LedgeExit.aboveLanding(lower, lower));
                assertEquals(StairApproach.Action.DIG, stairs.next(sight, lower, true, 0, 100, p -> true));
                assertEquals(KEEP_ROUTE, choose(lower, 100, null, ignored -> false).action());
            }
        }
        assertTrue(TaskRunner.recoveryStall(210.4).contains("210m from death site"));
        assertTrue(TaskRunner.recoveryStall(3.2).contains("at death site"));
    }

    @Test void aProductiveWalkAndACompleteRouteWinUntilThereIsPhysicalFailure() {
        shelf(Blocks.STONE, false);
        for (int x = 0; x < 36; x++) {
            var p = TOP.east(x);
            tread(p, Blocks.STONE, false);
            column(p.south(), 3);
            tread(p.south().down(3), Blocks.STONE, false);
        }
        var path = new Pathfinder().search(sight, null, TOP, Pathfinder.Goal.near(TOP.east(35), 0), TerrainPassage.WALK);
        assertTrue(path.complete());
        for (int tick = 1; tick <= 40; tick++) assertEquals(KEEP_ROUTE, choose(TOP, tick, path, p -> true).action());
        search.clear();
        for (int tick = 1; tick <= 160; tick++)
            assertEquals(KEEP_ROUTE, choose(TOP.east(tick / 5), tick, null, p -> true).action());
    }

    @Test void missingLandingGetsABoundedLookFromVerifiedFootingAndATouchdownRequiresNewEvidence() {
        shelf(Blocks.OAK_LEAVES, true);
        BlockPos edge = TOP.east(3);
        column(edge, 1);
        for (int tick = 1; tick <= 27; tick++) choose(TOP, tick, null, p -> false);
        var plan = choose(TOP, 28, null, p -> false);
        assertEquals(new TaskRunner.LedgePlan(INSPECT, edge), plan);
        assertEquals(TOP.east(2), LedgeExit.vantage(TOP, edge, this::probe));
        assertNull(LedgeExit.vantage(TOP, edge,
            p -> p.equals(TOP.east().down()) ? LedgeExit.Cell.BLOCKED : probe(p)));
        assertEquals(INSPECT, choose(TOP.east(2), 43, null, p -> false).action());
        for (int tick = 44; tick <= 95; tick++) {
            var action = choose(TOP.east(2), tick, null, p -> false);
            assertNotEquals(STEP, action.action());
            if (tick >= 80) assertEquals(KEEP_ROUTE, action.action());
        }
        column(edge, 3);
        var lower = edge.down(3);
        tread(lower, Blocks.STONE, false);
        assertEquals(lower, choose(TOP.east(2), 96, null, p -> false).target());
        sight.recordObserved(lower.up(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(LedgeExit.valid(TOP.east(2), lower, 20, this::probe));
        assertEquals(KEEP_ROUTE, choose(TOP.east(2), 97, null, p -> false).action());
    }

    @Test void aSideNotchRequiresARealCutAndASecondWitnessedDrop() {
        for (var material : List.of(Blocks.OAK_LEAVES, Blocks.STONE)) {
            search.clear();
            shelf(material, true);
            BlockPos notch = TOP.north().down(), landing = notch.north().down(3);
            tread(notch.up(), material, false);
            sight.recordObserved(notch.down(), material.getDefaultState(), false);
            column(TOP.north(2), 4);
            tread(landing, Blocks.STONE, false);
            for (int t = 1; t <= 30; t++) choose(TOP, t, null, p -> false);
            assertEquals(KEEP_ROUTE, choose(TOP, 31, null, p -> false).action());
            assertEquals(new TaskRunner.LedgePlan(CUT, notch), choose(TOP, 32, null, notch::equals));
            assertFalse(LedgeExit.valid(TOP, notch, 20, this::probe));
            sight.recordObserved(notch, Blocks.AIR.getDefaultState(), false);
            assertTrue(LedgeExit.valid(TOP, notch, 20, this::probe));
            assertEquals(new TaskRunner.LedgePlan(STEP, notch), choose(TOP, 33, null, p -> false));
            assertTrue(LedgeExit.valid(notch, landing, 20, this::probe));
        }
    }

    @Test void aClimbBackUpCannotTriggerTheSameAutomaticExitAgain() {
        shelf(Blocks.STONE, false);
        var landing = TOP.south().down();
        column(TOP.south(), 1);
        tread(landing, Blocks.DIRT, false);
        for (int tick = 1; tick <= 27; tick++) choose(TOP, tick, null, p -> false);
        assertEquals(new TaskRunner.LedgePlan(STEP, landing), choose(TOP, 28, null, p -> false));
        search.issued(landing);
        assertNotEquals(STEP, choose(TOP, 32, null, p -> false).action(), "even a failed takeoff spends the attempt");
        choose(landing, 36, null, p -> false);
        for (int tick = 37; tick < 125; tick++) {
            assertNotEquals(STEP, choose(TOP, tick, null, p -> false).action());
        }
        // A newly observed different route is still available.
        var alternative = TOP.north().down(2);
        column(TOP.north(), 2);
        tread(alternative, Blocks.DIRT, false);
        assertEquals(alternative, choose(TOP, 125, null, p -> false).target());
        // The rejected automatic exit is not a permanent ban on walking here.
        assertTrue(LedgeExit.valid(TOP, landing, 20, this::probe));
    }

    @Test void preferANewWayDownToTheSameFailedSideStep() {
        shelf(Blocks.STONE, true);
        var old = TOP.north().down();
        var exit = TOP.south().down(3);
        column(TOP.north(), 1);
        column(TOP.south(), 3);
        tread(old, Blocks.STONE, false);
        tread(exit, Blocks.STONE, false);
        assertEquals(old, LedgeExit.choose(TOP, 0, 20, this::probe));
        for (int tick = 1; tick <= 15; tick++) choose(old, tick, null, p -> false);
        for (int tick = 16; tick < 35; tick++) choose(TOP, tick, null, p -> false);
        assertEquals(exit, choose(TOP, 35, null, p -> false).target());
    }

    @Test void sightOfOnlyTheUpperFaceIsNotProofOfAnExcavationSite() {
        for (var material : List.of(Blocks.OAK_LEAVES, Blocks.STONE)) {
            tread(TOP, material, true);
            column(TOP.east(), 1);
            assertFalse(StairApproach.thin(sight, TOP));
            assertTrue(TaskRunner.seekStairSite(sight, TOP, true, this::probe));
        }
        tread(TOP.west(), Blocks.STONE, true);
        assertFalse(TaskRunner.seekStairSite(sight, TOP, true, this::probe));
        assertTrue(TaskRunner.seekStairSite(sight, TOP, false, this::probe));
    }

    @Test void aLandmarkBeneathTheSupportCannotSendThePlayerWalkingInAnArbitraryDirection() {
        shelf(Blocks.OAK_LEAVES, true);
        sight.recordObserved(TOP.down(5), Blocks.OAK_LOG.getDefaultState(), false);
        var stairs = new StairApproach();
        float yaw = 132;
        for (int tick = 1; tick <= 20; tick++) {
            var action = stairs.next(sight, TOP, true, yaw, tick, p -> true);
            assertNotEquals(StairApproach.Action.APPROACH, action);
            assertTrue(Math.abs(stairs.turn() - 132) < 150);
            yaw = stairs.turn();
        }
    }

    @Test void firmButRefusedStairMustConsiderAVisibleDropAndRecheckAtTheNewTread() {
        var stairs = new StairApproach();
        var progress = new ProgressMonitor();
        var lower = TOP.south().down(3);
        tread(TOP, Blocks.STONE, true);
        tread(TOP.east(), Blocks.STONE, true);
        column(TOP.south(), 3);
        tread(lower, Blocks.DIRT, false);
        tread(lower.south(), Blocks.DIRT, false);
        assertNull(sight.getObserved(TOP.down(2)));
        assertNull(sight.getObserved(TOP.east().down(2)));
        assertTrue(StairApproach.ready(sight, TOP));
        assertFalse(TaskRunner.seekStairSite(sight, TOP, true, this::probe));
        progress.observeDepth(TOP, 16, true, 1);
        progress.descentBlocked(true);
        assertFalse(progress.permitsStair(TOP, 16, 2));
        assertTrue(TaskRunner.seekStairSite(sight, TOP, progress.permitsStair(TOP, 16, 2), this::probe));
        assertFalse(new Pathfinder().search(sight, null, TOP, Pathfinder.Goal.near(lower, 0), TerrainPassage.WALK).complete());
        for (int tick = 2; tick <= 60; tick++) {
            int now = tick;
            var action = TaskRunner.stairAction(stairs, sight, TOP, true, 90, now,
                p -> progress.permitsStair(p, 16, now), target -> {
                    var plan = TaskRunner.lowerTread(search, TOP, target, Math.PI, 20, now, null,
                        this::probe, p -> false, p -> sight.getObserved(p) == null);
                    if (plan.action() == KEEP_ROUTE) return false;
                    assertEquals(lower, target);
                    assertEquals(new TaskRunner.LedgePlan(STEP, lower), plan);
                    return true;
                });
            assertNotEquals(StairApproach.Action.DIG, action);
            if (action == StairApproach.Action.DESCEND) {
                assertTrue(LedgeExit.valid(TOP, lower, 20, this::probe));
                assertEquals(StairApproach.Action.DIG, TaskRunner.stairAction(stairs, sight, lower, true, 0,
                    now + 10, p -> progress.permitsStair(p, 16, now + 10), p -> fail("already at a permitted site")));
                return;
            }
        }
        fail("the rejected tread prevented a legal drop");
    }

    @Test void repeatedBoundaryCrossingsAreNotNewTravelTowardTheRecoverySite() {
        BlockPos site = TOP.east(215).down(9);
        var order = new TaskRunner.Task("return", TaskRunner.TaskKind.RECOVER_ITEMS, "last_death", 1, site, true, "model");
        var journey = new DeathMemory.ReturnJourney();
        for (int i = 0; i <= 4; i++) tread(TOP.east(i), Blocks.STONE, true);
        var lower = TOP.south().down(3);
        column(TOP.south(), 3);
        tread(lower, Blocks.DIRT, false);
        var route = new Pathfinder().search(sight, null, TOP, Pathfinder.Goal.near(site, 3),
            Pathfinder.Options.travel(0, false));
        assertFalse(route.complete());
        for (int tick = 1; tick <= 120; tick++) {
            int leg = tick % 40;
            var feet = TOP.east(Math.min(leg, 40 - leg) / 5);
            double distance = Math.sqrt(feet.getSquaredDistance(site));
            assertTrue(distance > DeathMemory.SCATTER_RADIUS);
            assertEquals(DeathMemory.ReturnJourney.Result.CONTINUE, journey.observe(order, null, distance, tick, tick));
            var plan = TaskRunner.lowerTread(search, feet, order.pos(), Math.PI, 20, tick, route, this::probe,
                p -> false, p -> sight.getObserved(p) == null);
            if (plan.action() != STEP) continue;
            assertTrue(tick > 40);
            assertEquals(lower, plan.target());
            assertTrue(LedgeExit.valid(feet, lower, 20, this::probe));
            return;
        }
        fail("returning to the same four-block boundary kept renewing the search");
    }

    @Test void aStillPermittedSiteAndAnAirborneTickDoNotDispatchALowerStep() {
        var stairs = new StairApproach();
        tread(TOP, Blocks.STONE, true);
        tread(TOP.east(), Blocks.STONE, true);
        column(TOP.south(), 3);
        tread(TOP.south().down(3), Blocks.DIRT, false);
        assertEquals(StairApproach.Action.DIG, TaskRunner.stairAction(stairs, sight, TOP, true, 0, 1,
            p -> true, p -> fail("the current stair is usable")));
        assertNotEquals(StairApproach.Action.DIG, TaskRunner.stairAction(stairs, sight, TOP, false, 0, 2,
            p -> false, p -> fail("not grounded")));
    }

    @Test void aRepeatedBoundaryCannotSpendTheStairBudgetOnMoreBlockedTargets() {
        var stairs = new StairApproach();
        for (int i = 0; i <= 4; i++) tread(TOP.east(i), Blocks.STONE, true);
        for (int i = 1; i <= 10; i++) {
            var site = TOP.north(i * 5).down(5);
            tread(site, Blocks.DIRT, false);
            tread(site.north(), Blocks.STONE, false);
        }
        for (int tick = 1; tick <= 240; tick++) {
            int leg = tick % 40;
            var feet = TOP.east(Math.min(leg, 40 - leg) / 5);
            var action = TaskRunner.stairAction(stairs, sight, feet, true, 0, tick,
                p -> p.getY() < TOP.getY(), p -> false);
            if (action == StairApproach.Action.BLOCKED) return;
        }
        fail("pacing renewed the site budget");
    }

    @Test void aNewLongWalkPastTheOldBoundaryAndAConfirmedLandingResetTheSearch() {
        for (int i = 0; i <= 36; i++) {
            var p = TOP.south(i);
            tread(p, Blocks.STONE, true);
            column(p.east(), 3);
            tread(p.east().down(3), Blocks.DIRT, false);
        }
        var site = TOP.south(210).down(9);
        var route = new Pathfinder().search(sight, null, TOP, Pathfinder.Goal.near(site, 3),
            Pathfinder.Options.travel(0, false));
        assertFalse(route.complete());
        for (int tick = 1; tick <= 175; tick++) {
            var feet = TOP.south(tick / 5);
            assertEquals(KEEP_ROUTE, TaskRunner.lowerTread(search, feet, site, Math.PI, 20, tick, route,
                this::probe, p -> false, p -> false).action());
        }
        assertFalse(search.confined(TOP.south(35).east().down(3), 176));
    }

    @Test void aRealExitUsesTheRequestedHeadingButStillHonorsMissingSupportAndLowHealth() {
        tread(TOP, Blocks.STONE, true);
        for (var edge : List.of(TOP.south(), TOP.north())) {
            column(edge, 3);
            tread(edge.down(3), Blocks.DIRT, false);
        }
        for (int tick = 1; tick <= 30; tick++) choose(TOP, tick, null, p -> false);
        var site = TOP.north(200);
        assertEquals(TOP.north().down(3), TaskRunner.lowerTread(search, TOP, site, Math.PI / 2, 20, 31,
            null, this::probe, p -> false, p -> false).target());
        assertEquals(KEEP_ROUTE, TaskRunner.lowerTread(search, TOP, site, 0, 10, 32, null,
            this::probe, p -> false, p -> false).action());
        var plan = TaskRunner.lowerTread(search, TOP, site, 0, 20, 33, null,
            p -> p.getY() <= TOP.getY() - 4 ? LedgeExit.Cell.BLOCKED : probe(p),
            p -> false, p -> p.getY() <= TOP.getY() - 4);
        assertEquals(INSPECT, plan.action());
    }
}
