package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

class OrderLedgerTest {
    private final OrderLedger orders = new OrderLedger();
    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private final List<TaskReceipt> receipts = new ArrayList<>();
    private Task active;
    private Predicate<Task> satisfied = t -> false;

    private static Task job(String id, TaskKind kind, String target, int count) {
        return new Task(id, kind, target, count, null, true, "model");
    }

    private static Task after(String id, TaskKind kind, String target, Task parent) {
        return new Task(id, kind, target, 1, null, true, "model", parent.id());
    }

    private OrderLedger.Admission send(boolean replace, int basis, Task... tasks) {
        var change = orders.admit(active, false, queue, List.of(tasks), replace, null, basis, 200, satisfied, receipts::add);
        assertTrue(change.admission().accepted(), change.admission().reason());
        active = change.retained();
        return change.admission();
    }

    private void start(Task task) {
        send(false, 0, task);
        active = queue.removeFirst();
    }

    private void finish(String outcome) {
        orders.finish(active, queue, outcome, "attempt", 150, satisfied, receipts::add);
        active = null;
    }

    private String outcome(Task task) {
        return receipts.reversed().stream().filter(r -> task.id().equals(r.id())).findFirst().orElseThrow().outcome();
    }

    @Test void lateOrdersForAnExhaustedVeinDoNotDislodgeTheResumedSearch() {
        var search = job("cave", EXPLORE_CAVE, "iron", 16);
        start(search);
        queue.addFirst(search);
        finish("replaced");
        assertEquals("interrupted", outcome(search));
        var face = new BlockPos(3, 35, 7);
        active = new Task("field", MINE_ORE, "iron", 12, face, true, "field");
        finish("partial");
        active = queue.removeFirst();
        assertSame(search, active);
        var mine = new Task("mine", MINE_ORE, "iron", 12, face, true, "model");
        var smelt = new Task("smelt", SMELT, "iron_ingot", 12, null, true, "model", mine.id());
        var bucket = after("bucket", CRAFT, "bucket", smelt);
        send(false, 100, mine, smelt, bucket);
        for (Task task : List.of(mine, smelt, bucket)) assertEquals("blocked", outcome(task));
        assertSame(search, active);
        assertTrue(queue.isEmpty());
        finish("completed");
        assertEquals("completed", outcome(search));
    }

