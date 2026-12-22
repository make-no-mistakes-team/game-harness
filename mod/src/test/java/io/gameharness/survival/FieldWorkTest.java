package io.gameharness.survival;

import static io.gameharness.survival.FieldWork.When.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.FieldWork.Rule;
import io.gameharness.survival.PortalCaster.Quote;
import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

class FieldWorkTest {
    private final FieldWork fields = new FieldWork();
    private final Rule ore = new Rule(NEARBY, MINE_ORE, "iron", 5);
    private final Rule scout = new Rule(IDLE, EXPLORE_CAVE, "lava", -54);

    @Test void idleRecipesNeedAnActualHandoffAndLiveIngredients() {
        var ignition = new Rule(IDLE, CRAFT, "flint_and_steel", 1);
        assertThrows(IllegalArgumentException.class, () -> new Rule(NEARBY, CRAFT, "flint_and_steel", 1));
        assertThrows(IllegalArgumentException.class, () -> new Rule(IDLE, CRAFT, "torch", 32));
        fields.accept("finish", true, List.of(ignition));
        assertNull(fields.choose(false, true, BlockPos.ORIGIN, 10, t -> false, t -> t));
        assertNull(fields.choose(true, true, BlockPos.ORIGIN, 11, t -> false, t -> null));
        Task started = fields.choose(true, true, BlockPos.ORIGIN, 12, t -> false, t -> t);
        assertEquals(CRAFT, started.kind());
        assertEquals("flint_and_steel", started.target());
        assertEquals(12, fields.departureTick());
        assertNull(fields.choose(true, true, BlockPos.ORIGIN, 13, t -> false, t -> t));
    }

    @Test void aJumpDuringWorkDelaysDispatchWithoutLosingASeparateFoodReserve() {
        fields.accept("trees", true, List.of(new Rule(IDLE, GATHER_FOOD, "food", 8)));
        var busy = new TravelHandoff(BlockPos.ORIGIN, "", false, List.of(), true);
        java.util.function.Function<TravelHandoff,FieldWork.Conditions> conditions = here ->
            new FieldWork.Conditions(true, task -> false, task -> task, task -> here.refusal(task, null, null));
        var entry = fields.summary(false, false, conditions.apply(busy.forecast(false))).get(0).getAsJsonObject();
        assertFalse(entry.get("ready").getAsBoolean());
        assertTrue(entry.get("eligible").getAsBoolean());
        assertNull(fields.choose(true, BlockPos.ORIGIN, 10, conditions.apply(busy)));
        assertSame(busy, busy.forecast(true));
        var arrow = new TravelHandoff(BlockPos.ORIGIN, "", true, List.of(), true);
        assertFalse(fields.summary(false, false, conditions.apply(arrow.forecast(false)))
            .get(0).getAsJsonObject().get("eligible").getAsBoolean());
        var clear = new TravelHandoff(BlockPos.ORIGIN, "", false, List.of());
        assertEquals(GATHER_FOOD, fields.choose(true, BlockPos.ORIGIN, 12, conditions.apply(clear)).kind());
        assertNull(fields.choose(true, BlockPos.ORIGIN, 13, conditions.apply(clear)));
    }

    @Test void noIdleLoadFromAProspectiveDropOrMissingFuel() {
        var batch = new Rule(IDLE, SMELT, "raw_iron", 8);
        assertThrows(IllegalArgumentException.class, () -> new Rule(NEARBY, SMELT, "raw_iron", 8));
        assertThrows(IllegalArgumentException.class, () -> new Rule(IDLE, SMELT, "charcoal", 1));
        assertThrows(IllegalArgumentException.class, () -> new Rule(IDLE, SMELT, "sand", 65));
        fields.accept("find", true, List.of(ore, batch, scout));
        assertFalse(fields.waitingBatch(r -> false));
        assertNull(fields.choose(false, true, BlockPos.ORIGIN, 50, t -> false, t -> null));
        var pickup = fields.choose(false, true, BlockPos.ORIGIN, 55, t -> false, t -> t);
        assertEquals(MINE_ORE, pickup.kind());
        assertEquals(2, fields.summary().size());
        // A missing input leaves the permission unused and can't hold up the next option.
        assertEquals(EXPLORE_CAVE, fields.choose(true, true, BlockPos.ORIGIN, 75, t -> false, t -> null).kind());
        assertNull(fields.choose(true, true, BlockPos.ORIGIN, 76, t -> false, t -> null));
        assertTrue(fields.waitingBatch(r -> r.count() == 8));
        var cook = fields.choose(true, true, BlockPos.ORIGIN, 100, t -> false, t -> t);
        assertEquals("find-field-2", cook.id());
        assertEquals(SMELT, cook.kind());
        assertFalse(fields.pending());
        assertFalse(fields.canAppendIdle(List.of(batch), 90));
        fields.accept("new", false, List.of(batch));
        assertNull(fields.choose(true, true, BlockPos.ORIGIN, 140, t -> true, t -> fail("already satisfied")));
        assertFalse(fields.pending());
    }

