package io.gameharness.survival;

import static io.gameharness.survival.FieldWork.When.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class SeekProgressTest {
    private static Vec3d at(int x) { return new Vec3d(x + .5, 65, .5); }
    private static final String PURPOSE = "seek:open ground";
    private static final FieldWork.Rule WOOD = new FieldWork.Rule(NEARBY, GATHER_WOOD, "logs", 4);
    private final SeekProgress seeks = new SeekProgress();
    private final TravelProgress travel = new TravelProgress();
    private final FieldWork fields = new FieldWork();
    private final OrderLedger orders = new OrderLedger();
    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private final List<TaskReceipt> receipts = new ArrayList<>();
    private int tick, activeTicks;

    @Test void aSurfaceScoutCountsNetBlocksAcrossAnInterruptionAndStartsANewQuotaAfterCompletion() {
        var scout = new Task("field", EXPLORE, "surface", 24, null, true, "field");
        begin(scout, at(0), false);
        var survey = seeks.surface();
        survey.choose(0);
        for (int x = 0; x <= 16; x++) survey.observe(at(x), "taiga", ++tick);
        assertEquals(24, survey.snapshot(true, false, false).targetBlocks());
        assertFalse(survey.reached());
        seeks.finish(scout, new TaskReceipt(scout.id(), "explore", scout.target(), "interrupted", "nearby", ++tick),
            travel, 16);
        begin(new Task("detour", GATHER_WOOD, "logs", 4, null, true, "field"), at(16), false);
        seeks.surface().observe(at(16), "taiga", ++tick);
        seeks.surface().observe(at(32), "taiga", ++tick);
        begin(scout, at(32), false);
        assertSame(survey, seeks.surface());
        survey.observe(at(32), "taiga", ++tick);
        assertEquals(16, survey.creditedBlocks());
        for (int x=33; x<=40; x++) survey.observe(at(x), "taiga", ++tick);
        assertTrue(survey.reached());
        finish(scout, "completed");
        begin(new Task("again", EXPLORE, "surface", 8, null, true, "model"), at(40), false);
        seeks.surface().observe(at(40), "taiga", ++tick);
        assertEquals(0, seeks.surface().creditedBlocks());
        assertFalse(seeks.surface().reached());
    }

    @Test void retracingTheSameRidgeCannotEarnASuccessfulScoutOrRenewItsBudget() {
        var scout = new Task("field", EXPLORE, "surface", 96, null, true, "field");
        begin(scout, at(0), false);
        var survey = seeks.surface();
        survey.choose(0);
        int elapsed = 0;
        for (int step=0; step<=600; step++) {
            survey.observe(at(8 - Math.abs(8 - (step % 16))), "taiga", ++tick);
            elapsed = TaskRunner.effectiveActiveTicks(step, travel.journeyCredit(survey.travelBlocks(), step));
            assertFalse(survey.reached());
        }
        assertTrue(TaskRunner.handoffDue(scout, elapsed, false, false));
        assertEquals(8, survey.snapshot(true, false, false).bestNetBlocks());
    }

    private Task request(String id, String label) {
        return new Task(id, EXPLORE, label, 48, new BlockPos(12, 65, 0), true, "model");
    }

    private Task explicit(Task task) {
        assertTrue(orders.admit(null, false, queue, List.of(task), false, null, tick, ++tick,
            t -> false, receipts::add).admission().accepted());
        return queue.removeFirst();
    }

    private void begin(Task task, Vec3d pos, boolean underground) {
        seeks.admit(task, pos, underground);
        activeTicks = seeks.begin(task, travel, BlockPos.ofFloored(pos), ++tick);
    }

    private void finish(Task work, String result) {
        var physical = orders.finish(work, queue, result, "observation", ++tick, t -> false, receipts::add);
        seeks.finish(work, physical, travel, activeTicks);
        if (physical != null) fields.finish(work, physical.outcome());
        fields.reconcile(orders);
    }

    private int walk(int x) {
        if (seeks.cave.active()) seeks.cave.observe(at(x), "cave", 0, ++tick);
        else seeks.surface().observe(at(x), "plains", ++tick);
        int blocks = seeks.cave.active() ? seeks.cave.netBlocks() : seeks.surface().travelBlocks();
        return TaskRunner.effectiveActiveTicks(++activeTicks, travel.journeyCredit(blocks, activeTicks));
    }

    private Task visitWood(Task search) {
        assertTrue(FieldWork.travel(search));
        Task wood = fields.choose(false, true, BlockPos.ofFloored(at(47)), tick, t -> false,
            t -> new Task(t.id(), t.kind(), t.target(), t.count(), BlockPos.ofFloored(at(47)).south(3),
                t.safeMode(), t.source()));
        assertEquals(GATHER_WOOD, wood.kind());
        fields.interrupted(search, wood);
        queue.addFirst(search);
        finish(search, "replaced");
        assertEquals("interrupted", receipts.getLast().outcome());
        begin(wood, at(47), false);
        assertEquals(0, activeTicks);
        assertTrue(seeks.surface().needsWood());
        assertEquals(Math.PI / 2, seeks.surface().bearing(), .001);
        walk(47);
        walk(48);
        return wood;
    }

    private void interrupt(Task search, Vec3d end, boolean success) {
        Task wood = visitWood(search);
        if (success) seeks.surface().reset(); // The wood quota is met.
        finish(wood, success ? "completed" : "partial");
        tick += 40;
        assertSame(search, queue.removeFirst());
        begin(search, end, false);
    }

    private void finishLastBlock(Task search, boolean success) {
        begin(search, at(0), false);
        seeks.surface().choose(0);
        for (int x = 0; x <= 47; x++) walk(x);
        assertFalse(seeks.surface().reached());
        interrupt(search, at(52), success);
        walk(52);
        assertEquals(47, seeks.surface().netBlocks());
        assertFalse(seeks.surface().needsWood());
        assertFalse(seeks.surface().reached());
        assertEquals(0, seeks.surface().bearing());
        walk(53);
        assertTrue(seeks.surface().reached());
        finish(search, "completed");
        assertEquals(search.id(), receipts.getLast().id());
        assertEquals("completed", receipts.getLast().outcome());
        assertNull(fields.choose(true, true, BlockPos.ORIGIN, tick, t -> false, t -> t));
    }

    @Test void idleSearchKeepsOnlyItsOwnTravelWhenWoodPays() {
        fields.accept("idle", false, List.of(WOOD, new FieldWork.Rule(IDLE, EXPLORE, PURPOSE, 48)));
        var search = fields.choose(true, true, BlockPos.ORIGIN, tick, t -> false, t -> null);
        finishLastBlock(search, true);
    }

    @Test void aPartialBranchSurvivesAFailedDetourWithoutRearming() {
        Task parent = explicit(new Task("prior", EXPLORE_CAVE, "coal", 48, null, true, "model"));
        fields.accept("near", false, List.of(WOOD));
        assertTrue(fields.reserve("reserve", new FieldWork.Rule(IF_PARTIAL, EXPLORE, PURPOSE, 48,
            parent.id()), tick, orders));
        finish(parent, "partial");
        var search = fields.choose(true, true, BlockPos.ORIGIN, tick, t -> false, t -> null);
        finishLastBlock(search, false);
    }

    @Test void waitingAtAnOldHighWaterMarkCannotBuyAnotherStallWindow() {
        var search = explicit(request("direct", PURPOSE));
        fields.accept("near", false, List.of(WOOD));
        begin(search, at(0), false);
        int elapsed = 0;
        for (int x = 0; x <= 47; x++) elapsed = walk(x);
        for (int waited = 0; waited < 1800 && elapsed < 1799; waited++) elapsed = walk(47);
        assertEquals(1799, elapsed);
        interrupt(search, at(47), true);
        assertEquals(1800, walk(47));
        assertTrue(walk(47) > 1800);
        assertFalse(seeks.surface().reached());
    }

    @Test void aFreshFieldGrantWithTheSameLabelStartsAtItsOwnSite() {
        var search = explicit(request("old", PURPOSE));
        begin(search, at(0), false);
        for (int x = 0; x <= 48; x++) walk(x);
        finish(search, "completed");
        fields.accept("new", false, List.of(new FieldWork.Rule(IDLE, EXPLORE, PURPOSE, 48)));
        var next = fields.choose(true, true, BlockPos.ORIGIN, tick, t -> false, t -> t);
        begin(next, at(48), false);
        walk(48);
        assertFalse(seeks.surface().reached());
        assertEquals(0, seeks.surface().netBlocks());
        assertFalse(seeks.surface().hasBearing());
    }

    private Task started(boolean cave) {
        var task = explicit(request("first", PURPOSE));
        fields.accept("near", false, List.of(WOOD));
        begin(task, at(0), cave);
        for (int x = 0; x <= 47; x++) walk(x);
        return task;
    }

    @Test void retracingOnTheDetourCancelsDistanceBeforeTheNextStep() {
        var search = started(false);
        interrupt(search, at(36), true);
        assertEquals(36, seeks.surface().netBlocks());
        assertEquals(0, seeks.surface().bearing());
        for (int x = 36; x <= 48; x++) {
            walk(x);
            assertEquals(x == 48, seeks.surface().reached());
        }
    }

    @Test void theRequeuedSearchKeepsItsEnvironmentThroughARepairAndDaylight() {
        var search = started(true);
        var wood = visitWood(search);
        queue.addFirst(wood);
        finish(wood, "replaced");
        var repair = new Task("pick", CRAFT, "stone_pickaxe", 1, null, true, "local");
        begin(repair, at(48), false);
        assertFalse(seeks.cave.active());
        finish(repair, "completed");
        begin(queue.removeFirst(), at(48), false);
        seeks.surface().reset();
        finish(wood, "completed");
        begin(queue.removeFirst(), at(48), false);
        assertTrue(seeks.cave.active());
        assertEquals(47, seeks.cave.netBlocks());
        walk(48);
        assertFalse(seeks.cave.reached());
        walk(49);
        assertTrue(seeks.cave.reached());
    }

    @Test void aRetainedPhysicalOrderRestoresItsClockAndDoesNotTurnTowardAPassedMarker() {
        var search = started(false);
        int elapsed = activeTicks;
        var wood = visitWood(search);
        var alias = request("alias", PURPOSE);
        var change = orders.admit(wood, false, queue, List.of(alias), true, null,
            tick, ++tick, t -> false, receipts::add);
        assertTrue(change.replacing());
        seeks.replaced(change.retained(), queue);
        assertSame(search, queue.peekFirst());
        finish(wood, "partial");
        begin(queue.removeFirst(), at(48), true);
        assertFalse(seeks.cave.active());
        assertEquals(elapsed, activeTicks);
        assertEquals(47, seeks.surface().netBlocks());
        assertEquals(0, seeks.surface().bearing());
        walk(48);
        walk(49);
        assertTrue(seeks.surface().reached());
        finish(search, "completed");
        assertEquals(alias.id(), receipts.getLast().id());
    }

    @Test void replacingDuringAStopDropsTheOldDistanceEvenWhenTheNameIsReusedLater() {
        var old = started(false);
        var wood = visitWood(old);
        var replacement = request("new", "seek:other country");
        var change = orders.admit(wood, false, queue, List.of(replacement), true, null,
            tick, ++tick, t -> false, receipts::add);
        assertTrue(change.replacing());
        seeks.replaced(change.retained(), queue);
        finish(wood, "replaced");
        assertSame(replacement, queue.getFirst());
        begin(queue.removeFirst(), at(48), false);
        assertEquals(0, activeTicks);
        walk(48);
        assertEquals(0, seeks.surface().netBlocks());
        assertEquals(Math.PI, seeks.surface().bearing());
        walk(47);
        finish(replacement, "partial");
        var next = explicit(request("again", PURPOSE));
        begin(next, at(47), false);
        assertEquals(0, seeks.surface().netBlocks());
        assertEquals(0, activeTicks);
        assertFalse(seeks.surface().reached());
    }

    @Test void samePurposeRevisionCanChangeDistanceAndHeadingButCannotCreditSidewaysTravel() {
        var old = started(false);
        var revision = new Task("extension", EXPLORE, PURPOSE, 70, new BlockPos(47, 65, 20), true, "model");
        var change = orders.admit(old, false, queue, List.of(revision), true, null,
            tick, ++tick, t -> false, receipts::add);
        assertTrue(change.replacing());
        seeks.replaced(change.retained(), queue);
        finish(old, "replaced");
        begin(queue.removeFirst(), at(47), false);
        assertEquals(47, seeks.surface().netBlocks());
        assertEquals(Math.PI / 2, seeks.surface().bearing(), .001);
        assertEquals(70, seeks.surface().snapshot(true, false, false).targetBlocks());
        for (int x = 47; x <= 75; x++) walk(x);
        assertFalse(seeks.surface().reached());
    }

    @Test void changingVisitDiscardsDistanceBearingAndClock() {
        var old = started(false);
        visitWood(old);
        seeks.reset();
        travel.reset();
        begin(old, at(48), false);
        assertEquals(0, activeTicks);
        assertEquals(0, seeks.surface().netBlocks());
        assertEquals(Math.PI, seeks.surface().bearing());
    }

    @Test void aRepairCannotRefundAClimbTakenOnTheDetour() {
        var search = explicit(request("trip", "seek:surface:valley"));
        begin(search, at(0), true);
        var feet = BlockPos.ofFloored(at(0));
        travel.observe(feet, true, tick, 0, true);
        assertEquals(40, travel.observe(feet.up(), true, tick + 40, 40, true));
        tick += 400;
        activeTicks = 400;
        queue.addFirst(search);
        finish(search, "replaced");
        begin(queue.removeFirst(), at(0).add(0, 6, 0), true);
        assertEquals(400, activeTicks);
        assertEquals(40, travel.observe(feet.up(6), true, tick, activeTicks, true));
        assertTrue(travel.observe(feet.up(7), true, tick + 1, activeTicks + 1, true) > 40);
    }

    @Test void appendingANewSearchIsNotARevisionEvenWithAMatchingLabel() {
        var old = started(false);
        var follow = new Task("follow", EXPLORE, PURPOSE, 24, null, true, "model");
        var change = orders.admit(old, false, queue, List.of(follow), false, null,
            tick, ++tick, t -> false, receipts::add);
        assertFalse(change.replacing());
        finish(old, "partial");
        begin(queue.removeFirst(), at(47), false);
        walk(47);
        assertFalse(seeks.surface().reached());
        assertFalse(seeks.surface().hasBearing());
        assertEquals(0, seeks.surface().netBlocks());
    }

    @Test void replacingAnInterruptedGrantWithAnExplicitSearchAtTheSameSiteStartsFresh() {
        fields.accept("idle", false, List.of(WOOD, new FieldWork.Rule(IDLE, EXPLORE, PURPOSE, 48)));
        var grant = fields.choose(true, true, BlockPos.ORIGIN, tick, t -> false, t -> null);
        begin(grant, at(0), false);
        seeks.surface().choose(0);
        for (int x = 0; x <= 47; x++) walk(x);
        var wood = visitWood(grant);
        var request = request("direct", PURPOSE);
        var change = orders.admit(wood, false, queue, List.of(request), true, null,
            tick, ++tick, t -> false, receipts::add);
        assertTrue(change.replacing());
        seeks.replaced(change.retained(), queue);
        finish(wood, "replaced");
        assertEquals(List.of(request), List.copyOf(queue));
        begin(queue.removeFirst(), at(48), false);
        assertEquals(0, activeTicks);
        assertEquals(Math.PI, seeks.surface().bearing());
        walk(48);
        walk(47);
        assertEquals(1, seeks.surface().netBlocks());
        assertFalse(seeks.surface().reached());
    }
}
