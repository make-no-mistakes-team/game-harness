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

final class ForestTravelTest {
    private static final BlockPos START = new BlockPos(-28, 73, 12);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();
    private final SurfaceCourse course = new SurfaceCourse();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void tread(BlockPos at, Block floor) {
        see(at.down(), floor);
        for (int h = 0; h <= 3; h++) see(at.up(h), Blocks.AIR);
    }

    private Pathfinder.Plan through() {
        return ForestTravel.through(paths, sight, null, START, 0, course, 12);
    }

    private void walks(Pathfinder.Plan path) {
        assertNotNull(path);
        assertTrue(path.complete());
        assertFalse(path.isEmpty());
        assertFalse(ForestTravel.canopyWork(path, sight));
        assertTrue(path.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
    }

    @Test void aShoulderCollisionUnderLeavesIsNotEvidenceOfAnObstructedStep() {
        for (int i = 0; i <= 3; i++) tread(START.east(i), Blocks.GRASS_BLOCK);
        see(START.up(2), Blocks.SPRUCE_LEAVES);
        see(START.south(), Blocks.SPRUCE_LOG);
        see(START.south().up(), Blocks.SPRUCE_LOG);
        assertFalse(ForestTravel.obstructed(sight, START, START.east()));
        assertTrue(ForestTravel.obstructed(sight, START, START.south()));
        walks(through());
        assertNull(ForestTravel.through(paths, sight, null, START, Math.PI / 2, course, 18));
    }

    @Test void takeTheGroundLaneBeforeCuttingHeadroomForTheSameRise() {
        tread(START, Blocks.GRASS_BLOCK);
        tread(START.east().up(), Blocks.DIRT);
        tread(START.east(2).up(), Blocks.GRASS_BLOCK);
        see(START.up(2), Blocks.SPRUCE_LEAVES);
        assertTrue(ForestTravel.obstructed(sight, START, START.east()));
        var needed = through();
        assertNotNull(needed);
        assertEquals(Pathfinder.MoveKind.STEP_UP, needed.steps().getFirst().kind());
        assertEquals(List.of(START.up(2)), needed.steps().getFirst().toBreak());
        for (int i = 0; i <= 2; i++) tread(START.north().east(i), Blocks.GRASS_BLOCK);
        var flank = through();
        walks(flank);
        assertEquals(START.north(), flank.steps().getFirst().to());
        see(START.north(), Blocks.LAVA);
        see(START.east().up(), Blocks.LAVA);
        assertNull(through());
    }

    @Test void doNotClearAFaceForAnUnknownLandingOrAnUnclimbableTrunk() {
        tread(START, Blocks.GRASS_BLOCK);
        see(START.up(2), Blocks.OAK_LEAVES);
        tread(START.east().up(), Blocks.DIRT);
        assertNull(through());
        tread(START.east(2).up(), Blocks.DIRT);
        see(START.east(), Blocks.OAK_LOG);
        see(START.east().up(), Blocks.OAK_LOG);
        assertNull(through());
    }

    @Test void aDetourCannotJustClimbAndCutThroughATreeAboveADryLane() {
        for (int x = 0; x <= 5; x++) {
            tread(START.east(x), Blocks.GRASS_BLOCK);
            tread(START.east(x).south(), Blocks.DIRT);
        }
        see(START.east(), Blocks.OAK_LEAVES);
        see(START.east(2), Blocks.OAK_LEAVES);
        var goal = Pathfinder.Goal.nearXZ(START.getX() + 5, START.getZ(), 0);
        walks(ForestTravel.approach(paths, sight, null, START, goal, Pathfinder.Options.travel(0, true)));
    }

    @Test void aScaffoldNeedsARealExitNotJustLeavesOrAnUnfinishedApproach() {
        tread(START, Blocks.DIRT);
        see(START.east(), Blocks.STONE);
        var ledge = START.east().up(2);
        for (int i = 0; i < 4; i++) tread(ledge.east(i), Blocks.STONE);
        var goal = Pathfinder.Goal.near(ledge.east(2), 0);
        var opts = Pathfinder.Options.travel(1, true);
        var necessary = ForestTravel.approach(paths, sight, null, START, goal, opts);
        assertTrue(necessary.complete());
        assertEquals(1, necessary.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        see(START.east(), Blocks.AIR);
        see(ledge.down(), Blocks.SPRUCE_LEAVES);
        assertTrue(paths.search(sight, null, START, goal, opts).steps().stream().anyMatch(s -> !s.toPlace().isEmpty()));
        var tree = ForestTravel.approach(paths, sight, null, START, goal, opts);
        assertTrue(tree.steps().stream().allMatch(s -> s.toPlace().isEmpty()));
        see(ledge.down(), Blocks.STONE);
        var unknown = ForestTravel.approach(paths, sight, null, START, Pathfinder.Goal.near(ledge.east(12), 0), opts);
        assertFalse(unknown.complete());
        assertTrue(unknown.steps().stream().allMatch(s -> s.toPlace().isEmpty()));
    }

    @Test void reachingGravelUsesDryShoreAndKeepsTheReplacementPick() {
        var stock = new SimpleInventory(41);
        stock.setStack(0, new ItemStack(Items.COBBLESTONE, 5));
        for (int i = 0; i <= 12; i++) {
            tread(START.east(i), Blocks.GRASS_BLOCK);
            tread(START.east(i).south(), Blocks.GRASS_BLOCK);
        }
        for (int i = 3; i < 7; i++) see(START.east(i).down(), Blocks.WATER);
        var gravel = START.east(12).down();
        see(gravel, Blocks.GRAVEL);
        var allowance = SurfaceCrossing.supply(stock, false).equipped();
        assertEquals(2, allowance);
        var goal = Pathfinder.Goal.interactReach(gravel, 3.3);
        var walk = ForestTravel.approach(paths, sight, null, START, goal, Pathfinder.Options.travel(allowance, true));
        walks(walk);
        assertTrue(walk.steps().stream().anyMatch(s -> s.to().getZ() == START.getZ() + 1));
    }

    @Test void aQueuedFurnaceProtectsTheNewHaulEvenWhenAppendedAfterPlanning() {
        var pack = new SimpleInventory(41);
        pack.setStack(0, new ItemStack(Items.DIRT, 2));
        pack.setStack(1, new ItemStack(Items.COBBLESTONE, 8));
        var queue = new java.util.ArrayDeque<TaskRunner.Task>();
        var route = new RouteExecutor(null, null, sight);
        route.setSurfacePlan(new Pathfinder.Plan(List.of(), true, START, true), false, queue);
        assertEquals(7, route.crossingSupply(pack).equipped());
        var furnace = new TaskRunner.Task("f", TaskRunner.TaskKind.CRAFT, "furnace", 1, null, true, "model");
        queue.add(furnace);
        assertEquals(2, route.crossingSupply(pack).equipped());
        pack.setStack(0, ItemStack.EMPTY);
        assertEquals(-1, route.crossingSupply(pack).slot());
        pack.setStack(11, new ItemStack(Items.COBBLED_DEEPSLATE, 4));
        queue.add(furnace);
        assertEquals(4, route.crossingSupply(pack).equipped(), "duplicate stock goals do not double-charge");
        queue.add(new TaskRunner.Task("a", TaskRunner.TaskKind.CRAFT, "stone_axe", 1, null, true, "model"));
        assertEquals(1, route.crossingSupply(pack).equipped());
        pack.setStack(12, new ItemStack(Items.FURNACE));
        assertEquals(8, route.crossingSupply(pack).equipped(), "the furnace is already carried");
        assertEquals(8, SurfaceCrossing.supply(pack, true, queue).equipped());
        route.clear();
        assertNull(route.crossingSupply(pack));
    }
}
