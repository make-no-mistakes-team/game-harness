package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class SurfaceSpendTest {
    private static final BlockPos START = new BlockPos(-12, 72, 12);
    private final Perception sight = new Perception(null, false);
    private final TerrainPassage passage = new TerrainPassage();
    private final SurfaceCourse course = new SurfaceCourse();
    private final Pathfinder paths = new Pathfinder();
    private final SimpleInventory pack = new SimpleInventory(41);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void tread(BlockPos at) {
        see(at.down(), Blocks.GRASS_BLOCK);
        see(at, Blocks.AIR);
        see(at.up(), Blocks.AIR);
        see(at.up(2), Blocks.AIR);
    }

    private BlockPos crossing(int span, Block below) {
        tread(START);
        for (int i = 1; i <= span; i++) {
            var p = START.east(i);
            see(p.down(), below);
            see(p, Blocks.AIR);
            see(p.up(), Blocks.AIR);
        }
        var end = START.east(span + 1);
        tread(end);
        return end;
    }

    private Pathfinder.Plan route(BlockPos to) {
        return paths.search(sight, null, START, Pathfinder.Goal.near(to, 0), Pathfinder.Options.passage(32));
    }

    @Test void theFarBankCanRevealAOneStepDescentBeforeTheWholeLowerFloorIsVisible() {
        var end = START.east(15).down();
        tread(START);
        for (int n = 1; n <= 6; n++) for (int y = -1; y <= 1; y++) see(START.east(n).up(y), Blocks.AIR);
        for (int n = 7; n <= 16; n++) tread(START.east(n).down());
        var deck = route(end);
        assertEquals(6, deck.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        var step = deck.steps().getFirst();
        var checks = new ArrayList<BlockPos>();
        var next = passage.coveredLanding(sight, START, end, step, course, 1, p -> {
            checks.add(p);
            return p.equals(START.east().down(2)) ? Blocks.GRASS_BLOCK.getDefaultState() : sight.getObserved(p);
        });
        assertNotNull(next);
        assertEquals(Pathfinder.MoveKind.DROP, next.kind());
        assertEquals(START.east().down(), next.to());
        assertEquals(List.of(next.to(), next.to().up(), next.to().down()), checks);
        assertNull(sight.getObserved(next.to().down()));
    }

    @Test void aSingleVisibleRoofCellIsNotAReasonToStageABridge() {
        var landing = crossing(8, Blocks.AIR);
        pack.setStack(11, new ItemStack(Items.DIRT, 14));
        for (int i = 1; i <= 8; i++) see(START.east(i).down(2), Blocks.AIR);
        assertEquals(0, TaskRunner.passageDeficit(paths, sight, null, START, landing, false, 0, pack, false, 0));
        tread(landing.east());
        assertEquals(8, TaskRunner.passageDeficit(paths, sight, null, START, landing, false, 0, pack, false, 0));
        see(landing.east().down(), Blocks.MAGMA_BLOCK);
        assertFalse(SurfaceCrossing.fundedRoute(route(landing), sight));
    }

    @Test void leaveAReplacementToolWhenStagingFreshlyMinedStone() {
        var bank = crossing(8, Blocks.AIR);
        tread(bank.east());
        for (int i = 1; i <= 8; i++) see(START.east(i).down(2), Blocks.AIR);
        pack.setStack(0, new ItemStack(Items.DIRT, 2));
        pack.setStack(11, new ItemStack(Items.COBBLESTONE, 8));
        assertEquals(0, TaskRunner.passageDeficit(paths, sight, null, START, bank, false, 2, pack, false, 0));
        assertEquals(new SurfaceCrossing.Supply(2, 5, 0), SurfaceCrossing.supply(pack, false));
        assertEquals(new SurfaceCrossing.Supply(2, 8, 0), SurfaceCrossing.supply(pack, true));
        pack.setStack(11, ItemStack.EMPTY);
        pack.setStack(1, new ItemStack(Items.COBBLESTONE, 8));
        assertEquals(7, SurfaceCrossing.supply(pack, false).equipped());
        assertEquals(10, SurfaceCrossing.supply(pack, true).equipped());
        pack.setStack(12, new ItemStack(Items.COBBLED_DEEPSLATE, 3));
        assertEquals(10, SurfaceCrossing.supply(pack, false).equipped());
    }

    @Test void aHiddenFloorDoesNotPayForALongElevatedDeck() {
        var site = crossing(10, Blocks.AIR);
        tread(site.east());
        assertFalse(SurfaceCrossing.fundedRoute(route(site), sight));
    }

    @Test void protectedStoneIsNotThePlacementSlotWhenAnotherMaterialIsAvailable() {
        pack.setStack(0, new ItemStack(Items.COBBLESTONE, 2));
        pack.setStack(2, new ItemStack(Items.BLACKSTONE));
        pack.setStack(4, new ItemStack(Items.OAK_PLANKS, 8));
        assertEquals(new SurfaceCrossing.Supply(8, 0, 4), SurfaceCrossing.supply(pack, false));
        assertEquals(2, SurfaceCrossing.supply(pack, true).slot());
        pack.setStack(4, ItemStack.EMPTY);
        assertEquals(-1, SurfaceCrossing.supply(pack, false).slot());
    }

    @Test void aBorrowedTimerCannotDriveAnUnrelatedBridgeOrAnIdenticalNewPlan() {
        var goal = crossing(6, Blocks.WATER);
        for (int x = 1; x <= 3; x++) tread(START.east(x));
        var deck = route(goal);
        var build = deck.steps().stream().filter(s -> !s.toPlace().isEmpty()).findFirst().orElseThrow();
        var approach = SurfaceCrossing.walkToBank(deck, build, p -> TaskRunner.terrainCell(sight.getObserved(p)));
        assertNotNull(approach);
        assertEquals(START.east(3), approach.bestNode());
        assertTrue(SurfaceCrossing.ownsDetour(approach, approach));
        assertFalse(SurfaceCrossing.ownsDetour(approach, deck));
        assertFalse(SurfaceCrossing.ownsDetour(deck, deck));
        assertFalse(SurfaceCrossing.ownsDetour(approach, new Pathfinder.Plan(
            approach.steps(), true, approach.bestNode(), true)));
        var executor = new RouteExecutor(null, null, sight);
        executor.setSurfacePlan(deck, false);
        assertEquals(build, executor.approachingBuild(START.east(3)), "lookahead skipped the earlier strides");
        assertNull(executor.approachingBuild(START.east(3)), "don't repeat the probe");
    }

    @Test void useTheSwimmerAtTheWaterlineAndRecheckTheRunout() {
        var bank = crossing(5, Blocks.WATER);
        tread(bank.east());
        var path = route(bank);
        var step = path.steps().getFirst();
        var dry = new ChannelSwim.Condition(20, 20, 300, false, false);
        var hurt = new ChannelSwim.Condition(20, 20, 300, false, true);
        var shore = new ShoreExit();
        ShoreExit.Probe probe = pos -> TaskRunner.terrainCell(sight.getObserved(pos));
        assertFalse(SurfaceCrossing.swim(course, shore, START, bank, step, hurt, probe, 1));
        assertFalse(SurfaceCrossing.swim(course, shore, START, bank, step, dry,
            p -> p.equals(bank.east().down()) ? ShoreExit.Cell.BLOCKED : probe.at(p), 2));
        assertTrue(SurfaceCrossing.swim(course, shore, START, bank, step, dry, probe, 3));
        assertEquals(bank, course.swimBank());
        see(bank.east().down(), Blocks.LAVA);
        assertNull(course.swimTarget(net.minecraft.util.math.Vec3d.ofBottomCenter(START), true, 4, probe));
        assertFalse(course.swimming());
    }
}
