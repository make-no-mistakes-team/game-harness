package io.gameharness.survival;

import static io.gameharness.survival.CaveProspect.Action.*;
import static io.gameharness.survival.Perception.OreKind.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class CaveProspectTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos start = new BlockPos(-7, 68, 6);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();
    private final CaveExplorer caves = new CaveExplorer();
    private final CaveProspect search = caves.prospect;
    private int tick;

    private void seen(BlockPos at, Block block) {
        sight.recordObserved(at, block.getDefaultState(), false);
    }

    private void tread(BlockPos p) {
        seen(p.down(), Blocks.STONE);
        for (int h = 0; h <= 2; ++h) seen(p.up(h), Blocks.AIR);
    }

    private void opening(BlockPos p) {
        tread(p);
        sight.recordCaveFace(Blocks.STONE.getDefaultState(), p, start, start.toCenterPos(), 4, 0, tick);
    }

    private CaveProspect.Action next(BlockPos p) {
        search.observe(sight, p, IRON, -90);
        search.reconsiderOre(sight, p, Set.of(), q -> false);
        return search.next(paths, sight, null, caves, p, 16, ++tick, q -> false, q -> true);
    }

    private void look() {
        assertNotNull(search.look());
        for (int i = 0; i < 6; i++) search.looked(true);
    }

    private TaskRunner.Task task(TaskRunner.TaskKind kind, String target, int count) {
        return new TaskRunner.Task("search", kind, target, count, null, true, "model");
    }

    @Test void nearYAndAnOldDeepModeCannotGrantAnOrdinaryOrderPermissionToExcavate() {
        caves.finishCaveIntoDeepMine(start, 0);
        assertTrue(CaveProspect.ordinary(task(MINE_ORE, "iron", 3), IRON, false));
        assertTrue(CaveProspect.ordinary(task(GATHER_BLOCK, "coal", 4), COAL, false));
        assertTrue(CaveProspect.ordinary(task(EXPLORE_CAVE, "iron", 16), IRON, false));
        assertTrue(CaveProspect.ordinary(task(EXPLORE_CAVE, "coal", 48), COAL, false));
        assertFalse(CaveProspect.ordinary(task(EXPLORE_CAVE, "diamond", -54), DIAMOND, false));
        assertFalse(CaveProspect.ordinary(task(DIG_DOWN, "staircase", 16), IRON, false));
        assertFalse(CaveProspect.ordinary(new TaskRunner.Task("deposit", MINE_ORE, "iron", 2, start, true, "model"),
            IRON, false));
        assertNull(caves.probeWaypoint("iron", 16, start.withY(16), 0, Direction.NORTH, sight));
        assertNull(caves.probeWaypoint("coal", 48, start.withY(48), 0, Direction.NORTH, sight));
    }

    @Test void aBranchNeedsTheChosenLayerAndExhaustsEvenWhenTheOrderIsReissued() {
        var order = task(EXPLORE_CAVE, "branch:iron", 0);
        var at = start.withY(0);
        assertTrue(CaveProspect.branch(order));
        assertFalse(CaveProspect.ordinary(order, IRON, false));
        assertFalse(CaveProspect.atLayer(order, start, 15, false));
        assertFalse(CaveProspect.atLayer(order, at.up(6), 0, true));
        assertFalse(CaveProspect.atLayer(order, at, 12, true));
        assertFalse(CaveProspect.atLayer(order, at, 0, false));
        assertTrue(CaveProspect.atLayer(order, at, 0, true));
        assertTrue(CaveProspect.branch(task(EXPLORE_CAVE, "branch:coal", 18)));
        assertFalse(CaveProspect.branch(new TaskRunner.Task("idle", EXPLORE_CAVE, "branch:iron", 0, null, true, "field")));
        assertFalse(CaveProspect.branch(task(EXPLORE_CAVE, "branch:diamond", -54)));
        var first = caves.probeWaypoint(order.target(), 0, at, 0, Direction.EAST, sight);
        var second = caves.probeWaypoint(order.target(), 0, first, 14, Direction.EAST, sight);
        assertNotNull(second);
        assertEquals(0, second.getY());
        assertNull(caves.probeWaypoint("branch:iron", 0, second, 28, Direction.SOUTH, sight));
        assertNull(caves.probeWaypoint("branch:iron", 1, at, 29, Direction.WEST, sight));
        assertNotNull(caves.probeWaypoint("lava", 0, at, 29, Direction.WEST, sight));
        assertNull(caves.probeWaypoint("branch:coal", 0, at, 29, Direction.WEST, sight));
    }

    @Test void aNearbyUphillPassageWinsOverARemoteDeepRavineEvenForALowHint() {
        for (int i = 0; i < 6; ++i) tread(start.east(i).up(i));
        var lip = start.east(6).up(6);
        opening(lip);
        opening(start.south(18).down(24));
        assertEquals(WALK, next(start));
        assertEquals(lip, search.lead().face());
        assertEquals(lip, search.plan().bestNode());
        assertTrue(search.plan().steps().stream().allMatch(s -> s.toBreak().isEmpty()));
        search.settled(lip, RouteExecutor.Status.COMPLETE);
        assertEquals(LOOK, next(lip));
        assertFalse(CaveProspect.entered(sight, lip, true, 12, false), "a bright clearing near rock");
        assertFalse(CaveProspect.entered(sight, lip, false, 1, true), "midair");
        assertTrue(CaveProspect.entered(sight, lip, true, 1, true));
    }

    @Test void aFailedLongApproachKeepsTheMouthThroughAnotherLookAndUsesNewFooting() {
        var lip = start.east(31);
        opening(lip);
        for (int i = 0; i <= 7; ++i) tread(start.east(i));
        assertEquals(WALK, next(start));
        var end = search.plan().bestNode();
        assertEquals(start.east(7), end);
        search.settled(end, RouteExecutor.Status.COMPLETE);
        assertEquals(LOOK, next(end));
        assertEquals(lip, search.lead().face());
        look();
        for (int i = 8; i < 31; ++i) tread(start.east(i));
        assertEquals(WALK, next(end));
        var second = search.plan().bestNode();
        assertTrue(second.getSquaredDistance(lip) < end.getSquaredDistance(lip));
        search.settled(second, RouteExecutor.Status.INVALIDATED);
        assertEquals(WALK, next(second));
        assertEquals(second, search.plan().steps().getFirst().from());
        assertEquals(lip, search.plan().bestNode());
    }

    @Test void anObservedLowDoorwayAllowsAShortRepairAfterInspectionButNeverAnUnknownFloor() {
        tread(start);
        tread(start.east());
        var lip = start.east(3);
        opening(lip);
        seen(start.east(2), Blocks.AIR);
        seen(start.east(2).up(), Blocks.DIRT);
        assertEquals(LOOK, next(start));
        assertNull(search.plan());
        look();
        seen(start.east(2).down(), Blocks.STONE);
        assertEquals(WALK, next(start));
        assertEquals(lip, search.plan().bestNode());
        assertTrue(search.plan().complete() && search.plan().observedTravel());
        assertEquals(List.of(start.east(2).up()), search.plan().steps().stream().flatMap(s -> s.toBreak().stream()).toList());
        search.settled(start, RouteExecutor.Status.INVALIDATED);
        seen(start.east(2).up().north(), Blocks.WATER);
        assertEquals(LOOK, next(start));
        assertNull(search.plan());
    }

    @Test void interruptedOpeningsShareTheSameCutLimitAcrossRenewedSearches() {
        tread(start);
        tread(start.east());
        var lip = start.east(3);
        opening(lip);
        seen(start.east(2).down(), Blocks.STONE);
        seen(start.east(2), Blocks.DIRT);
        seen(start.east(2).up(), Blocks.DIRT);
        int authorized = 0;
        for (int i = 0; i < 10; ++i) {
            var action = next(start);
            if (action == REPORT) break;
            if (action == LOOK) look();
            else {
                var plan = search.plan();
                assertTrue(plan.complete() && plan.observedTravel());
                authorized += plan.steps().stream().mapToInt(s -> s.toBreak().size()).sum();
                search.settled(start, RouteExecutor.Status.INVALIDATED);
                // A revised plan can ask for coal before searching for iron again.
                search.observe(sight, start, COAL, 90);
            }
        }
        assertEquals(4, authorized);
        assertEquals(REPORT, next(start));
    }

    private SafeDescent.Overlook edge(BlockPos at, int floorY, boolean witnessed) {
        return new SafeDescent.Overlook(at, Direction.WEST, at.west(), floorY, at.getY() - floorY,
            witnessed, SafeDescent.LandingSurface.DRY_SOLID, false, false, 0, null, null, false);
    }

    @Test void onlyAnObservedLandingAtTheChosenOpeningCanUseTheDropController() {
        tread(start);
        var lip = start.west().down(12);
        opening(lip);
        assertEquals(LOOK, next(start));
        var edge = edge(start, lip.getY(), true);
        assertFalse(search.canDescend(start, edge(start, lip.getY(), false), SafeDescent.Method.WATER_POUR));
        assertFalse(search.canDescend(start, edge(start, lip.getY() - 8, true), SafeDescent.Method.WATER_POUR));
        assertFalse(search.canDescend(start, edge(start.east(6), lip.getY(), true), SafeDescent.Method.WATER_POUR));
        assertFalse(search.canDescend(start, edge, SafeDescent.Method.CLIFF_STAIR));
        assertTrue(search.canDescend(start, edge, SafeDescent.Method.WATER_POUR));
        search.startDrop();
        assertFalse(search.canDescend(start, edge, SafeDescent.Method.WATER_POUR));
        assertEquals(LOOK, next(lip));
        assertTrue(search.look().subtract(lip.toCenterPos()).horizontalLength() > 2, "look beyond the landing");
    }

    @Test void aWallWithNoAccessGetsASecondAngleThenAReportInsteadOfAnotherStair() {
        for (int i = 0; i <= 3; i++) tread(start.north(i));
        opening(start.east(5));
        assertEquals(LOOK, next(start));
        var initial = search.look();
        look();
        assertEquals(WALK, next(start));
        var end = search.plan().bestNode();
        assertTrue(end.getSquaredDistance(start) >= 4);
        search.settled(end, RouteExecutor.Status.COMPLETE);
        assertEquals(LOOK, next(end));
        assertNotEquals(initial, search.look());
        look();
        for (int i = 0; i < 5; i++) {
            var action = next(end);
            if (action == REPORT) break;
            assertEquals(LOOK, action);
            look();
        }
        assertEquals(REPORT, next(end));
        assertTrue(search.report(end).contains("1 opening"));
        assertEquals(REPORT, next(end), "reissuing buys no new search at the same face");
        var fresh = end.west(28);
        tread(fresh);
        assertEquals(LOOK, next(fresh));
    }

    @Test void theSecondViewCanRevealTheOnlyRouteAroundTheWall() {
        for (int i = 0; i <= 3; i++) tread(start.north(i));
        var lip = start.east(5);
        opening(lip);
        assertEquals(LOOK, next(start));
        look();
        assertEquals(WALK, next(start));
        var side = search.plan().bestNode();
        search.settled(side, RouteExecutor.Status.COMPLETE);
        assertEquals(LOOK, next(side));
        look();
        for (int x = 1; x <= 5; x++) tread(side.east(x));
        for (int z = side.getZ(); z < lip.getZ(); ++z) tread(new BlockPos(lip.getX(), lip.getY(), z));
        assertEquals(WALK, next(side));
        assertEquals(lip, search.plan().bestNode());
        assertTrue(search.plan().steps().stream().noneMatch(s -> s.to().equals(start)));
        search.settled(lip, RouteExecutor.Status.COMPLETE);
        assertEquals(LOOK, next(lip));
        assertTrue(search.leave());
        assertNull(search.look());
        assertFalse(search.leave());
    }

    @Test void aWetIronLeadInterruptsTheCaveWalkWithoutGrantingACutIntoWater() {
        var from = start.withY(16);
        for (int i = 0; i < 9; i++) tread(from.east(i));
        opening(from.east(9));
        assertEquals(WALK, next(from));
        var walk = search.plan();
        var ore = from.south(3).down(5);
        seen(ore, Blocks.IRON_ORE);
        seen(ore.up(), Blocks.WATER);
        seen(from.north(), Blocks.COAL_ORE);
        assertEquals(LOOK, next(from));
        assertEquals(ore, search.lead().face());
        assertFalse(search.owns(walk));
        assertNull(search.plan());
        look();
        var bank = from.south(2).down(5);
        tread(bank);
        assertEquals(bank, CaveProspect.landing(sight, ore, from, p -> false));
        assertNull(CaveProspect.landing(sight, ore, from, p -> true));
        assertNull(new OreDeposits(sight, from.toCenterPos(), true, p -> false)
            .prospect(IRON, false, Set.of(), p -> true));
    }

    @Test void aWetLeadThatStaysInaccessibleGetsReportedAndAClearerFaceCanReopenTheSearch() {
        var feet = start.withY(16);
        tread(feet);
        var ore = feet.south(2).down(5);
        seen(ore, Blocks.IRON_ORE);
        seen(ore.up(), Blocks.WATER);
        for (int i = 0; i < 6; i++) {
            var action = next(feet);
            if (action == REPORT) break;
            assertEquals(LOOK, action);
            look();
        }
        assertEquals(REPORT, next(feet));
        assertTrue(search.report(feet).contains(ore.toShortString()));
        assertTrue(search.report(feet).contains("fluid"));
        seen(ore.up(), Blocks.AIR);
        assertEquals(ore, new OreDeposits(sight, feet.toCenterPos(), true, p -> false)
            .prospect(IRON, false, Set.of(), p -> true));
    }

    @Test void aDryAccessibleFaceTakesPrecedenceOverNearbyWaterAndTheWrongResource() {
        for (int i = 0; i < 7; i++) tread(start.east(i));
        var wet = start.west();
        seen(wet, Blocks.IRON_ORE);
        seen(wet.up(), Blocks.WATER);
        seen(start.north(), Blocks.COAL_ORE);
        var dry = start.east(7);
        seen(dry, Blocks.IRON_ORE);
        var deposits = new OreDeposits(sight, start.toCenterPos(), true, p -> false);
        assertEquals(dry, deposits.prospect(IRON, true, Set.of(), p -> true));
        seen(dry, Blocks.AIR);
        assertNull(deposits.prospect(IRON, true, Set.of(), p -> true));
    }

    @Test void aWideSearchOnlyUsesKnownGroundAndCannotPaceForever() {
        sight.enterDimension(World.OVERWORLD);
        for (int i = 0; i <= 32; ++i) tread(start.east(i));
        var feet = start;
        var visits = new ArrayList<BlockPos>();
        for (int i = 0; i < 20; ++i) {
            caves.recordPlayerPosition(feet, 15, false, tick);
            var action = next(feet);
            if (action == REPORT) break;
            if (action == LOOK) look();
            else {
                assertTrue(search.plan().steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
                feet = search.plan().bestNode();
                assertFalse(visits.contains(feet));
                visits.add(feet);
                search.settled(feet, RouteExecutor.Status.COMPLETE);
            }
        }
        assertTrue(visits.size() >= 2 && visits.size() <= 3);
        assertEquals(REPORT, next(feet));
        sight.enterDimension(World.NETHER);
        assertEquals(LOOK, next(feet), "a prior dimension cannot spend these checks");
    }

    private CaveProspect.Action inside(BlockPos feet) {
        search.observe(sight, feet, IRON, -90, true);
        search.reconsiderOre(sight, feet, Set.of(), q -> false);
        return search.next(paths, sight, null, caves, feet, 16, ++tick, q -> false, q -> true);
    }

    @Test void ceilingAndFloorSamplesInOneDescendingPassageDoNotSpendTheOpeningBudget() {
        var lip = start.east(4);
        for (int i = 0; i <= 4; i++) tread(start.east(i));
        sight.recordCaveFace(Blocks.STONE.getDefaultState(), lip.up(2), start, start.toCenterPos(), 6, 0, tick);
        assertEquals(WALK, next(start));
        assertEquals(lip, search.plan().bestNode());
        search.settled(lip, RouteExecutor.Status.COMPLETE);
        assertEquals(LOOK, next(lip));
        assertTrue(search.look().x > lip.getX() + 3 && search.look().y < lip.getY() + 1);
        look();
        var feet = lip;
        for (int leg = 0; leg < 4; leg++) {
            for (int i = 1; i <= 9; i++) {
                var point = feet.east(i).down(i / 3);
                tread(point);
                sight.recordCaveFace(Blocks.STONE.getDefaultState(), point.up(i % 3), feet,
                    feet.toCenterPos(), 1, 0, tick);
            }
            assertEquals(WALK, inside(feet));
            assertTrue(search.plan().steps().stream().allMatch(s -> s.toBreak().isEmpty()
                && s.toPlace().isEmpty() && s.to().getX() > s.from().getX()));
            assertEquals(feet.east(9).down(3), search.plan().bestNode());
            feet = search.plan().bestNode();
            search.settled(feet, RouteExecutor.Status.COMPLETE);
        }
        assertEquals(LOOK, inside(feet));
        look();
        assertEquals(REPORT, inside(feet));
        assertTrue(search.report(feet).contains("4 passage"));
    }

    @Test void obstructionAtTheLipCanRedirectIntoAHigherSidePassageAndOreCanInterrupt() {
        for (int i = 0; i <= 8; i++) tread(start.east(i));
        for (int i = 1; i <= 6; i++) tread(start.north(i).up(1));
        assertEquals(WALK, inside(start));
        assertEquals(start.east(8), search.plan().bestNode());
        search.settled(start, RouteExecutor.Status.STUCK);
        assertEquals(WALK, inside(start));
        assertEquals(start.north(6).up(), search.plan().bestNode());
        var ore = start.west().down();
        seen(ore, Blocks.IRON_ORE);
        seen(ore.up(), Blocks.WATER);
        assertEquals(LOOK, inside(start));
        assertEquals(ore, search.lead().face());
        assertNull(search.plan());
    }

    @Test void anUnreturnableDropAndAFloodedPassageDoNotBuyAnExploratoryWalk() {
        tread(start);
        for (int i = 1; i <= 6; i++) {
            tread(start.east(i).down(2));
            seen(start.east(i).up(), Blocks.AIR);
            tread(start.west(i));
        }
        seen(start.west(), Blocks.WATER);
        opening(start.east(6).down(2));
        for (int i = 0; i < 6; i++) {
            var action = inside(start);
            if (action == REPORT) return;
            assertEquals(LOOK, action);
            assertNull(search.plan());
            look();
        }
        fail("the unsupported lip should have been retired");
    }

    @Test void turnIntoAShadedBranchBeforeContinuingAcrossAnOpenShelf() {
        var lip = start.east(4);
        for (int i = 0; i <= 4; i++) tread(start.east(i));
        opening(lip);
        assertEquals(WALK, next(start));
        search.settled(lip, RouteExecutor.Status.COMPLETE);
        for (int i = 1; i <= 9; i++) tread(lip.east(i));
        for (int i = 1; i <= 6; i++) tread(lip.south(i).down(i / 2));
        var end = lip.south(6).down(3);
        sight.recordCaveFace(Blocks.STONE.getDefaultState(), end.up(), lip, lip.toCenterPos(), 0, 0, tick);
        assertEquals(WALK, next(lip));
        assertEquals(end, search.plan().bestNode());
        search.settled(end, RouteExecutor.Status.COMPLETE);
        assertEquals(LOOK, inside(end));
        assertTrue(search.look().z > end.getZ() + 3);
    }
}