    @Test void seeingOreBetweenTravelChecksPreservesAStandaloneSearchAcrossAShortVein() {
        var search = new Task("cave", EXPLORE_CAVE, "iron", 16, null, true, "model");
        var other = new Task("other", EXPLORE_CAVE, "coal", 16, null, true, "model");
        assertFalse(fields.handoffPending(search, 1));
        fields.accept("a", true, List.of(ore));
        assertFalse(fields.handoffPending(other, 2));
        assertTrue(fields.handoffPending(search, 7));
        assertTrue(fields.handoffPending(search, 14));
        assertFalse(fields.handoffPending(search, 17));
        var partial = fields.choose(false, true, BlockPos.ORIGIN, 15, t -> false, t -> t);
        fields.interrupted(search, partial);
        fields.finish(search, "replaced");
        fields.finish(partial, "partial");
        assertFalse(fields.filledSearch(search));
        assertFalse(fields.handoffPending(search, 20));
        fields.accept("b", false, List.of(ore));
        var full = fields.choose(false, true, BlockPos.ORIGIN, 50, t -> false, t -> t);
        fields.interrupted(search, full);
        fields.finish(full, "completed");
        assertFalse(fields.filledSearch(other));
        assertTrue(fields.filledSearch(search));
        assertFalse(fields.filledSearch(search));
    }

    @Test void checkAJustFundedLandmarkBeforeStartingTheNextCraft() {
        var permission = new Rule(NEARBY, CAST_PORTAL, "shore", 1);
        var trip = new Task("travel", NAVIGATE, "landmark", 6, BlockPos.ORIGIN, true, "model");
        var craft = new Task("craft", CRAFT, "oak_boat", 1, null, true, "model");
        assertTrue(FieldWork.travel(trip));
        assertFalse(FieldWork.travel(craft));
        assertFalse(FieldWork.travel(new Task("local", NAVIGATE, "return", 1, BlockPos.ORIGIN, true, "local")));
        fields.accept("a", true, List.of(scout, permission));
        assertNull(fields.choose(false, true, BlockPos.ORIGIN, 70, t -> false, t -> null));
        fields.finish(trip, "completed");
        assertTrue(fields.takeArrival());
        var next = fields.choose(false, true, BlockPos.ORIGIN, 71, t -> false, t -> t);
        assertEquals(CAST_PORTAL, next.kind());
        assertFalse(fields.takeArrival());
        fields.finish(trip, "completed");
        assertFalse(fields.takeArrival(), "idle work may not displace a queued craft");
        fields.accept("b", true, List.of(permission));
        fields.finish(trip, "replaced");
        assertFalse(fields.takeArrival());
        fields.finish(trip, "completed");
        fields.accept("c", true, null);
        assertFalse(fields.takeArrival(), "a replacement cancels the detour");
        assertNull(fields.choose(false, true, BlockPos.ORIGIN, 72, t -> false, t -> t));
    }

    @Test void noIdleWorkWithoutAnOrderAndNoResurrectionAfterConsumption() {
        assertNull(fields.choose(true, true, BlockPos.ORIGIN, 10, t -> false, t -> t));
        fields.accept("a", true, List.of(ore, scout));
        fields.accept("b", false, null);
        assertNull(fields.choose(false, true, BlockPos.ORIGIN, 20, t -> false, t -> null));
        var trip = fields.choose(false, true, BlockPos.ORIGIN, 25, t -> false, t -> t);
        assertEquals(MINE_ORE, trip.kind());
        assertEquals("a-field-1", trip.id());
        assertTrue(fields.limited(trip));
        assertFalse(FieldWork.travel(trip));
        assertFalse(fields.beyondReach(trip, BlockPos.ORIGIN.south(9), 120));
        assertTrue(fields.beyondReach(trip, BlockPos.ORIGIN.west(25), 120));
        assertTrue(fields.beyondReach(trip, BlockPos.ORIGIN, 625));
        assertNull(fields.choose(false, true, BlockPos.ORIGIN, 30, t -> false, t -> t));
        var fallback = fields.choose(true, true, BlockPos.ORIGIN, 45, t -> false, t -> null);
        assertEquals(EXPLORE_CAVE, fallback.kind());
        assertFalse(fields.limited(fallback));
        assertFalse(fields.pending());
        fields.accept("c", false, List.of(ore));
        assertNull(fields.choose(true, true, BlockPos.ORIGIN, 60, t -> true, t -> fail("already funded")));
        assertFalse(fields.pending());
    }