    @Test void runnerRefusesUnseenVictimsBeforeChangingPreferencesAndResetsAllBindings() {
        var gui = new GuiHands(null);
        var reflexes = new SurvivalReflexes(null, null, null, gui, null);
        var runner = new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, reflexes, null, null, null, "custom");
        Task work = job("cut", MINE_ORE, "iron", 3);
        Task alias = job("copy", MINE_ORE, "iron", 3);
        assertTrue(runner.applyModelPlan(List.of(work, alias), false, true, null, 0, 10, Set.of()).accepted());
        assertEquals(List.of(work), runner.queuedTasks());
        assertEquals(List.of("cut", "cut"), runner.liveOrders().stream().map(OrderLedger.Disposition::workId).toList());
        Task scout = job("new", EXPLORE, "surface", 0);
        assertFalse(runner.applyModelPlan(List.of(scout), true, false, null, 0, 20, Set.of()).accepted());
        assertFalse(runner.applyModelPlan(List.of(scout), true, false, null, 0, 21, Set.of("cut")).accepted());
        assertTrue(runner.isSafeExcavationMode());
        assertEquals(List.of(work), runner.queuedTasks());
        assertTrue(runner.applyModelPlan(List.of(scout), true, false, null, 10, 30, Set.of("cut", "copy")).accepted());
        assertEquals(List.of(scout), runner.queuedTasks());
        assertEquals(List.of("cut", "copy"), runner.recentReceipts().stream().map(TaskReceipt::id).toList());
        assertTrue(runner.recentReceipts().stream().allMatch(r -> "replaced".equals(r.outcome()) && r.detail().contains("retired")));
        assertTrue(runner.executionReceipts().isEmpty(), "superseded orders did not run");
        runner.resetForLife();
        assertTrue(runner.queuedTasks().isEmpty());
        assertTrue(runner.liveOrders().isEmpty());
    }

    @Test void delayedReplacementPreservesTheRepairAndItsPausedMiningBaseline() {
        Task cut = job("cut", MINE_ORE, "iron", 5);
        start(cut);
        queue.addFirst(active);
        Task pick = new Task("repair", CRAFT, "stone_pickaxe", 1, null, true, "local");
        queue.addFirst(pick);
        finish("partial");
        assertEquals("interrupted", outcome(cut));
        Task retry = job("retry", MINE_ORE, "iron", 5);
        Task smelt = after("smelt", SMELT, "iron_ingot", retry);
        var decision = send(true, 100, retry, smelt);
        assertEquals(new OrderLedger.Disposition("retry", "retained", "cut", ""), decision.dispositions().getFirst());
        assertSame(pick, queue.removeFirst());
        assertSame(cut, queue.peekFirst());
        active = queue.removeFirst();
        finish("completed");
        assertEquals("completed", outcome(cut));
        assertEquals("completed", outcome(retry));
        assertSame(smelt, queue.removeFirst());
    }

    @Test void aGrantedNearbyDetourStillBelongsToTheInterruptedSearch() {
        var fields = new FieldWork();
        var search = job("search", EXPLORE_CAVE, "iron", 25);
        start(search);
        fields.accept("find", false, List.of(new FieldWork.Rule(FieldWork.When.NEARBY, MINE_ORE, "iron", 3)));
        var vein = fields.choose(false, true, BlockPos.ORIGIN, 50, t -> false, t -> t);
        fields.interrupted(search, vein);
        queue.addFirst(search);
        finish("replaced");
        active = vein;
        var renew = job("renew", EXPLORE_CAVE, "iron", 25);
        var change = orders.admit(active, false, queue, List.of(renew), true, Set.of(search.id(), vein.id()),
            155, 190, satisfied, receipts::add);
        assertTrue(change.admission().accepted());
        assertSame(vein, change.retained());
        assertEquals(List.of(search), List.copyOf(queue));
        assertEquals(search.id(), change.admission().dispositions().getFirst().workId());
        finish("completed");
        fields.finish(vein, "completed");
        active = queue.removeFirst();
        assertTrue(fields.filledSearch(active));
        finish("completed");
        assertEquals("completed", outcome(renew));
    }

    @Test void retiringFieldWorkIncludesItsRepairButDoesNotSpendFromAHotFurnace() {
        var trip = new Task("field", EXPLORE, "seek:surface:river", 64, null, true, "field");
        var repair = new Task("local", SMELT, "raw_meat", 1, null, true, "local");
        var pick = job("pick", CRAFT, "wooden_pickaxe", 1);
        active = trip;
        send(false, 40, pick);
        queue.addFirst(trip);
        finish("replaced");
        active = repair;
        var replace = orders.admit(active, false, queue, List.of(job("renew", CRAFT, "wooden_pickaxe", 1)),
            true, Set.of(trip.id(), pick.id()), 160, 190, satisfied, receipts::add);
        assertTrue(replace.admission().accepted());
        assertNull(replace.retained());
        assertTrue(TaskRunner.revokeSmeltSpend(repair, replace));
        assertEquals(List.of(pick), List.copyOf(queue));
        assertEquals("replaced", outcome(trip));
        var fire = new FurnaceBatch(0, 1, 200, 0, 0, 200);
        assertEquals(FurnaceBatch.Action.UNLOAD, fire.action(true));
        assertEquals(0, TaskRunner.furnaceLoad(fire, fire.action(true), replace.retained() == null, 2, 1, 64));
        orders.finish(repair, queue, "partial", "collected cooked meal", 200, satisfied, receipts::add);
        assertSame(pick, queue.getFirst());
        assertEquals("partial", outcome(repair));
    }

    @Test void appendedAliasFailureCancelsExactlyItsChain() {
        Task cut = job("a", MINE_ORE, "iron", 5);
        Task retry = job("b", MINE_ORE, "iron", 5);
        Task smelt = after("c", SMELT, "iron_ingot", retry);
        Task bucket = after("d", CRAFT, "bucket", smelt);
        Task scout = job("e", EXPLORE, "surface", 0);
        start(cut);
        send(false, 100, retry, smelt, bucket, scout);
        assertEquals(List.of(smelt, bucket, scout), List.copyOf(queue));
        finish("failed");
        assertEquals("failed", outcome(retry));
        assertEquals("blocked", outcome(smelt));
        assertEquals("blocked", outcome(bucket));
        assertEquals(List.of(scout), List.copyOf(queue));
        assertEquals(1, orders.executionReceipts().size(), "only one physical failure reached the stall monitor");
    }

    @Test void aPartialHaulCanStillFundARecipeButDoesNotConfirmTheQuota() {
        Task cut = job("a", MINE_ORE, "iron", 5);
        Task smelt = after("b", SMELT, "iron_ingot", cut);
        send(false, 0, cut, smelt);
        active = queue.removeFirst();
        finish("partial");
        assertSame(smelt, queue.peekFirst());
        Task retry = job("retry", MINE_ORE, "iron", 5);
        Task child = after("child", CRAFT, "shield", retry);
        var decision = send(true, 100, retry, child);
        assertEquals(List.of("blocked", "blocked"),
            decision.dispositions().stream().map(OrderLedger.Disposition::status).toList());
        assertSame(smelt, queue.peekFirst(), "an entirely stale reply cannot displace useful work");
    }

    @Test void onlyAPresentWitnessCanConfirmAConsumedQuota() {
        Task cut = new Task("a", MINE_ORE, "iron", 3, BlockPos.ORIGIN, true, "model");
        start(cut);
        finish("completed");
        Task retry = new Task("b", MINE_ORE, "iron", 3, cut.pos(), true, "model");
        Task other = new Task("c", MINE_ORE, "iron", 3, cut.pos().east(20), true, "model");
        send(false, 100, retry, other);
        assertEquals("blocked", outcome(retry));
        assertEquals(List.of(other), List.copyOf(queue));
        satisfied = t -> t.kind() == MINE_ORE;
        Task confirmed = new Task("d", MINE_ORE, "iron", 3, cut.pos(), true, "model");
        send(true, 100, confirmed);
        assertEquals("completed", outcome(confirmed));
        assertSame(other, queue.peekFirst());
    }

    @Test void laterConsumptionAllowsAnotherBatchAndRepeatingAPickCanRaiseItsQuota() {
        Task fire = job("fire", SMELT, "iron_ingot", 5);
        Task bucket = job("bucket", CRAFT, "bucket", 1);
        Task more = job("more", SMELT, "iron_ingot", 5);
        Task one = job("one", CRAFT, "stone_pickaxe", 1);
        Task three = job("three", CRAFT, "stone_pickaxe", 3);
        send(false, 0, fire, bucket, more, one, three);
        assertEquals(List.of(fire, bucket, more), List.copyOf(queue).subList(0, 3));
        assertEquals(4, queue.size());
        assertEquals("one", queue.getLast().id());
        assertEquals(3, queue.getLast().count());
    }

    @Test void oneFurnaceCanMeetThreeAndMissFive() {
        Task three = job("a", SMELT, "iron_ingot", 3);
        Task five = job("b", SMELT, "raw_iron", 5);
        Task bucket = after("c", CRAFT, "bucket", three);
        start(five);
        var decision = send(false, 100, three, bucket);
        assertEquals("b", decision.dispositions().getFirst().workId());
        assertSame(five, active);
        satisfied = t -> t.kind() == SMELT && t.count() <= 4;
        finish("blocked");
        assertEquals("completed", outcome(three));
        assertEquals("blocked", outcome(five));
        assertSame(bucket, queue.peekFirst());
    }

    @Test void anUnseenLargerQuotaCannotBeRetiredByNamingTheOriginalJobAlone() {
        Task three = job("original", SMELT, "iron_ingot", 3);
        Task five = job("larger", SMELT, "raw_iron", 5);
        start(three);
        send(false, 100, five);
        assertEquals(three.id(), active.id());
        assertEquals(5, active.count());
        Task scout = job("next", EXPLORE, "surface", 0);
        var update = orders.admit(active, false, queue, List.of(scout), true, Set.of(three.id()), 100, 120, satisfied, receipts::add);
        assertFalse(update.admission().accepted());
        assertTrue(receipts.isEmpty());
        satisfied = t -> t.kind() == SMELT && t.count() <= 4;
        finish("partial");
        assertEquals("completed", outcome(three));
        assertEquals("partial", outcome(five));
        assertTrue(queue.isEmpty());
    }

    @Test void aChildCannotShareAnEarlierJobAheadOfItsUnfinishedParent() {
        Task one = job("one", CRAFT, "bucket", 1);
        Task smelt = job("iron", SMELT, "iron_ingot", 4);
        Task later = after("later", CRAFT, "bucket", smelt);
        start(one);
        send(false, 0, smelt, later);
        assertEquals(List.of(smelt, later), List.copyOf(queue));
        finish("completed");
        active = queue.removeFirst();
        finish("refused");
        assertEquals("blocked", outcome(later));
        assertTrue(queue.isEmpty());
    }

    @Test void inventoryChangesDoNotAuthorizeReplacingAnUnseenOrderOrMalformedChain() {
        Task work = job("old", GATHER_WOOD, "logs", 4);
        start(work);
        Task scout = job("scout", EXPLORE, "surface", 0);
        var update = orders.admit(active, false, queue, List.of(scout), true, Set.of(), 0, 10, satisfied, receipts::add);
        assertFalse(update.admission().accepted());
        Task bogus = after("wrong", SMELT, "iron_ingot", work);
        update = orders.admit(active, false, queue, List.of(scout, bogus), true, Set.of("old"), 0, 10, satisfied, receipts::add);
        assertFalse(update.admission().accepted());
        assertTrue(queue.isEmpty());
        assertTrue(receipts.isEmpty());
        finish("completed");
        assertEquals("completed", outcome(work));
    }

    @Test void aFullQueueDeclinesBeforeSplittingAChainOrDroppingARepair() {
        for (int i = 0; i < 7; i++) send(false, 0, job("food" + i, USE_ITEM, "bread", 1));
        queue.addFirst(new Task("repair", CRAFT, "stone_pickaxe", 1, null, true, "local"));
        List<Task> before = List.copyOf(queue);
        Task bucket = job("bucket", CRAFT, "bucket", 1);
        Task fill = after("fill", FILL_WATER, "water", bucket);
        var update = orders.admit(null, false, queue, List.of(bucket, fill), false, null, 0, 1, satisfied, receipts::add);
        assertFalse(update.admission().accepted());
        assertEquals(2, update.admission().dispositions().size());
        assertEquals(before, List.copyOf(queue));
        assertTrue(receipts.isEmpty());
        send(false, 0, bucket);
        assertEquals(9, queue.size(), "a local overlay does not spend a model slot");
    }

    @Test void aReplacementThatCannotBindItsWholeBatchLeavesExistingOrdersIntact() {
        Task survey = job("a", EXPLORE, "lava", 180);
        start(survey);
        for (int i = 0; i < 32; i++) {
            var before = orders.liveOrders();
            var work = List.copyOf(queue);
            int priorReceipts = receipts.size();
            Task same = job("alias" + i, EXPLORE, "lava_pool", 180);
            Task meal = job("meal" + i, USE_ITEM, "bread", 1);
            var update = orders.admit(active, false, queue, List.of(same, meal), true, null,
                100, 200, satisfied, receipts::add);
            if (!update.admission().accepted()) {
                assertEquals("order capacity exceeded", update.admission().reason());
                assertEquals(before, orders.liveOrders());
                assertEquals(work, List.copyOf(queue));
                assertEquals(priorReceipts, receipts.size());
                return;
            }
            assertSame(survey, update.retained());
            assertSame(meal, queue.getFirst());
        }
        fail("repeated aliases must be bounded");
    }

    @Test void aStaleUseDoesNotDisplaceTheOtherRequestedOrdinalOrMislabelTheReplacedJob() {
        start(job("first", EYE, "insert", 1));
        finish("completed");
        start(job("old", EXPLORE, "surface", 0));
        var admission = send(true, 100, job("next", GATHER_WOOD, "logs", 4), job("retry", EYE, "insert", 1));
        assertEquals(List.of("next", "retry", "old"), admission.dispositions().stream().map(OrderLedger.Disposition::id).toList());
        assertEquals(List.of("waiting", "blocked", "superseded"),
            admission.dispositions().stream().map(OrderLedger.Disposition::status).toList());
        assertEquals("next", queue.getFirst().id());
    }

    @Test void changingTheAnchorOrBudgetDoesNotRenewAnActivation() {
        var anchor = BlockPos.ORIGIN;
        var ring = new Task("a", EYE, "activate", 10, anchor, true, "model");
        start(ring);
        send(true, 100, new Task("b", EYE, "activate", 10, anchor, true, "model"));
        assertSame(ring, active);
        var shifted = new Task("c", EYE, "activate", 12, anchor.west(), true, "model");
        var insert = new Task("d", EYE, "insert", 1, anchor.east(), true, "model");
        send(false, 100, shifted, insert);
        assertEquals("blocked", outcome(shifted));
        assertEquals("blocked", outcome(insert));
        assertTrue(queue.isEmpty());
        finish("partial");
        var stale = new Task("e", EYE, "activate", 4, anchor.north(), true, "model");
        send(false, 110, stale);
        assertEquals("blocked", outcome(stale));
        assertTrue(queue.isEmpty());
    }

    @Test void aDelayedBudgetChangeDoesNotAuthorizeASecondSearch() {
        var original = job("first", EYE, "search:12", 5);
        start(original);
        send(true, 100, job("keep", EYE, "search:12", 5));
        assertSame(original, active);
        assertTrue(queue.isEmpty());
        var changed = job("stale", EYE, "search:10", 8);
        send(false, 100, changed);
        assertEquals("blocked", outcome(changed));
        assertTrue(queue.isEmpty());
        finish("partial");
        var retry = job("retry", EYE, "search:11", 3);
        send(true, 120, retry);
        assertEquals("blocked", outcome(retry));
        assertTrue(queue.isEmpty());
        var fresh = job("fresh", EYE, "search:11", 3);
        send(true, 150, fresh);
        assertSame(fresh, queue.getFirst());
    }

    @Test void twoExplicitInsertionsAreDistinctButAnUnseenUseDoesNotAuthorizeAnother() {
        Task first = job("a", EYE, "insert", 1);
        Task second = job("b", EYE, "insert", 1);
        send(false, 0, first, second);
        assertEquals(List.of(first, second), List.copyOf(queue));
        active = queue.removeFirst();
        finish("completed");
        Task stale = job("c", EYE, "insert", 1);
        Task scout = job("d", EXPLORE, "surface", 0);
        send(false, 100, stale, scout);
        assertEquals("blocked", outcome(stale));
        assertEquals(List.of(second, scout), List.copyOf(queue));
        Task fresh = job("e", EYE, "insert", 1);
        send(false, 150, fresh);
        assertSame(fresh, queue.getLast());
    }

    @Test void ambiguousAppendDuringAnEyeUseBlocksItsChainWithoutDisturbingIndependentWork() {
        Task first = job("a", EYE, "insert", 1);
        Task retry = job("b", EYE, "insert", 1);
        Task child = after("c", EYE, "insert", retry);
        Task next = job("d", EXPLORE, "surface", 0);
        start(first);
        send(false, 100, retry, child, next);
        assertSame(first, active);
        assertEquals(List.of(next), List.copyOf(queue));
        assertEquals("blocked", outcome(retry));
        assertEquals("blocked", outcome(child));
        finish("completed");
        assertEquals("completed", outcome(first));
    }

    @Test void anExplicitTwoUseRevisionRetainsTheFirstAndAuthorizesOnlyOneMore() {
        Task first = job("a", EYE, "insert", 1);
        Task keep = job("b", EYE, "insert", 1);
        Task second = after("c", EYE, "insert", keep);
        start(first);
        send(true, 100, keep, second);
        assertSame(first, active);
        assertEquals(List.of(second), List.copyOf(queue));
        finish("failed");
        assertEquals("failed", outcome(keep));
        assertEquals("blocked", outcome(second));
        assertTrue(queue.isEmpty());
    }

    @Test void aSettlingUseCannotBeReauthorizedByASecondReplacement() {
        Task use = job("a", USE_ITEM, "ender_pearl", 1);
        start(use);
        Task scout = job("b", EXPLORE, "surface", 0);
        send(true, 100, scout);
        Task retry = job("c", USE_ITEM, "minecraft:ender_pearl", 1);
        var update = orders.admit(use, true, queue, List.of(retry), true, Set.of("b"), 100, 200, satisfied, receipts::add);
        assertFalse(update.replacing());
        assertEquals("blocked", outcome(retry));
        assertEquals(List.of(scout), List.copyOf(queue));
        orders.finish(use, queue, "completed", "used ender_pearl", 205, satisfied, receipts::add);
        orders.finish(use, queue, "completed", "used ender_pearl", 206, satisfied, receipts::add);
        assertEquals(1, orders.executionReceipts().size());
        assertEquals(List.of("replaced", "completed"),
            receipts.stream().filter(r -> use.id().equals(r.id())).map(TaskReceipt::outcome).toList());
        assertEquals(1, receipts.stream().filter(r -> r.detail().contains("used ender_pearl")).count());
        assertEquals(List.of(scout.id()), orders.liveOrders().stream().map(OrderLedger.Disposition::id).toList());
        Task delayed = job("d", USE_ITEM, "ender_pearl", 1);
        orders.admit(null, false, queue, List.of(delayed), false, null, 200, 210, satisfied, receipts::add);
        assertEquals("blocked", outcome(delayed));
        assertEquals(List.of(scout), List.copyOf(queue));
    }

    @Test void retiringAHotBatchAllowsCollectionButNoFifthInputOrFreshFuel() {
        Task work = job("iron", SMELT, "iron_ingot", 5);
        start(work);
        var hot = new FurnaceBatch(0, 4, 810, 0, 0, 200);
        var same = job("same", SMELT, "iron_ingot", 5);
        var renewal = orders.admit(active, false, queue, List.of(same), true, Set.of("iron"),
            100, 110, satisfied, receipts::add);
        assertSame(work, renewal.retained());
        assertFalse(TaskRunner.revokeSmeltSpend(work, renewal));
        assertEquals(1, TaskRunner.furnaceLoad(hot, hot.action(true), renewal.retained() == null, 5, 1, 64));
        Task leave = job("leave", EXPLORE, "surface", 0);
        var change = orders.admit(active, false, queue, List.of(leave), true, Set.of("iron", "same"),
            110, 115, satisfied, receipts::add);
        boolean retiring = change.replacing() && change.retained() == null;
        assertTrue(retiring);
        assertTrue(TaskRunner.revokeSmeltSpend(work, change));
        assertEquals(FurnaceBatch.Action.UNLOAD, hot.action(true));
        assertEquals(0, TaskRunner.furnaceLoad(hot, hot.action(true), retiring, 5, 1, 64));
        var stalled = new FurnaceBatch(1, 4, 0, 0, 0, 200);
        assertEquals(1, TaskRunner.furnaceLoad(stalled, stalled.action(true), false, 5, 1, 64));
        assertEquals(0, TaskRunner.furnaceLoad(stalled, stalled.action(true), retiring, 5, 1, 64));
        var output = new FurnaceBatch.Output();
        output.expect(4, 0);
        assertTrue(output.reconcileEmpty(4));
        orders.finish(work, queue, "partial", "collected " + output.collected(), 125, satisfied, receipts::add);
        assertEquals(1, receipts.stream().filter(r -> r.detail().contains("collected 4")).count());
        assertEquals("replaced", outcome(same));
        assertEquals(List.of(leave), List.copyOf(queue));
    }

    @Test void smallerQuotaCancelsThePreviewButKeepsTheFurnaceForCollection() {
        Task five = job("five", SMELT, "iron_ingot", 5);
        Task four = job("four", SMELT, "iron_ingot", 4);
        start(five);
        var revision = orders.admit(active, false, queue, List.of(four), true, Set.of("five"),
            100, 110, satisfied, receipts::add);
        assertSame(four, revision.retained());
        assertTrue(TaskRunner.revokeSmeltSpend(five, revision));
        var hot = new FurnaceBatch(0, 4, 810, 0, 0, 200);
        assertEquals(0, TaskRunner.furnaceLoad(hot, hot.action(true), false, revision.retained().count(), 1, 64));
        orders.finish(four, queue, "completed", "collected 4", 120, satisfied, receipts::add);
        assertEquals("replaced", outcome(five));
        assertEquals("completed", outcome(four));
    }

    @Test void staleWaterChecksUseTheCurrentBucketAndReplenishAfterAPour() {
        Task spring = new Task("a", FILL_WATER, "water", 1, BlockPos.ORIGIN, true, "model");
        start(spring);
        finish("completed");
        satisfied = t -> t.kind() == FILL_WATER;
        Task other = job("b", FILL_WATER, "water", 1);
        Task pour = job("c", USE_ITEM, "water_bucket", 1);
        Task refill = job("d", FILL_WATER, "water", 1);
        send(false, 100, other, pour, refill);
        assertEquals("completed", outcome(other));
        assertEquals(List.of(pour, refill), List.copyOf(queue));
        Task retry = new Task("e", FILL_WATER, "water", 1, spring.pos().east(), true, "model");
        send(false, 150, retry);
        assertEquals(List.of(pour, refill), List.copyOf(queue));
    }

    @Test void anUnfilledBucketCanRetryWithANewLeadWithoutLosingItsDependency() {
        Task spring = new Task("a", FILL_WATER, "water", 1, BlockPos.ORIGIN, true, "model");
        start(spring);
        finish("partial");
        Task retry = job("b", FILL_WATER, "water", 1);
        send(true, 100, retry);
        assertSame(retry, queue.getFirst());
        Task remote = new Task("c", FILL_WATER, "water", 1, spring.pos(), true, "model", "bucket");
        assertEquals("bucket", TaskPolicy.localWaterOrder(remote, 80, 20).prerequisite());
    }

    @Test void routePreferencesCannotDisguiseAnUnseenEyeUse() {
        start(job("first", EYE, "locate", 1));
        finish("partial");
        Task repeat = new Task("repeat", EYE, "locate", 2, BlockPos.ORIGIN, false, "model");
        send(true, 100, repeat);
        assertTrue(queue.isEmpty());
        assertEquals("blocked", outcome(repeat));
    }

    @Test void aMaintenanceStopDoesNotDuplicateACaveJourneyButChangingDestinationDoes() {
        Task cave = job("a", EXPLORE_CAVE, "lava", -54);
        Task clean = job("b", CLEAR_INVENTORY, "clutter", 6);
        Task again = job("c", EXPLORE_CAVE, "lava", -54);
        Task nav = new Task("d", NAVIGATE, "waypoint", 2, BlockPos.ORIGIN, true, "model");
        Task later = job("e", EXPLORE_CAVE, "lava", -54);
        send(false, 0, cave, clean, again, nav, later);
        assertEquals(List.of(cave, clean, nav, later), List.copyOf(queue));
    }

    @Test void repeatedDestinationsRetainTheRouteAndDifferentApproachesStayDistinct() {
        Task nav = new Task("a", NAVIGATE, "waypoint", 2, BlockPos.ORIGIN, true, "model");
        Task relabelled = new Task("b", NAVIGATE, "upper_exit", 2, nav.pos(), true, "model");
        Task scout = job("c", EXPLORE, "lava", 180);
        Task extension = job("d", EXPLORE, "lava_pool", 400);
        Task redirect = new Task("e", EXPLORE, "lava", 400, BlockPos.ORIGIN.east(20), true, "model");
        start(nav);
        send(false, 100, relabelled, scout, extension, redirect);
        assertSame(nav, active);
        assertEquals(List.of(scout, extension, redirect), List.copyOf(queue));
    }

    @Test void aContextChangeFencesOldActionHistoryAndAliases() {
        Task first = job("a", EYE, "locate", 1);
        start(first);
        finish("completed");
        orders.clear();
        Task next = job("b", EYE, "locate", 1);
        send(true, 100, next);
        assertSame(next, queue.getFirst());
    }
}
