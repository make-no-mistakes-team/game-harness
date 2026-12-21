package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.BARTER;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.mob.PiglinActivity;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PiglinBarterTest {
    private static final String WIRE = """
        {"v":2,"run":"current","planId":"trade","basisLife":2,"basisVisit":4,"basisTick":40,
         "basisDimension":"minecraft:the_nether","basisWorkIds":[],"replaceQueue":false,"goalComplete":false,
         "tasks":[{"kind":"barter","target":"piglin","count":64,"x":1,"y":42,"z":-3,"dependsOnPrevious":false}]}
        """;

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void onlyAnOrdinaryCalmUnoccupiedAdultIsACandidate() {
        assertTrue(PiglinBarter.available(EntityType.PIGLIN, false, false, PiglinActivity.DEFAULT, true));
        assertFalse(PiglinBarter.available(EntityType.PIGLIN_BRUTE, false, false, PiglinActivity.DEFAULT, true));
        assertFalse(PiglinBarter.available(EntityType.ZOMBIFIED_PIGLIN, false, false, PiglinActivity.DEFAULT, true));
        assertFalse(PiglinBarter.available(EntityType.PIGLIN, true, false, PiglinActivity.DEFAULT, true));
        assertFalse(PiglinBarter.available(EntityType.PIGLIN, false, true, PiglinActivity.DEFAULT, true));
        assertFalse(PiglinBarter.available(EntityType.PIGLIN, false, false, PiglinActivity.DEFAULT, false));
        for (var pose : List.of(PiglinActivity.CROSSBOW_CHARGE, PiglinActivity.CROSSBOW_HOLD,
                PiglinActivity.ATTACKING_WITH_MELEE_WEAPON, PiglinActivity.ADMIRING_ITEM))
            assertFalse(PiglinBarter.available(EntityType.PIGLIN, false, false, pose, true));
    }

    @Test void barterCanEquipGoldButOrdinaryNetherUpgradesMustKeepAProtectivePiece() {
        var inv = new SimpleInventory(41);
        inv.setStack(36, new ItemStack(Items.DIAMOND_BOOTS));
        inv.setStack(39, new ItemStack(Items.IRON_HELMET));
        inv.setStack(6, new ItemStack(Items.GOLD_INGOT));
        assertNull(ArmorKit.bestSwap(inv, ArmorKit.Purpose.BARTER));
        inv.setStack(12, new ItemStack(Items.GOLDEN_BOOTS));
        inv.setStack(13, new ItemStack(Items.GOLDEN_HELMET));
        assertEquals(new ArmorKit.Swap(13, 39), ArmorKit.bestSwap(inv, ArmorKit.Purpose.BARTER));
        assertNull(ArmorKit.bestSwap(inv, ArmorKit.Purpose.NETHER_UPGRADE));
        inv.setStack(39, new ItemStack(Items.GOLDEN_HELMET));
        inv.setStack(13, new ItemStack(Items.DIAMOND_HELMET));
        assertNull(ArmorKit.bestSwap(inv, ArmorKit.Purpose.BARTER));
        assertNull(ArmorKit.bestSwap(inv, ArmorKit.Purpose.NETHER_UPGRADE));
        assertEquals(new ArmorKit.Swap(13, 39), ArmorKit.bestSwap(inv));
        inv.setStack(36, new ItemStack(Items.GOLDEN_BOOTS));
        assertEquals(new ArmorKit.Swap(13, 39), ArmorKit.bestSwap(inv, ArmorKit.Purpose.NETHER_UPGRADE));
    }

    @Test void paymentAndAGlimpseOfLootAreNotReceiptsAndEarlierPearlsDoNotCount() {
        var inv = new SimpleInventory(41);
        inv.setStack(0, new ItemStack(Items.ENDER_PEARL, 3));
        var budget = new PiglinBarter.Budget(2);
        assertTrue(budget.reserve(10, 7, false, 2200));
        assertFalse(budget.reserve(11, 7, false, 2199));
        inv.setStack(1, new ItemStack(Items.GOLD_INGOT, 6));
        budget.observe(inv, true, false, null);
        inv.setStack(0, new ItemStack(Items.ENDER_PEARL, 4));
        budget.observe(inv, true, false, null);
        assertFalse(budget.expired(130));
        budget.observe(inv, false, true, Items.ENDER_PEARL);
        inv.setStack(2, new ItemStack(Items.STRING, 4));
        budget.observe(inv, false, false, null);
        assertTrue(budget.pending());
        assertTrue(budget.report().contains("no confirmed pickup"));
        assertFalse(budget.reserve(134, 6, false, 2076));
        inv.setStack(0, new ItemStack(Items.ENDER_PEARL, 7));
        budget.observe(inv, false, false, null);
        assertFalse(budget.pending());
        assertTrue(budget.report().contains("gained 3 ender_pearl"));
        assertFalse(budget.report().contains("string"));
        assertFalse(budget.reserve(141, 6, true, 2069), "a replacement cancels future spend");
        assertTrue(budget.reserve(142, 6, false, 2068));
        inv.setStack(1, new ItemStack(Items.GOLD_INGOT, 5));
        budget.observe(inv, true, false, null);
        inv.setStack(2, new ItemStack(Items.STRING, 8));
        budget.observe(inv, false, true, null);
        assertTrue(budget.complete(), "a close toss can arrive before another sighting");
        assertTrue(budget.report().contains("offered 2/2 gold, confirmed spent 2"));
        assertTrue(budget.report().contains("gained 4 string"));
        assertFalse(budget.reserve(300, 5, false, 1900));
    }

    @Test void unconfirmedPaymentOrLostTraderCannotAuthorizeAnotherClick() {
        var inv = new SimpleInventory(41);
        inv.setStack(0, new ItemStack(Items.GOLD_INGOT, 1));
        var budget = new PiglinBarter.Budget(64);
        assertFalse(budget.reserve(10, 0, false, 2400));
        assertFalse(budget.reserve(10, 1, false, 120), "do not run out the clock during admiration");
        assertTrue(budget.reserve(10, 1, false, 2400));
        budget.observe(inv, true, false, null);
        inv.setStack(1, new ItemStack(Items.OBSIDIAN));
        budget.observe(inv, false, true, Items.OBSIDIAN);
        assertTrue(budget.expired(51));
        assertTrue(budget.report().contains("confirmed spent 0"));
        assertFalse(budget.reserve(51, 1, false, 2359));
        var lost = new PiglinBarter.Budget(1);
        assertTrue(lost.reserve(10, 1, false, 2400));
        inv.setStack(0, ItemStack.EMPTY);
        lost.observe(inv, true, false, null);
        inv.setStack(2, new ItemStack(Items.ENDER_PEARL, 3));
        lost.observe(inv, false, false, null);
        assertFalse(lost.complete());
        assertTrue(lost.expired(231));
        assertTrue(lost.report().contains("no confirmed pickup"));
    }

    private static TaskRunner actor() {
        var gui = new GuiHands(null);
        return new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null), gui,
            new SurvivalReflexes(null, null, null, gui, null), null, null, null, "custom");
    }

    @Test void wireToRunnerRequiresAnExplicitBudgetForThisVisit() {
        var actor = actor();
        var order = StrategistBridge.parsePlan(WIRE, "current");
        assertFalse(order.admit(actor, 2, "minecraft:the_nether", 5, 50).accepted());
        assertTrue(order.admit(actor, 2, "minecraft:the_nether", 4, 50).accepted());
        var task = new Task("trade-1", BARTER, "piglin", 64, new BlockPos(1, 42, -3), true, "model");
        assertEquals(List.of(task), actor.queuedTasks());
        var anywhere = WIRE.replace("\"x\":1,\"y\":42,\"z\":-3", "\"x\":null,\"y\":null,\"z\":null");
        assertNull(StrategistBridge.parsePlan(anywhere, "current").tasks().getFirst().pos());
        for (var bad : List.of(WIRE.replace("piglin", "piglin_brute"), WIRE.replace("64", "0"),
                WIRE.replace("64", "65"), WIRE.replace("64", "1.5"), WIRE.replace("-3", "null")))
            assertFalse(StrategistBridge.parsePlan(bad, "current").invalid().isEmpty());
        actor.resetForLife();
        assertTrue(actor.queuedTasks().isEmpty());
    }

    @Test void aMealAfterPaymentRetiresTheOrderWithItsDebitInsteadOfRequeuingTheBudget()
            throws ReflectiveOperationException {
        var actor = actor();
        var order = StrategistBridge.parsePlan(WIRE, "current");
        assertTrue(order.admit(actor, 2, "minecraft:the_nether", 4, 50).accepted());
        var queue = TaskRunner.class.getDeclaredField("queue");
        var active = TaskRunner.class.getDeclaredField("active");
        var skill = TaskRunner.class.getDeclaredField("barter");
        var account = PiglinBarter.class.getDeclaredField("budget");
        for (var field : List.of(queue, active, skill, account)) field.setAccessible(true);
        Task work = (Task) ((ArrayDeque<?>) queue.get(actor)).removeFirst();
        active.set(actor, work);
        var barter = new PiglinBarter(null, null, null, null, work, null);
        skill.set(actor, barter);
        var budget = (PiglinBarter.Budget) account.get(barter);
        assertTrue(budget.reserve(60, 2, false, 2300));
        var inv = new SimpleInventory(41);
        inv.setStack(0, new ItemStack(Items.GOLD_INGOT));
        budget.payment(inv);
        actor.pauseForMeal(75);
        assertNull(actor.activeTask());
        assertTrue(actor.queuedTasks().isEmpty());
        var receipt = actor.executionReceipts().getLast();
        assertEquals("partial", receipt.outcome());
        assertTrue(receipt.detail().contains("offered 1/64 gold, confirmed spent 1, no confirmed pickup"));
        var stale = StrategistBridge.parsePlan(WIRE.replace("trade", "repeat"), "current");
        assertEquals("blocked", stale.admit(actor, 2, "minecraft:the_nether", 4, 80).dispositions().getFirst().status());
        assertTrue(actor.queuedTasks().isEmpty());
    }

    @Test void aDelayedRetryCannotBuyAnotherBatchByChangingTheSightingOrQuantity() {
        var jobs = new OrderLedger();
        var queue = new ArrayDeque<Task>();
        var task = new Task("a", BARTER, "piglin", 2, null, true, "model");
        var copy = new Task("b", BARTER, "piglin", 2, null, true, "model");
        var changed = new Task("c", BARTER, "piglin", 8, BlockPos.ORIGIN, true, "model");
        jobs.admit(null, false, queue, List.of(task, changed), true, Set.of(), 10, 20, t -> false, r -> {});
        assertSame(task, queue.removeFirst());
        assertTrue(queue.isEmpty());
        var repeat = jobs.admit(task, false, queue, List.of(copy), true, Set.of("a"), 20, 30, t -> false, r -> {});
        assertSame(task, repeat.retained());
        assertTrue(queue.isEmpty());
        var revised = jobs.admit(task, false, queue, List.of(changed), true, Set.of("a", "b"), 20, 31, t -> false, r -> {});
        assertEquals("blocked", revised.admission().dispositions().getFirst().status());
        assertTrue(queue.isEmpty());
        jobs.finish(task, queue, "partial", "one payment", 50, t -> false, r -> {});
        var stale = jobs.admit(null, false, queue, List.of(changed), true, Set.of(), 40, 60, t -> false, r -> {});
        assertEquals("blocked", stale.admission().dispositions().getFirst().status());
        assertTrue(queue.isEmpty());
        jobs.admit(null, false, queue, List.of(changed), true, Set.of(), 50, 61, t -> false, r -> {});
        assertSame(changed, queue.removeFirst());
    }
}