    @Test void aDelayedReplacementCannotCancelAnUnseenExcursion() {
        var ledger = new OrderLedger();
        var queue = new ArrayDeque<Task>();
        fields.accept("a", false, List.of(ore));
        var trip = fields.choose(false, true, BlockPos.ORIGIN, 45, t -> false, t -> t);
        var search = new Task("later", EXPLORE, "lava", 0, null, true, "model");
        assertTrue(FieldWork.travel(search));
        assertFalse(ledger.admit(trip, false, queue, List.of(search), true, Set.of(), 40, 50, t -> false,
            receipt -> fail("unexpected receipt")).admission().accepted());
        assertTrue(queue.isEmpty());
        assertTrue(ledger.admit(trip, false, queue, List.of(search), true, Set.of(trip.id()), 50, 55,
            t -> false, receipt -> {}).admission().accepted());
        assertEquals(search, queue.peekFirst());
        fields.accept("b", true, List.of(scout));
        fields.accept("c", true, null);
        assertFalse(fields.pending());
        fields.accept("d", false, List.of(ore));
        fields.accept("e", false, List.of());
        assertFalse(fields.pending());
        assertThrows(IllegalArgumentException.class, () -> new Rule(NEARBY, USE_ITEM, "water_bucket", 1));
        assertThrows(IllegalArgumentException.class, () -> new Rule(NEARBY, EXPLORE_CAVE, "iron", -45));
    }

    @Test void aFallbackChosenWhileAirborneCanYieldToReserveWorkAfterLanding() {
        var fallback = new Task("l", EXPLORE, "surface", 12, null, true, "local");
        var model = new Task("m", EXPLORE, "surface", 12, null, true, "model");
        var fields = new FieldWork();
        fields.accept("a", true, List.of(new Rule(FieldWork.When.IDLE, GATHER_FOOD, "food", 8)));
        assertTrue(FieldWork.travel(fallback));
        assertFalse(FieldWork.unassigned(model, true));
        assertFalse(FieldWork.unassigned(fallback, false));
        assertFalse(FieldWork.unassigned(new Task("l", DIG_DOWN, "Y", 1, null, true, "local"), true));
        assertNull(fields.choose(false, true, BlockPos.ORIGIN, 10, t -> false, t -> t));
        var action = fields.choose(FieldWork.unassigned(fallback, true), true, BlockPos.ORIGIN, 15, t -> false, t -> t);
        assertEquals(GATHER_FOOD, action.kind());
        assertFalse(fields.pending());
    }

    @Test void decisionsUseTheRemainingPriceAndThePermittedMethod() {
        var stranded = new Quote(false, false, true, "mold", "need another source", 0, 0, 2, 1, 0,
            false, false, false, BlockPos.ORIGIN, false);
        assertFalse(PortalOptions.startable(stranded));
        var frontier = new Quote(true, false, false, "mold", "need 2 supports", 11, 2, 10, 0, 0,
            false, false, false, BlockPos.ORIGIN, false);
        var frame = new Quote(true, true, true, "frame", "resume paid site", 2, 0, 0, 0, 0,
            false, false, false, BlockPos.ORIGIN, false);
        var options = new PortalOptions(80, frontier, frame, null, 9);
        assertNull(options.choose("shore"));
        assertEquals("frame", options.choose("either"));
        assertEquals("frame", options.choose("frame"));
        var brief = new com.google.gson.JsonObject();
        options.describe(brief);
        assertTrue(brief.get("lavaPoolObserved").getAsBoolean());
        assertFalse(brief.getAsJsonObject("casting").get("ready").getAsBoolean());
        assertEquals(2, brief.getAsJsonObject("casting").get("needSupports").getAsInt());
        assertTrue(brief.getAsJsonObject("frame").get("inProgress").getAsBoolean());
        assertNull(PortalOptions.EMPTY.choose("either"));
    }
}
