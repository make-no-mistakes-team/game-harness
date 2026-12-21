package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PortalMaterialsTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final Perception sight = new Perception(null, false);
    private final PortalCaster.CellProbe probe = PortalCaster.observedProbe(sight);
    private final ShoreSite site = new ShoreSite(BlockPos.ORIGIN, Direction.EAST, Direction.SOUTH);
    private final ShoreWaterfall fall = new ShoreWaterfall(site);
    private final SimpleInventory pack = new SimpleInventory(41);

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void flat(Block block) {
        for (int x = -6; x <= 6; x++) for (int z = -6; z <= 6; z++) {
            for (int y = -2; y <= 5; y++) see(new BlockPos(x, y, z), y <= 0 ? block : Blocks.AIR);
        }
        pack.setStack(0, new ItemStack(Items.WATER_BUCKET));
        pack.setStack(1, new ItemStack(Items.FLINT_AND_STEEL));
        pack.setStack(2, new ItemStack(Items.COBBLESTONE, 16));
        pack.setStack(3, new ItemStack(Items.OBSIDIAN, 10));
        for (int i = 9; i < 19; i++) pack.setStack(i, new ItemStack(Items.LAVA_BUCKET));
    }

    private void pick(int slot, Item item, int uses) {
        var tool = new ItemStack(item);
        tool.setDamage(tool.getMaxDamage() - uses);
        pack.setStack(slot, tool);
    }

    private PortalCaster.Quote quote(PortalWorksite work, Stage stage, Set<BlockPos> paid) {
        return PortalSurvey.price(work, PortalSurvey.Stock.carried(pack), PortalSupply.EMPTY,
            PortalCaster.ScanReport.EMPTY, new PortalSurvey.Progress(0, paid.size(), 0, false, false, true),
            null, 0, probe, stage, paid).quote();
    }

    @Test void sixStoneCutsIncludeBothMoldEndsAndOnlyUnfinishedCutsSurviveResume() {
        flat(Blocks.STONE);
        var work = PortalWorksite.basin(probe, site, null);
        assertNotNull(work);
        pick(4, Items.STONE_PICKAXE, 4);
        var insufficient = quote(work, Stage.SCAN_SITE, Set.of());
        assertFalse(insufficient.ready());
        assertTrue(insufficient.needPick());
        assertTrue(insufficient.reason().contains("6 uses"));
        pick(5, Items.STONE_PICKAXE, 2);
        assertTrue(quote(work, Stage.SCAN_SITE, Set.of()).ready());
        see(site.a1(), Blocks.WATER);
        see(site.a2(), Blocks.AIR);
        see(site.a1().down(), Blocks.OBSIDIAN);
        see(site.a2().down(), Blocks.OBSIDIAN);
        var threshold = Set.of(site.a1().down(), site.a2().down());
        pack.removeStack(4);
        assertTrue(quote(work, Stage.CAST_BASE, threshold).ready());
        pick(5, Items.STONE_PICKAXE, 1);
        assertFalse(quote(work, Stage.CAST_BASE, threshold).ready());
        see(site.a0(), Blocks.AIR);
        assertTrue(quote(work, Stage.POUR_MOLD_LEFT, threshold).ready());
    }

    @Test void freshFramePricesItsRecessAgainstTheObservedBlockAndUsableTool() {
        flat(Blocks.DEEPSLATE);
        var feet = site.a1().up().north(2);
        var frame = PortalSurvey.find(probe, Set.of(), feet, PortalSurvey.Stock.carried(pack), true,
            Set.of(), Set.of(), Set.of(), Set.of());
        assertTrue(frame.quote().validSite());
        assertTrue(frame.quote().needPick());
        assertFalse(frame.quote().ready());
        assertTrue(frame.quote().reason().contains("2 uses"));
        pick(4, Items.STONE_PICKAXE, 2);
        assertTrue(quote(frame.work(), Stage.PLACE_FRAME, Set.of()).ready());
        var first = frame.work().site().a1().down();
        see(first, Blocks.DIAMOND_ORE);
        assertFalse(quote(frame.work(), Stage.PLACE_FRAME, Set.of()).ready());
        pick(40, Items.IRON_PICKAXE, 8);
        assertFalse(quote(frame.work(), Stage.PLACE_FRAME, Set.of()).ready());
        pick(17, Items.IRON_PICKAXE, 1);
        assertTrue(quote(frame.work(), Stage.PLACE_FRAME, Set.of()).ready());
        see(first, Blocks.DIRT);
        see(frame.work().site().a2().down(), Blocks.DIRT);
        pack.removeStack(4);
        pack.removeStack(17);
        assertTrue(quote(frame.work(), Stage.PLACE_FRAME, Set.of()).ready());
    }

    @Test void fallingMaterialIsNeverCountedAsAStableGuide() {
        flat(Blocks.STONE);
        var upper = fall.rearCurb().up();
        see(fall.rearCurb(), Blocks.STONE);
        see(upper, Blocks.GRAVEL);
        var work = PortalWorksite.basin(probe, site, null);
        assertNotNull(work);
        assertTrue(work.clear().contains(upper));
        assertEquals(fall.supports().size() - 1, work.supports());
        assertTrue(probe.isSolid(upper));
        assertFalse(probe.isGuideSupport(upper));
        see(upper, Blocks.COBBLESTONE);
        assertEquals(work.supports() - 1, PortalWorksite.basin(probe, site, null).supports());
    }

    @Test void predictedBaffleIsNotAReceiptAndADisappearingBaffleIsRepricedAtThePaidSite() {
        flat(Blocks.STONE);
        var work = PortalWorksite.basin(probe, site, null);
        var placement = new PortalGuide.Placement();
        var p = fall.baffle();
        var cobble = Blocks.COBBLESTONE.getDefaultState();
        assertFalse(placement.confirmed(1, p, Items.COBBLESTONE, cobble, 4, 3));
        assertFalse(placement.confirmed(2, p, Items.COBBLESTONE, Blocks.AIR.getDefaultState(), 4, 4));
        assertFalse(placement.confirmed(3, p, Items.COBBLESTONE, cobble, 4, 4));
        assertFalse(placement.confirmed(4, p, Items.COBBLESTONE, cobble, 4, 3));
        assertFalse(placement.confirmed(5, p, Items.COBBLESTONE, cobble, 4, 3));
        assertTrue(placement.confirmed(6, p, Items.COBBLESTONE, cobble, 4, 3));
        var paid = Set.of(site.a0(), site.a3(), site.a1().down(), site.a2().down());
        for (var cell : paid) see(cell, Blocks.OBSIDIAN);
        for (var cell : site.interiorCells()) see(cell, Blocks.AIR);
        for (var cell : fall.supports()) see(cell, Blocks.COBBLESTONE);
        var job = new PortalProjects.Saved(work, Stage.CROSS_THRESHOLD, Set.copyOf(fall.supports()),
            Set.of(), Set.of(), paid, Set.of(), null, null, null, 4, false);
        pack.removeStack(2);
        assertNull(PortalGuide.missing(fall, job.stage(), sight::getObserved));
        assertTrue(fall.ready(sight::getObserved));
        for (var lost : List.of(Blocks.AIR, Blocks.GRAVEL, Blocks.OAK_SLAB)) {
            see(p, lost);
            assertEquals(p, PortalGuide.missing(fall, job.stage(), sight::getObserved));
            var assessment = PortalSurvey.price(work, PortalSurvey.Stock.carried(pack), PortalSupply.EMPTY,
                PortalCaster.ScanReport.EMPTY, job.progress(), null, 0, probe, job.stage(), job.poured());
            assertEquals(1, assessment.quote().missingSupports());
            assertFalse(assessment.quote().ready());
            assertFalse(fall.ready(sight::getObserved));
        }
        see(p, Blocks.COBBLESTONE);
        assertTrue(fall.ready(sight::getObserved));
        assertTrue(quote(work, job.stage(), paid).ready());
        assertEquals(4, job.paid());
        see(fall.arm(), Blocks.AIR);
        assertNull(PortalGuide.missing(fall, Stage.CROSS_THRESHOLD, sight::getObserved));
        assertEquals(fall.arm(), PortalGuide.missing(fall, Stage.CAST_WATERFALL, sight::getObserved));
        assertEquals(Stage.WATERFALL_SUPPORTS, PortalGuide.afterWater(fall, paid));
        assertEquals(1, quote(work, Stage.RECOVER_WATERFALL, paid).missingSupports());
        var complete = Set.copyOf(site.allFrameCells());
        assertEquals(Stage.DRAIN_INTERIOR, PortalGuide.afterWater(fall, complete));
        assertEquals(0, quote(work, Stage.RECOVER_WATERFALL, complete).missingSupports());
    }

    @Test void uncoveringAirAtAThresholdDoesNotSpendASecondPickUse() {
        flat(Blocks.STONE);
        var work = PortalWorksite.basin(probe, site, null);
        var job = new PortalProjects.Saved(work, Stage.MINE_TRENCH, Set.of(), Set.of(), Set.of(),
            Set.of(), Set.of(), site.waterTrench(), null, null, 0, false);
        see(site.a1(), Blocks.WATER);
        see(site.a2(), Blocks.AIR);
        pick(4, Items.STONE_PICKAXE, 3);
        assertFalse(quote(work, job.stage(), job.poured()).ready());
        see(site.a1().down(), Blocks.AIR);
        assertTrue(quote(work, job.stage(), job.poured()).ready());
        see(site.a1().down(), Blocks.STONE);
        assertFalse(quote(work, job.stage(), job.poured()).ready());
    }

    @Test void oneIronUseCannotFundTwoHardCutsDespiteEnoughTotalDurability() {
        flat(Blocks.STONE);
        var work = PortalWorksite.basin(probe, site, null);
        pick(4, Items.IRON_PICKAXE, 1);
        pick(5, Items.STONE_PICKAXE, 100);
        see(site.a0(), Blocks.DEEPSLATE_REDSTONE_ORE);
        see(site.a3(), Blocks.DEEPSLATE_REDSTONE_ORE);
        var shortfall = quote(work, Stage.CLEAR_BANK, Set.of());
        assertFalse(shortfall.ready());
        assertTrue(shortfall.reason().contains("deepslate_redstone_ore"));
        pick(22, Items.IRON_PICKAXE, 1);
        assertTrue(quote(work, Stage.CLEAR_BANK, Set.of()).ready());
    }

    @Test void restoringThePaidThresholdReentersGuideWorkBeforeCrossingOrFeedingWater() {
        flat(Blocks.DEEPSLATE);
        var work = PortalWorksite.basin(probe, site, null);
        var receipts = Set.of(site.a0(), site.a3(), site.a1().down(), site.a2().down());
        for (var p : receipts) see(p, Blocks.OBSIDIAN);
        for (var p : site.interiorCells()) see(p, Blocks.AIR);
        for (var phase : List.of(Stage.CROSS_THRESHOLD, Stage.FEED_WATERFALL, Stage.CAST_WATERFALL)) {
            for (var p : fall.supports()) see(p, Blocks.COBBLESTONE);
            var controller = new PortalCaster(null, null, sight, null, new RouteExecutor(null, null, null), null);
            var water = phase == Stage.CAST_WATERFALL ? fall.source() : null;
            controller.restore(new PortalProjects.Saved(work, phase, Set.copyOf(fall.supports()), Set.of(),
                Set.of(), receipts, Set.of(), water, null, null, 4, false));
            assertFalse(controller.recheckGuide(work.dock(), sight::getObserved));
            see(fall.baffle(), Blocks.AIR);
            assertFalse(controller.recheckGuide(work.dock().east(20), p -> fail("no remote reads")));
            assertTrue(controller.recheckGuide(work.dock(), sight::getObserved));
            assertEquals(water == null ? Stage.WATERFALL_SUPPORTS : Stage.RECOVER_WATERFALL, controller.stage());
            assertEquals(receipts, Set.copyOf(controller.castPouredCells()));
            assertEquals(4, controller.frameBlocks());
            assertFalse(controller.recheckGuide(work.dock(), sight::getObserved));
        }
    }
}
