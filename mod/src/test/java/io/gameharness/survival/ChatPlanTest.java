package io.gameharness.survival;

import com.google.gson.JsonParser;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ChatPlanTest {
    private static ChatStep step(String kind, String target) { return new ChatStep(kind, target, 1, null); }

    @Test
    void aPrerequisiteOrAnOldReceiptCannotFinishADelivery() {
        var sender = UUID.randomUUID();
        var plan = new ChatPlan(sender, List.of(step("craft", "stone_pickaxe"), step("give", "stone_pickaxe")));
        var tasks = new PlayerTasks();
        var request = new PlayerTasks.Request(null, 1, PlayerTasks.After.RESUME, plan.speaker, plan, "");
        assertTrue(tasks.add(request, ignored -> 1));
        assertNull(tasks.complete(ignored -> 1, true));
        plan.expect("mine", true);
        plan.receipt("mine", "completed", "collected cobblestone");
        assertEquals("craft", plan.step().kind());
        plan.expect("craft", false);
        plan.receipt("old", "completed", "");
        assertEquals("craft", plan.step().kind());
        plan.receipt("craft", "completed", "");
        assertEquals("give", plan.step().kind());
        assertNull(tasks.complete(ignored -> 1, true));
        var nested = new PlayerTasks.Request(PlayerTasks.Job.STONE, 1, PlayerTasks.After.RESUME, sender, null, "");
        assertTrue(tasks.add(nested, ignored -> 0));
        tasks.cancel(ignored -> 0);
        assertSame(request, tasks.active().request);
        assertEquals(sender, tasks.active().request.plan().speaker);
        assertEquals("give", plan.step().kind());
        plan.expect("give", false);
        plan.receipt("give", "completed", "");
        assertNull(tasks.complete(ignored -> 1, false));
        assertSame(request, tasks.complete(ignored -> 1, true));
        assertNull(tasks.active());
    }

    @Test
    void explicitlyReturningToMainSkipsSuspendedWorkAfterSuccess() {
        var tasks = new PlayerTasks();
        tasks.add(new PlayerTasks.Request(PlayerTasks.Job.STONE, 2, PlayerTasks.After.RESUME, UUID.randomUUID(), null, ""), ignored -> 0);
        var plan = new ChatPlan(UUID.randomUUID(), List.of(step("give", "bread")));
        tasks.add(new PlayerTasks.Request(null, 1, PlayerTasks.After.MAIN, plan.speaker, plan, ""), ignored -> 0);
        plan.expect("handoff", false);
        plan.receipt("handoff", "completed", "");
        assertFalse(tasks.complete(ignored -> 0, true).stopAfter());
        assertNull(tasks.active());
    }

    @Test
    void failureDoesNotTriggerStopAfterOrCountAnUnconfirmedAction() {
        var plan = new ChatPlan(UUID.randomUUID(), List.of(step("place_block", "crafting_table")));
        var tasks = new PlayerTasks();
        tasks.add(new PlayerTasks.Request(null, 1, PlayerTasks.After.STOP, plan.speaker, plan, ""), ignored -> 0);
        plan.expect("place", false);
        plan.receipt("place", "failed", "unconfirmed");
        assertTrue(plan.failed());
        assertFalse(plan.done());
        assertNull(tasks.complete(ignored -> 1, true));
        assertEquals("unconfirmed", plan.failureCode());
    }

    @Test
    void malformedOrUnboundedInstructionsCannotReachTheMotor() {
        assertThrows(IllegalArgumentException.class, () -> step("command", "op"));
        assertThrows(IllegalArgumentException.class, () -> step("assist", "player"));
        assertThrows(IllegalArgumentException.class, () -> step("follow", "another_player"));
        assertThrows(IllegalArgumentException.class, () -> step("use_item", "/stop"));
        assertThrows(IllegalArgumentException.class, () -> step("hunt_entity", "player"));
        assertThrows(IllegalArgumentException.class, () -> new ChatStep("drop", "apple", 65, null));
        assertThrows(IllegalArgumentException.class, () -> step("navigate", "home"));
        var obj = JsonParser.parseString("""
            {"after":"resume","steps":[{"kind":"approach","target":"speaker","count":1},
              {"kind":"give","target":"food","count":2}]}
            """).getAsJsonObject();
        assertEquals(2, ChatStep.parse(obj).size());
        obj.getAsJsonArray("steps").get(0).getAsJsonObject().addProperty("kind", "follow");
        assertThrows(IllegalArgumentException.class, () -> ChatStep.parse(obj));
    }

    @Test
    void aDelayedPlanCanUseTheLastSightingButCannotReacquireAnExpiredOne() {
        var seen = new ChatPlan.Sighting(new net.minecraft.util.math.Vec3d(22, 65, 14), 9, "overworld", 120);
        var plan = new ChatPlan(UUID.randomUUID(), List.of(step("approach", "speaker")));
        assertTrue(seen.usable("overworld", 940));
        assertFalse(seen.usable("the_nether", 125));
        assertFalse(seen.usable("overworld", 3000));
        plan.observe(seen);
        assertEquals(120, plan.seenTick);
        assertEquals(seen.pos(), plan.lastSeen);
        plan.forget();
        plan.observe(seen);
        assertNull(plan.lastSeen);
    }

    @Test
    void aHandoffNeedsTheObservedStackAndTheRequestingPlayer() {
        var pickup = new PlayerPickup();
        pickup.begin(12, 2);
        pickup.animated(1, 12, 2);
        assertFalse(pickup.confirmed());
        pickup.observe(1);
        pickup.animated(2, 12, 2);
        assertFalse(pickup.confirmed());
        pickup.animated(1, 17, 2);
        assertFalse(pickup.confirmed());
        pickup.begin(12, 2);
        pickup.observe(5);
        pickup.animated(5, 12, 1);
        assertFalse(pickup.confirmed());
        pickup.begin(12, 2);
        pickup.observe(5);
        pickup.animated(5, 12, 2);
        assertTrue(pickup.confirmed());
        pickup.begin(12, 1);
        assertFalse(pickup.confirmed());
    }
}
