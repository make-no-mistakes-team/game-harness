package io.gameharness.survival;

import static io.gameharness.survival.CaveProspect.Action.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class OreAccessTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos home = new BlockPos(-12, 72, -3);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();
    private final MiningFace.Pursuit pursuit = new MiningFace.Pursuit();
    private final OreAccess access = new OreAccess();

    private void seen(BlockPos at, Block block) {
        sight.recordObserved(at, block.getDefaultState(), false);
    }

    private void tread(BlockPos at) {
        seen(at.down(), Blocks.STONE);
        for (int h = 0; h <= 2; ++h) seen(at.up(h), Blocks.AIR);
    }

    private void ore(BlockPos at) {
        seen(at, Blocks.IRON_ORE);
        seen(at.down(), Blocks.STONE);
        seen(at.up(), Blocks.AIR);
    }

    private void gap(int width) {
        tread(home);
        for (int i = 1; i <= width; i++)
            for (int h = -1; h <= 2; ++h) seen(home.east(i).up(h), Blocks.AIR);
    }

    private BlockPos raisedBank(int width) {
        gap(width);
        var bank = home.east(width + 1);
        for (int i = 0; i <= 8; ++i) tread(bank.east(i).up(i));
        var target = bank.east(9).up(9);
        ore(target);
        return target;
    }

    private Pathfinder.Plan quote(BlockPos target, int blocks) {
        return access.start(paths, sight, null, home, target, blocks, pursuit, p -> true);
    }

    @Test void theEndOfACanopyBridgeIsNotAStanceForTheOutcropBeyondIt() {
        gap(19);
        var tree = home.east(20);
        tread(tree);
        seen(tree.down(), Blocks.OAK_LEAVES);
        var target = tree.east(18).up(11);
        ore(target);
        tread(target.west().down());
        pursuit.advance(target, home, 0, 1);
        assertTrue(pursuit.retry(2));
        // The intermediate distance goal alone can spend nineteen blocks
        // to reach the tree without any continuation toward the ore.
        var bank = paths.search(sight, null, home, pursuit.nearerBank(home, target, p -> true),
            Pathfinder.Options.passage(20));
        assertTrue(bank.complete());
        assertEquals(tree, bank.bestNode());
        assertFalse(MiningFace.pickupReach(target, sight, tree.getX(), tree.getY(), tree.getZ()));
        var actual = pursuit.approach(home, target, sight, p -> true, 20, false, false);
        assertTrue(paths.search(sight, null, home, actual.goal(), actual.options()).isEmpty());
        assertNull(quote(target, 20));
        assertFalse(access.offered(paths, sight, null, home, target, 20, 4, p -> true));
    }

    @Test void aRealMountainPathCanClimbThirtyLevelsAndWalkBackWithoutBuilding() {
        for (int i = 0; i <= 30; ++i) tread(home.east(i).up(i));
        var target = home.east(31).up(31);
        ore(target);
        assertTrue(OreAccess.remote(home, target));
        var plan = quote(target, 0);
        assertNotNull(plan);
        assertEquals(target.west().down(), plan.bestNode());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        var back = paths.search(sight, null, plan.bestNode(), Pathfinder.Goal.near(home, 0),
            Pathfinder.Options.travel(0, false));
        assertTrue(back.complete());
        for (int i = 0; i < 480; ++i) assertTrue(access.keep(sight, target, 0, p -> true));
        for (int i = 0; i < 600; ++i) access.keep(sight, target, 0, p -> true);
        assertFalse(access.keep(sight, target, 0, p -> true));
        assertNull(quote(target, 0), "replanning from the same shelf cannot renew the work allowance");
    }

    @Test void aPaidCrossingNeedsTheWholeSlopeAndAUsableDropAtTheEnd() {
        var target = raisedBank(2);
        assertNull(quote(target, 1));
        var path = quote(target, 2);
        assertNotNull(path);
        assertEquals(2, path.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        assertTrue(access.keep(sight, target, 2, p -> true));
        assertFalse(access.keep(sight, target, 1, p -> true));
        seen(home.east().down(), Blocks.DIRT);
        assertTrue(access.keep(sight, target, 1, p -> true), "the first paid tread already exists");
        seen(target.down(), Blocks.AIR);
        assertFalse(access.keep(sight, target, 1, p -> true));
        seen(target.down(), Blocks.STONE);
        seen(target, Blocks.AIR);
        assertFalse(access.keep(sight, target, 1, p -> true), "the face is gone");
        ore(target);
        seen(home.east(3), Blocks.LAVA);
        assertFalse(access.keep(sight, target, 1, p -> true), "the far bank has changed");
    }

    @Test void accessCannotConsumeTheLastHarvestUseOrRelyOnAnOffhandTool() {
        var pack = new SimpleInventory(41);
        var pick = new ItemStack(Items.STONE_PICKAXE);
        pick.setDamage(pick.getMaxDamage() - 1);
        pack.setStack(0, pick);
        pack.setStack(40, new ItemStack(Items.IRON_PICKAXE));
        var target = home.east(2);
        ore(target);
        var cut = home.east().up();
        seen(cut, Blocks.STONE);
        var step = new Pathfinder.Step(home, home.east(), Pathfinder.MoveKind.DIG_WALK,
            List.of(cut), List.of(), 20);
        var plan = new Pathfinder.Plan(List.of(step), true, step.to(), true);
        assertFalse(OreAccess.equipped(pack, sight, target, plan));
        seen(cut, Blocks.AIR);
        assertTrue(OreAccess.equipped(pack, sight, target, plan));
        seen(cut, Blocks.STONE);
        pack.setStack(15, pack.removeStack(40));
        assertTrue(OreAccess.equipped(pack, sight, target, plan));
    }

    @Test void theLastToolStoneAndPlanksCannotPayForAnOptionalOreRoute() {
        var pack = new SimpleInventory(36);
        pack.setStack(0, new ItemStack(Items.COBBLESTONE, 3));
        pack.setStack(1, new ItemStack(Items.BIRCH_PLANKS, 12));
        pack.setStack(2, new ItemStack(Items.DIRT, 2));
        pack.setStack(15, new ItemStack(Items.GRANITE, 64));
        assertEquals(0, OreAccess.stock(pack));
        pack.setStack(2, new ItemStack(Items.DIRT, 5));
        assertEquals(3, OreAccess.stock(pack));
        pack.setStack(2, new ItemStack(Items.DIRT, 17));
        assertEquals(4, OreAccess.stock(pack));
        var target = raisedBank(5);
        assertNull(quote(target, 64));
    }

    @Test void aOneWayDropBeforeTheAscentCannotPriceTheTrip() {
        tread(home);
        seen(home.east(), Blocks.AIR);
        seen(home.east().up(), Blocks.AIR);
        for (int i = 0; i <= 14; ++i) tread(home.east(i + 1).up(i - 2));
        var target = home.east(16).up(13);
        ore(target);
        var old = paths.search(sight, null, home, pursuit.oreStance(target, sight, p -> true),
            Pathfinder.Options.travel(0, false));
        assertTrue(old.complete());
        assertNull(quote(target, 0));
    }

    @Test void aHighSightingGetsOneDryChangeOfAngleAndAReturnInsteadOfAThirtyBlockClimb() {
        var target = home.east(39).up(43);
        ore(target);
        for (int i = 0; i <= 30; ++i) tread(home.east(i).up(i));
        var deposits = new OreDeposits(sight, home.toCenterPos(), true, p -> false);
        assertEquals(target, deposits.prospect(Perception.OreKind.IRON, false, Set.of(), p -> true));
        assertNull(deposits.prospect(Perception.OreKind.IRON, false, Set.of(),
            p -> access.offered(paths, sight, null, home, p, 20, 1, q -> true)));
        var caves = new CaveExplorer();
        var search = caves.prospect;
        search.observe(sight, home, Perception.OreKind.IRON, -90);
        search.reconsiderOre(sight, home, Set.of(), p -> false);
        assertEquals(LOOK, search.next(paths, sight, null, caves, home, 16, 1, p -> false, p -> true));
        for (int t = 0; t < 6; ++t) search.looked(true);
        assertEquals(WALK, search.next(paths, sight, null, caves, home, 16, 7, p -> false, p -> true));
        assertTrue(search.plan().steps().size() <= 6);
        assertTrue(search.plan().steps().stream().allMatch(s -> s.toPlace().isEmpty() && s.toBreak().isEmpty()));
        var perch = search.plan().bestNode();
        search.settled(perch, RouteExecutor.Status.COMPLETE);
        assertEquals(LOOK, search.next(paths, sight, null, caves, perch, 16, 100, p -> false, p -> true));
        for (int t = 0; t < 6; ++t) search.looked(true);
        assertEquals(WALK, search.next(paths, sight, null, caves, perch, 16, 106, p -> false, p -> true));
        assertEquals(home, search.plan().bestNode());
    }

    @Test void aDistantFaceCannotStealAnExistingEntranceFromTheCaveSurvey() {
        var caves = new CaveExplorer();
        var search = caves.prospect;
        for (int i = 0; i <= 8; ++i) tread(home.north(i));
        var mouth = home.north(8);
        sight.recordCaveFace(Blocks.STONE.getDefaultState(), mouth, home, home.toCenterPos(), 2, 0, 1);
        search.observe(sight, home, Perception.OreKind.IRON, 180);
        assertEquals(WALK, search.next(paths, sight, null, caves, home, 16, 2, p -> false, p -> true));
        var path = search.plan();
        ore(home.east(30).up(26));
        search.reconsiderOre(sight, home, Set.of(), p -> false);
        assertEquals(mouth, search.lead().face());
        assertSame(path, search.plan());
    }

    @Test void aReplacementReleasesTheApproachAndRetainsOnlyTheCurrentPaidStep() {
        var target = home.east(30).up(16);
        for (int t = 0; t <= 20; t++) {
            assertTrue(pursuit.advance(target, home.east(t), 0, t));
            assertTrue(pursuit.committed(t, false));
            assertFalse(pursuit.committed(t, true));
        }
        var run = new RouteExecutor(null, null, sight);
        var a = new Pathfinder.Step(home, home.west(), Pathfinder.MoveKind.BRIDGE, List.of(),
            List.of(home.west().down()), 19);
        var b = new Pathfinder.Step(home.west(), home.west(2), Pathfinder.MoveKind.BRIDGE, List.of(),
            List.of(home.west(2).down()), 19);
        run.setPlan(new Pathfinder.Plan(List.of(a, b), true, b.to(), true));
        run.endAtCurrentStep();
        assertEquals(List.of(a), run.currentPlan().steps());
        assertEquals(a.to(), run.currentPlan().bestNode());
        assertEquals(1, run.remainingPlacements());
        var drops = new OreRecovery();
        drops.beginCut(MiningFace.Kind.IRON, new SimpleInventory(36));
        drops.confirm(MiningFace.Kind.IRON, target, 21);
        assertTrue(drops.committed(22));
    }
}
