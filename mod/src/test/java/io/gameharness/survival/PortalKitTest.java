package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.TaskRunner.Task;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PortalKitTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final PlayerInventory pack = new PlayerInventory(null);
    private final PlayerScreenHandler screen = new PlayerScreenHandler(pack, false, null);
    private final BlockPos feet = new BlockPos(-5, -54, 18);
    private final Perception sight = new Perception(null, false);
    private final ShoreSite site = new ShoreSite(feet.add(-2,-1,-1), Direction.EAST, Direction.SOUTH);
    private final PortalCaster.CellProbe probe = PortalCaster.observedProbe(sight);
    private final PortalCaster portal = new PortalCaster(null, null, sight, new Pathfinder(),
        new RouteExecutor(null, null, null), null);

    private void pick(int slot, int uses) {
        var tool = new ItemStack(Items.STONE_PICKAXE);
        tool.setDamage(tool.getMaxDamage() - uses);
        pack.setStack(slot, tool);
    }

    private void flat(int uses, int materials) {
        for (int x = -6; x <= 6; x++) for (int z = -6; z <= 6; z++)
            for (int y = -3; y <= 5; y++)
                sight.recordObserved(feet.add(x,y,z), (y < 0 ? Blocks.STONE : Blocks.AIR).getDefaultState(), false);
        for (int z = -5; z < 5; z++) sight.recordObserved(feet.add(5,-1,z), Blocks.LAVA.getDefaultState(), false);
        pack.setStack(0, new ItemStack(Items.WATER_BUCKET));
        pack.setStack(1, new ItemStack(Items.FLINT_AND_STEEL));
        pack.setStack(2, new ItemStack(Items.COBBLED_DEEPSLATE, materials));
        pack.setStack(3, new ItemStack(Items.STICK, 2));
        pack.setStack(4, new ItemStack(Items.CRAFTING_TABLE));
        pick(5, uses);
    }

    private PortalSurvey current() {
        return portal.survey(feet, false, PortalSurvey.Stock.carried(pack));
    }

    private PortalKit plan(PortalSurvey survey) {
        return PortalKit.next(survey, pack, () ->
            CraftCapacity.plan(pack, screen, GuiHands.RecipeId.STONE_PICKAXE, 1, false).blocker() == null,
            () -> true);
    }

    @Test void fourUsesDoNotSettleACompleteSearchWithoutARealReplacement() {
        flat(4, 16);
        var before = current();
        assertTrue(before.quote().validSite(), before.quote().reason());
        assertTrue(before.quote().needPick());
        assertFalse(PortalOptions.startable(before.quote()));
        assertEquals(6, before.repair().cuts());
        var next = plan(before);
        assertEquals(new PortalKit(CRAFT, "stone_pickaxe", 2, null), next);
        assertFalse(PortalOptions.startable(current().quote()), "a craft request is not a pickup");
        assertNull(PortalKit.next(before, pack, () -> false, () -> true), "craft on cooldown");
        pack.removeStack(3);
        assertNull(plan(current()), "no handle");
        pick(6, 131);
        pack.getStack(2).decrement(3);
        var after = current();
        assertEquals(PortalKit.CAST, plan(after));
        assertTrue(after.quote().ready());
        portal.start(feet, false, PortalSurvey.Stock.carried(pack));
        assertEquals(PortalCaster.Stage.SCAN_SITE, portal.stage());
    }

    @Test void replacementDebitsItsStoneBeforePricingQuarryAndRequiresActualPickup() {
        flat(4, 9);
        assertEquals(CRAFT, plan(current()).kind());
        pack.removeStack(3);
        pack.getStack(2).decrement(3);
        pick(6, 131);
        var quote = current();
        assertEquals(3, quote.quote().missingSupports());
        assertEquals(new PortalKit(MINE_STONE, "stone", 9, quote.work()), plan(quote));
        assertNull(PortalKit.next(quote, pack, () -> true, () -> false), "no safe quarry or quarry on cooldown");
        pack.setStack(7, new ItemStack(Items.COBBLESTONE, 2));
        pick(6, 129);
        assertEquals(new PortalKit(MINE_STONE, "stone", 9, quote.work()), plan(current()));
        pack.getStack(7).increment(1);
        pick(6, 128);
        assertEquals(PortalKit.CAST, plan(current()));
    }

    @Test void cannotBorrowTheLastMoldCutsForTheQuarry() {
        flat(6, 8);
        var before = current();
        assertFalse(before.quote().needPick());
        assertTrue(before.quote().missingSupports() > 0);
        assertEquals(CRAFT, plan(before).kind());
        pick(5, 7);
        assertEquals(MINE_STONE, plan(current()).kind());
    }

    @Test void otherBlockersCannotStartAnEndlessRepair() {
        flat(4, 16);
        pack.removeStack(0);
        assertNull(plan(current()));
        pack.setStack(0, new ItemStack(Items.WATER_BUCKET));
        pack.removeStack(1);
        assertNull(plan(current()));
        pack.setStack(1, new ItemStack(Items.FLINT_AND_STEEL));
        var basin = PortalWorksite.basin(probe, site, null);
        assertNotNull(basin);
        sight.recordObserved(site.a0(), Blocks.DIAMOND_ORE.getDefaultState(), false);
        var quote = PortalSurvey.price(basin, PortalSurvey.Stock.carried(pack),
            PortalSupply.from(basin, probe, sight.observedLava(), Set.of(), Set.of()),
            PortalCaster.ScanReport.EMPTY, PortalSurvey.Progress.NEW, null, 0,
            probe, PortalCaster.Stage.SCAN_SITE, Set.of());
        assertTrue(quote.quote().validSite());
        assertTrue(quote.quote().needPick());
        assertNull(plan(quote), "a new stone pick cannot pay for diamond ore");
    }

    @Test void onlyPlayerOnlyLavaTravelCanYieldToLocalConstruction() {
        var search = new Task("cave", EXPLORE_CAVE, "lava", -54, null, true, "local");
        var relocation = TaskRunner.localSearch(search, sight, feet, Set.of(), p -> false, true);
        assertTrue(PortalKit.searching(search, false, "nether_portal"));
        assertTrue(PortalKit.searching(relocation, false, "nether_portal"));
        assertFalse(PortalKit.searching(relocation, true, "nether_portal"));
        assertFalse(PortalKit.searching(search, false, "diamond"));
        for (String source : java.util.List.of("model", "field"))
            assertFalse(PortalKit.searching(new Task("other", EXPLORE_CAVE, "lava", -54, null, true, source),
                false, "nether_portal"));
        var ore = new Task("ore", EXPLORE_CAVE, "diamond", -54, null, true, "local");
        assertFalse(PortalKit.searching(TaskRunner.localSearch(ore, sight, feet, Set.of(), p -> false, true),
            false, "nether_portal"));
    }

    private TaskRunner runner(String goal) {
        var gui = new GuiHands(null);
        return new TaskRunner(null, null, sight, new Pathfinder(), new RouteExecutor(null, null, null), gui,
            new SurvivalReflexes(null, null, null, gui, null), null, null, portal, goal);
    }

    @Test void onlyTheDispatchedRepairOwnsTheBankAndLocalTaskCounts() {
        flat(4, 9);
        var actor = runner("nether_portal");
        var first = actor.portalTask(plan(current()));
        assertEquals(CRAFT, first.kind());
        assertEquals(2, first.count());
        assertEquals("local", first.source());
        assertNull(actor.portalQuarryFor(first));
        pack.removeStack(3);
        pack.getStack(2).decrement(3);
        pick(6, 131);
        var mine = actor.portalTask(plan(current()));
        assertEquals(MINE_STONE, mine.kind());
        assertEquals(9, mine.count());
        var bank = actor.portalQuarryFor(mine);
        assertNotNull(bank);
        assertFalse(PortalKit.outside(bank, bank.dock().down()));
        assertFalse(PortalKit.outside(bank, bank.site().a2().down(2)));
        assertTrue(PortalKit.outside(bank, bank.site().a0().offset(bank.site().backAlong(), 3)));
        var independent = new Task("other", MINE_STONE, "stone", 9, null, true, "model");
        assertNull(actor.portalQuarryFor(independent));
        actor.setModelControlled(true);
        assertNull(actor.portalQuarryFor(mine));
        assertNull(actor.portalTask(plan(current())));
        assertNull(runner("custom").portalTask(plan(current())));
        pack.getStack(2).increment(3);
        actor.setModelControlled(false);
        var cast = actor.portalTask(plan(current()));
        assertEquals(CAST_PORTAL, cast.kind());
        assertEquals("shore", cast.target());
    }

    @Test void craftingCannotAssumeThatTheThreeSpentSupportsWillBeReplaced() {
        flat(4, 9);
        assertNull(PortalKit.next(current(), pack, () -> true, () -> false));
        pack.getStack(2).increment(3);
        assertEquals(CRAFT, PortalKit.next(current(), pack, () -> true, () -> false).kind());
    }

    @Test void inspectionAndResupplyDoNotClaimAFundedPoolOrTheRequestedTravelDistance()
            throws ReflectiveOperationException {
        flat(4, 16);
        TaskRunner actor = runner("nether_portal");
        var search = new Task("cave", EXPLORE_CAVE, "lava", -54, null, true, "local");
        var incoming = TaskRunner.class.getDeclaredField("active");
        incoming.setAccessible(true);
        incoming.set(actor, search);
        actor.localPortalArrival(plan(current()), false, 50);
        assertEquals("replaced", actor.recentReceipts().getLast().outcome());
        assertNotEquals("pool_found", actor.surfaceSurvey().phase());

        incoming.set(actor, search);
        actor.localPortalArrival(PortalKit.CAST, false, 75);
        assertNotEquals("pool_found", actor.surfaceSurvey().phase());
        assertEquals("replaced", actor.recentReceipts().getLast().outcome());

        pick(6, 131);
        var relocation = TaskRunner.localSearch(search, sight, feet, Set.of(), p -> false, true);
        incoming.set(actor, relocation);
        actor.localPortalArrival(plan(current()), true, 100);
        assertEquals("pool_found", actor.surfaceSurvey().phase());
        assertEquals("replaced", actor.recentReceipts().getLast().outcome());
        assertEquals(0, actor.surfaceSurvey().netBlocks());

        incoming.set(actor, search);
        actor.localPortalArrival(plan(current()), true, 125);
        assertEquals("completed", actor.recentReceipts().getLast().outcome());
        assertEquals(0, actor.surfaceSurvey().netBlocks());
    }
}
