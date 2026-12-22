package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class GroundPassageTest {
    private static final BlockPos START = new BlockPos(-28, 79, 38);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void see(BlockPos at, Block b) { sight.recordObserved(at, b.getDefaultState(), false); }

    private void step(BlockPos feet, Block floor, Block cover) {
        see(feet.down(), floor);
        see(feet, cover);
        for (int dy = 1; dy <= 4; dy++) see(feet.up(dy), Blocks.AIR);
    }

    private Pathfinder.Plan buildTo(BlockPos goal) {
        return paths.search(sight, null, START, Pathfinder.Goal.near(goal, 0), Pathfinder.Options.passage(32));
    }

    private static void walks(Pathfinder.Plan route) {
        assertNotNull(route);
        assertTrue(route.complete());
        assertFalse(route.isEmpty());
        assertTrue(route.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()),
            route.steps()::toString);
    }

    @Test void aDryDipWithAnEasyExitCostsNoDirtEvenWithPlentyOnTheBar() {
        for (var cover : List.of(Blocks.AIR, Blocks.SNOW, Blocks.SHORT_GRASS)) {
            step(START, Blocks.GRASS_BLOCK, cover);
            step(START.east().down(), Blocks.ICE, cover);
            step(START.east(2), Blocks.PACKED_ICE, cover);
            var route = buildTo(START.east(2));
            walks(route);
            assertEquals(Pathfinder.MoveKind.DROP, route.steps().getFirst().kind());
            assertEquals(Pathfinder.MoveKind.STEP_UP, route.steps().getLast().kind());
        }
    }

    @Test void twoWitnessedSnowyStepsEachWayNeedNoDeck() {
        int[] heights = {0, -1, -2, -1, 0};
        for (int i = 0; i < heights.length; i++)
            step(START.east(i).up(heights[i]), Blocks.DIRT, Blocks.SNOW);
        walks(buildTo(START.east(4)));
    }

    private Pathfinder.Plan walk(BlockPos from, BlockPos to, BlockPos buildFrom) {
        return new TerrainPassage().groundApproach(paths, sight, null, from, to, buildFrom,
            false, new SurfaceCourse(), 20);
    }

    @Test void anIceShelfCanAdvanceUnderASpanWithoutAssumingTheWholeFloor() {
        var coast = START.east(15).down();
        step(START, Blocks.GRASS_BLOCK, Blocks.SNOW);
        for (int x = 1; x <= 16; x++) {
            var p = START.east(x).down();
            if (x <= 5 || x >= 9) step(p, Blocks.ICE, Blocks.AIR);
            else for (int y = 0; y <= 3; y++) see(p.up(y), Blocks.AIR);
        }
        var deck = buildTo(coast);
        assertTrue(deck.complete());
        assertEquals(8, deck.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        var approach = walk(START, coast, START);
        walks(approach);
        assertEquals(START.east(4).down(), approach.bestNode());
        assertEquals(Pathfinder.MoveKind.DROP, approach.steps().getFirst().kind());
        assertNull(sight.getObserved(START.east(6).down(2)));
        assertNull(walk(START.east(5).down(), coast, START.east(5).down()));
        for (int x = 6; x <= 8; x++) step(START.east(x).down(), Blocks.ICE, Blocks.AIR);
        var remainder = walk(START.east(5).down(), coast, START.east(5).down());
        walks(remainder);
        assertEquals(coast, remainder.bestNode());
    }

    @Test void checkTheNewStandingPlaneBeforePillaringBesideAHill() {
        var rising = START.east(2).up();
        var bank = START.east(6).up(2);
        step(START, Blocks.GRASS_BLOCK, Blocks.SNOW);
        step(START.east(), Blocks.GRASS_BLOCK, Blocks.SNOW);
        step(rising, Blocks.GRASS_BLOCK, Blocks.AIR);
        step(rising.south().up(2), Blocks.STONE, Blocks.AIR);
        step(rising.east(), Blocks.GRASS_BLOCK, Blocks.AIR);
        step(rising.east(2), Blocks.GRASS_BLOCK, Blocks.AIR);
        for (int y = 0; y <= 3; y++) see(rising.east(3).up(y), Blocks.AIR);
        step(bank, Blocks.STONE, Blocks.AIR);
        var deck = buildTo(bank);
        assertTrue(deck.complete());
        assertEquals(4, deck.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        var approach = walk(START, bank, rising);
        walks(approach);
        assertTrue(approach.bestNode().getX() > rising.getX());

        var route = new RouteExecutor(null, null, sight);
        var segment = deck.steps().subList(1, deck.steps().size());
        route.setPlan(new Pathfinder.Plan(segment, true, bank, true));
        assertNull(route.approachingBuild(START.east()));
        assertEquals(Pathfinder.MoveKind.PILLAR, route.approachingBuild(rising).kind());
        assertNull(route.approachingBuild(rising), "one check before a placement");
        see(rising.east(3).down(), Blocks.GRASS_BLOCK);
        var remainder = walk(rising, bank, rising);
        walks(remainder);
        assertEquals(bank, remainder.bestNode());
    }

    @Test void aRealGapOrADeadEndDoesNotAuthorizeALowerDetour() {
        step(START, Blocks.STONE, Blocks.AIR);
        var bank = START.east(6);
        step(bank, Blocks.STONE, Blocks.AIR);
        for (int x = 1; x <= 5; x++)
            for (int y = -1; y <= 2; y++) see(START.east(x).up(y), Blocks.AIR);
        assertNull(walk(START, bank, START));
        var route = buildTo(bank);
        assertTrue(route.complete());
        assertEquals(5, route.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        for (int x = 1; x <= 5; x++) step(START.east(x).down(2), Blocks.DIRT, Blocks.AIR);
        assertNull(walk(START, bank, START));
        assertTrue(buildTo(bank).complete());
        see(START.east(3).down(), Blocks.LAVA);
        assertNull(walk(START, bank, START));
        assertFalse(buildTo(bank).complete());
    }

    @Test void stageOnlyForAWitnessedFundableGapAndRecheckAfterTheSwap() {
        var pack = new SimpleInventory(41);
        pack.setStack(10, new ItemStack(Items.DIRT, 7));
        step(START, Blocks.GRASS_BLOCK, Blocks.AIR);
        var bank = START.east(6);
        step(bank, Blocks.STONE, Blocks.SNOW);
        assertEquals(0, TaskRunner.passageDeficit(paths, sight, null, START, bank, false, 1, pack, false, 0));
        for (int x = 1; x <= 5; x++)
            for (int y = -1; y <= 2; y++) see(START.east(x).up(y), Blocks.AIR);
        assertEquals(0, TaskRunner.passageDeficit(paths, sight, null, START, bank, false, 1, pack, false, 0),
            "a sighted block without a way onward does not justify a swap");
        step(bank.east(), Blocks.STONE, Blocks.SNOW);
        assertEquals(4, TaskRunner.passageDeficit(paths, sight, null, START, bank, false, 1, pack, false, 0));
        assertEquals(0, TaskRunner.passageDeficit(paths, sight, null, START, bank, false, 5, pack, false, 0));
        assertTrue(paths.search(sight, null, START, Pathfinder.Goal.near(bank, 0),
            Pathfinder.Options.passage(1)).isEmpty());
        pack.setStack(10, new ItemStack(Items.DIRT, 3));
        assertEquals(0, TaskRunner.passageDeficit(paths, sight, null, START, bank, false, 1, pack, false, 0));
        see(bank.down(), Blocks.AIR);
        assertFalse(buildTo(bank).complete());
    }

    @Test void doNotStepAcrossAnUnknownWallHazardOrBareSnowWithoutItsFloor() {
        var bank = START.east(6);
        for (int x = 0; x <= 6; x++) step(START.east(x), Blocks.GRASS_BLOCK, Blocks.SNOW);
        walks(walk(START, bank, START));
        for (Block hazard : List.of(Blocks.AIR, Blocks.POWDER_SNOW, Blocks.WATER, Blocks.LAVA, Blocks.OAK_FENCE)) {
            see(START.east().down(), hazard);
            assertNull(walk(START, bank, START));
        }
        see(START.east().down(), Blocks.GRASS_BLOCK);
        see(START.east(), Blocks.STONE);
        see(START.east().up(), Blocks.STONE);
        assertNull(walk(START, bank, START));
        step(START.east(), Blocks.DIRT, Blocks.SNOW);
        see(START.down(), Blocks.AIR);
        assertNull(walk(START, bank, START));
    }

    @Test void aSnowStairCanEndOnAWitnessedDescendingRunoutWithoutReachingTheValley() {
        for (int x = 0; x <= 4; x++) step(START.east(x).down(x), Blocks.DIRT, Blocks.SNOW);
        var passage = new TerrainPassage();
        var goal = passage.select(START, 0, null, false, new SurfaceCourse(),
            p -> TaskRunner.terrainCell(sight.getObserved(p)), 40);
        assertEquals(START.east(2).down(2), goal);
        walks(buildTo(goal));
        assertFalse(buildTo(START.east(4).down(4)).complete());
    }

    @Test void onlyCheckTheImmediateWitnessedCoverAndNeverAssumeItsHiddenSupport() {
        step(START, Blocks.GRASS_BLOCK, Blocks.SNOW);
        var landing = START.east().down();
        var end = START.east(2);
        step(end, Blocks.GRASS_BLOCK, Blocks.SNOW);
        see(landing, Blocks.SNOW);
        see(landing.up(), Blocks.AIR);
        see(landing.up(2), Blocks.AIR);
        var planned = buildTo(end).steps().getFirst();
        assertEquals(Pathfinder.MoveKind.BRIDGE, planned.kind());
        var course = new SurfaceCourse();
        for (var floor : List.of(Blocks.ICE, Blocks.AIR, Blocks.LAVA, Blocks.POWDER_SNOW, Blocks.OAK_FENCE)) {
            var passage = new TerrainPassage();
            var visited = new java.util.ArrayList<BlockPos>();
            var chosen = passage.coveredLanding(sight, START, end, planned, course, 1, p -> {
                visited.add(p);
                return p.equals(landing.down()) ? floor.getDefaultState() : sight.getObserved(p);
            });
            assertEquals(List.of(landing, landing.up(), landing.down()), visited);
            assertNull(sight.getObserved(landing.down()), "do not reveal a hidden material");
            if (floor == Blocks.ICE) {
                assertNotNull(chosen);
                assertEquals(Pathfinder.MoveKind.DROP, chosen.kind());
                assertEquals(landing, chosen.to());
            } else assertNull(chosen);
            assertNull(passage.coveredLanding(sight, START, end, planned, course, 2, p -> fail("repeated probe")));
        }
        var passage = new TerrainPassage();
        assertNull(passage.coveredLanding(sight, START.west(), end, planned, course, 3, p -> fail("not adjacent")));
        see(landing, Blocks.AIR);
        assertNull(passage.coveredLanding(sight, START, end, planned, course, 4, p -> fail("no covering")));
    }
}
