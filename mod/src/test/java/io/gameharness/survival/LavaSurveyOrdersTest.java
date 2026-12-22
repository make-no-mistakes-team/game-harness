package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Drive ordinary order admission, field selection, dispatch and receipts.
 * Only the player's positions and the end of physical actions are supplied. */
final class LavaSurveyOrdersTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final Perception sight = new Perception(null, false);
    private final GuiHands gui = new GuiHands(null);
    private final Pathfinder paths = new Pathfinder();
    private final RouteExecutor route = new RouteExecutor(null, null, sight);
    private final SafeDescent descent = new SafeDescent(null, null, sight, gui);
    private final TaskRunner actor = new TaskRunner(null, null, sight, paths, route, gui,
        new SurvivalReflexes(null, null, sight, gui, descent), descent, null,
        new PortalCaster(null, null, sight, paths, route, gui), "custom");
    private int tick = 1;

    private static Vec3d at(int x) { return new Vec3d(x + .5, 65, .5); }

    private static Task lava(String id, int distance) {
        return new Task(id, EXPLORE, "lava", distance, null, true, "model");
    }

    private static Field field(String name) throws ReflectiveOperationException {
        var f = TaskRunner.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private void send(boolean replace, Task... tasks) {
        var result = actor.applyModelPlan(List.of(tasks), replace, null, null, tick, ++tick);
        assertTrue(result.accepted(), result.reason());
    }

    private Task grant(String id, int distance) {
        actor.fieldWork.accept(id, false,
            List.of(new FieldWork.Rule(FieldWork.When.IDLE, EXPLORE, "lava", distance)));
        return actor.fieldWork.choose(true, true, BlockPos.ORIGIN, ++tick, t -> false, t -> t);
    }

    private Task dispatch() {
        return actor.dispatchOrder(++tick, () -> fail("no outcome alternative"));
    }

    private void begin(Task task, int x) throws Exception {
        field("active").set(actor, task);
        var seeks = (SeekProgress) field("seeks").get(actor);
        var travel = (TravelProgress) field("travelProgress").get(actor);
        seeks.admit(task, at(x), false);
        field("expedition").set(actor, seeks.surface());
        if (TaskPolicy.lavaSurvey(task)) actor.requestSurfaceSurvey(task, at(x));
        field("activeTicks").setInt(actor, seeks.begin(task, travel, BlockPos.ofFloored(at(x)), ++tick));
    }

    private void walk(int from, int to) {
        for (int x = from; x <= to; x++) actor.recordSurveyStep(at(x), ++tick, true, 0);
    }

    private void scout(int from, int to) throws Exception {
        var trip = (ResourceExpedition) field("expedition").get(actor);
        for (int x = from; x <= to; x++) trip.observe(at(x), "plains", ++tick);
    }

    @Test void aKnownPoolSettlesOnlyTheLavaOrderAndADelayedReissueKeepsTheUnfinishedSurvey() throws Exception {
        var bank = lava("bank", 64);
        var outcrops = new Task("outcrops", EXPLORE, "surface", 96, null, true, "model");
        send(false, bank, outcrops);
        int basis = tick;
        begin(dispatch(), 0);
        assertTrue(actor.finishSurfaceSurvey(++tick, true, () -> true));
        assertEquals("pool_found", actor.surfaceSurvey().phase());
        begin(dispatch(), 0);
        scout(0, 0);
        assertFalse(actor.finishSurfaceSurvey(tick, true, () -> true));
        assertSame(outcrops, actor.activeTask());
        assertEquals(List.of("bank"), actor.recentReceipts().stream().map(TaskRunner.TaskReceipt::id).toList());
        var again = new Task("reissue", EXPLORE, "surface", 96, null, true, "model");
        var reply = actor.applyModelPlan(List.of(again), true, null, null, basis, tick);
        assertEquals(new OrderLedger.Disposition(again.id(), "retained", outcrops.id(), ""),
            reply.dispositions().getFirst());
        assertSame(outcrops, actor.activeTask());
        assertTrue(actor.queuedTasks().isEmpty());
        scout(1, 95);
        assertFalse(actor.finishSurfaceSurvey(tick, true, () -> fail("no bank search")));
        scout(96, 96);
        assertFalse(actor.finishSurfaceSurvey(tick, false, () -> true), "wait for landing");
        assertTrue(actor.finishSurfaceSurvey(++tick, true, () -> true));
        assertEquals(2, actor.executionReceipts().size());
        assertEquals("completed", actor.recentReceipts().getLast().outcome());
        assertEquals(again.id(), actor.recentReceipts().getLast().id());
        assertTrue(actor.recentReceipts().getLast().detail().contains("96 net blocks"));
    }

    @Test void fieldSurveyKeepsItsNearbyPermissionAndOnlyCreditsItsOwnTravel() throws Exception {
        actor.fieldWork.accept("field", false, List.of(
            new FieldWork.Rule(FieldWork.When.IDLE, EXPLORE, "surface", 12),
            new FieldWork.Rule(FieldWork.When.NEARBY, MINE_STONE, "stone", 8)));
        var trip = actor.fieldWork.choose(true, true, BlockPos.ORIGIN, ++tick, t -> false, t -> t);
        begin(trip, 0);
        scout(0, 7);
        assertFalse(actor.finishSurfaceSurvey(tick, true, () -> true));
        assertTrue(FieldWork.travel(trip));
        var stop = actor.fieldWork.choose(false, true, BlockPos.ORIGIN, ++tick, t -> false, t -> t);
        assertEquals(MINE_STONE, stop.kind());
        actor.fieldWork.interrupted(trip, stop);
        @SuppressWarnings("unchecked") var queue = (java.util.Deque<Task>) field("queue").get(actor);
        queue.addFirst(trip);
        finish("replaced");
        begin(stop, 7);
        finish("completed");
        assertSame(trip, actor.queuedTasks().getFirst());
        begin(dispatch(), 21);
        scout(21, 25);
        assertFalse(actor.finishSurfaceSurvey(tick, true, () -> true));
        scout(26, 26);
        assertTrue(actor.finishSurfaceSurvey(++tick, true, () -> true));
        assertEquals(trip.id(), actor.recentReceipts().getLast().id());
        assertTrue(actor.recentReceipts().getLast().detail().contains("12 net blocks"));
    }

    @Test void anOpenSurveyKeepsLookingButAnUnassignedScoutCanStopAtTheKnownBank() throws Exception {
        send(false, new Task("open", EXPLORE, "surface", 0, null, true, "model"));
        begin(dispatch(), 0);
        scout(0, 64);
        assertFalse(actor.finishSurfaceSurvey(tick, true, () -> true));
        finish("partial");
        begin(new Task("look", EXPLORE, "surface", 12, null, true, "local"), 64);
        assertTrue(actor.finishSurfaceSurvey(++tick, true, () -> true));
        assertNull(actor.activeTask());
        assertEquals(1, actor.recentReceipts().size(), "an idle look gives no distance receipt");
    }

    private void finish(String outcome) throws Exception {
        var end = TaskRunner.class.getDeclaredMethod("finishActive", String.class, String.class, int.class);
        end.setAccessible(true);
        end.invoke(actor, outcome, "survey result", ++tick);
    }

    private void fresh(int target) {
        assertFalse(actor.finishSurveyDistance(tick));
        var view = actor.surfaceSurvey();
        assertEquals(target, view.targetBlocks());
        assertEquals(0, view.netBlocks());
        assertEquals(0, view.bestNetBlocks());
        assertEquals(0, view.distanceWalked());
        assertEquals(0, view.sectorsVisited());
        assertEquals("seeking_surface", view.phase());
    }

    @Test void aNewFieldOrderOwesItsFullDistanceEvenAtAPreviouslyReachedTarget() throws Exception {
        begin(grant("first", 96), 0);
        walk(0, 96);
        assertTrue(actor.finishSurveyDistance(++tick));
        begin(grant("second", 96), 130);
        fresh(96);
        walk(130, 225);
        assertFalse(actor.finishSurveyDistance(tick));
        walk(226, 226);
        assertTrue(actor.finishSurveyDistance(++tick));
        assertEquals("second-field-1", actor.recentReceipts().getLast().id());
        assertEquals("completed", actor.recentReceipts().getLast().outcome());
    }

    @Test void aQueuedLavaOrderCannotSpendAnEarlierFieldOrModelReceipt() throws Exception {
        begin(grant("first", 96), 0);
        walk(0, 96);
        assertTrue(actor.finishSurveyDistance(++tick));
        var wood = new Task("wood", GATHER_WOOD, "logs", 4, null, true, "model");
        var direct = lava("direct", 96);
        send(false, wood, direct);
        begin(dispatch(), 226);
        finish("completed");
        assertSame(direct, actor.queuedTasks().getFirst());
        begin(dispatch(), 300);
        fresh(96);
        walk(300, 396);
        assertTrue(actor.finishSurveyDistance(++tick));
        send(true, lava("independent", 96));
        begin(dispatch(), 410);
        fresh(96);
    }

    @Test void replacingAFieldTripCannotDonatePartOfItsDistanceToAModelOrLaterFieldGrant() throws Exception {
        begin(grant("old", 96), 0);
        walk(0, 31);
        var direct = lava("direct", 96);
        send(true, direct);
        assertNull(actor.activeTask());
        begin(dispatch(), 31);
        fresh(96);
        walk(31, 102);
        assertEquals(71, actor.surfaceSurvey().netBlocks());
        assertEquals("surveying", actor.surfaceSurvey().phase());
        finish("partial");
        begin(grant("new", 32), 102);
        fresh(32);
    }

    @Test void aRetainedAliasAndLiveRevisionKeepDistanceButTheIndependentTailStartsFresh() throws Exception {
        var original = lava("first", 96);
        send(false, original);
        begin(dispatch(), 0);
        walk(0, 44);
        send(false, lava("alias", 96));
        assertSame(original, actor.activeTask());
        assertTrue(actor.queuedTasks().isEmpty());
        var revised = new Task("extend", EXPLORE, "lava_pool", 140, new BlockPos(-8, 65, 0), true, "model");
        send(true, revised);
        assertSame(revised, actor.activeTask());
        actor.requestSurfaceSurvey(revised, at(44));
        assertEquals(44, actor.surfaceSurvey().netBlocks());
        assertEquals(180, actor.surfaceSurvey().bearingDegrees());
        assertEquals(140, actor.surfaceSurvey().targetBlocks());
        var next = lava("next", 40);
        send(false, next);
        finish("partial");
        begin(dispatch(), 44);
        fresh(40);
    }

    @Test void anActualPauseKeepsTheSameClockAndIgnoresDistanceWalkedForOtherWork() throws Exception {
        var trip = lava("first", 96);
        send(false, trip);
        begin(dispatch(), 0);
        walk(0, 40);
        field("activeTicks").setInt(actor, 750);
        var survey = (SurfaceSurvey) field("survey").get(actor);
        assertEquals(650, survey.travelCredit(650));
        actor.pauseForMeal(++tick);
        var meal = new Task("local", SMELT, "raw_meat", 1, null, true, "local");
        begin(meal, 40);
        send(true, lava("renew", 96));
        assertSame(meal, actor.activeTask());
        finish("completed");
        assertSame(trip, actor.queuedTasks().getFirst());
        begin(dispatch(), 90);
        assertEquals(750, field("activeTicks").getInt(actor));
        assertEquals(650, survey.travelCredit(750));
        walk(90, 91);
        assertEquals(41, actor.surfaceSurvey().netBlocks());
    }

    @Test void fleeingCannotPayTheSurveyOrForgetTheDryApproach() throws Exception {
        var trip = grant("flight", 96);
        begin(trip, 0);
        walk(0, 35);
        field("escapedAt").setInt(actor, tick);
        field("escapeHeading").set(actor, new Vec3d(1, 0, 0));
        walk(36, 105);
        assertEquals(35, actor.surfaceSurvey().netBlocks());
        tick += 40;
        walk(105, 106);
        assertEquals(36, actor.surfaceSurvey().netBlocks());
        actor.pauseForMeal(++tick);
        begin(dispatch(), 106);
        assertEquals(36, actor.surfaceSurvey().netBlocks());
        finish("partial");
        begin(grant("next", 35), 106);
        fresh(35);
    }

    @Test void aDistanceRevisionWhilePausedKeepsTheOriginalBudgetUntilTheParentIsRetired() throws Exception {
        var old = lava("old", 96);
        send(false, old);
        begin(dispatch(), 0);
        walk(0, 40);
        field("activeTicks").setInt(actor, 120);
        actor.pauseForMeal(++tick);
        send(true, lava("longer", 144));
        begin(dispatch(), 32);
        assertEquals(120, field("activeTicks").getInt(actor));
        assertEquals(32, actor.surfaceSurvey().netBlocks(), "the detour returned eight blocks");
        assertEquals(144, actor.surfaceSurvey().targetBlocks());
        actor.pauseForMeal(++tick);
        send(true, new Task("logs", GATHER_WOOD, "logs", 3, null, true, "model"), lava("later", 144));
        begin(dispatch(), 33);
        finish("completed");
        begin(dispatch(), 37);
        fresh(144);
        assertEquals(0, field("activeTicks").getInt(actor));
    }

    @Test void aFoodCooldownBlocksDispatchBeforeTheLiveForagingProbe() throws Exception {
        var local = new Task("local", GATHER_FOOD, "food", 1, null, true, "local");
        begin(local, 0);
        finish("failed");
        var resolve = TaskRunner.class.getDeclaredMethod("resolveFieldTask", Task.class, ClientPlayerEntity.class,
            int.class, boolean.class);
        resolve.setAccessible(true);
        var food = new Task("field", GATHER_FOOD, "food", 6, null, true, "field");
        for (boolean preview : List.of(true, false))
            assertNull(resolve.invoke(actor, food, null, tick + 1, preview));
    }
}
