package io.gameharness.survival;

import java.util.List;
import java.util.UUID;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChatHuntTest {
    private final UUID speaker = UUID.randomUUID();
    private final ChatPlan plan = hunt("skeleton", null);
    private final Vec3d here = new Vec3d(64, 65, 10);

    private ChatPlan hunt(String species, Integer bearing) {
        return new ChatPlan(speaker, List.of(new ChatStep("hunt_entity", species, 1, null, bearing)));
    }

    @Test void replacingFollowWithAnAttackDoesNotReinstateItWhenTheTargetIsLost() {
        var tasks = new PlayerTasks();
        var follow = new ChatPlan(speaker, List.of(new ChatStep("follow", "speaker", 1, null)));
        tasks.add(new PlayerTasks.Request(null, 1, PlayerTasks.After.RESUME, speaker, follow, ""), job -> 0);
        var decision = new ChatDecision(ChatDecision.Action.REPLACE, "Checking", "Done", null, 1, "resume",
            List.of(new ChatStep("hunt_entity", "zombie", 1, null)));
        assertEquals("no_request", WorldChat.apply(tasks, UUID.randomUUID(), decision, job -> 0));
        assertSame(follow, tasks.active().request.plan());
        assertNull(WorldChat.apply(tasks, speaker, decision, job -> 0));
        assertEquals("zombie", tasks.active().request.plan().step().target());
        tasks.cancel(job -> 0);
        assertNull(tasks.active());
        assertEquals("no_request", WorldChat.apply(tasks, speaker, decision, job -> 0));
    }

    @Test void theChatBridgeDeliversAnExactSearchBearingAndRejectsBadHints() {
        var raw = com.google.gson.JsonParser.parseString("""
            {"action":"plan","job":"none","reply":"Checking","onComplete":"Done","after":"resume",
             "count":1,"goalRevision":0,"workRevision":1,"life":1,"dimension":"minecraft:overworld",
             "steps":[{"kind":"hunt_entity","target":"skeleton","count":1,"bearing":180,"x":null,"y":null,"z":null}]}
            """).getAsJsonObject();
        var decision = StrategistBridge.parseChatReply(raw, 4).decision();
        assertEquals(180, decision.request(speaker).plan().step().bearing());
        raw.getAsJsonArray("steps").get(0).getAsJsonObject().addProperty("bearing", 181);
        assertEquals("invalid", StrategistBridge.parseChatReply(raw, 4).error());
    }

    @Test void threeFlickersInOneSecondKeepTheSameRequestAndDoNotCountAsKills() {
        var search = plan.hunt;
        search.start(here, 0, null);
        plan.expect("order", false);
        for (int tick : new int[]{2764, 2770, 2791}) {
            Vec3d seen = here.add(0, 0, tick % 5 + 2);
            search.sighted(42, seen, tick);
            var missing = search.search(here, null, tick + 1, true);
            assertNull(missing.failure());
            assertEquals(seen.add(0, 1, 0), missing.look());
            assertNull(missing.returnTo());
            assertTrue(search.preferred(42, tick + 1));
            assertFalse(search.preferred(23, tick + 1));
            assertFalse(plan.failed());
            assertEquals(0, plan.confirmedDefeats());
        }
        assertTrue(plan.defeated("skeleton"));
        plan.receipt("order", "completed", "");
        assertTrue(plan.done());
        assertFalse(plan.hunt.started());
    }

    @Test void directionIsRelativeToTheViewWhenTheMessageArrivedAndDoesNotInventAMob() {
        plan.hunt.start(here, 90, 180);
        var hint = plan.hunt.search(here, null, 2, true);
        assertTrue(hint.look().x > here.x + 5);
        assertNull(hint.returnTo());
        assertFalse(plan.hunt.recent(2));
        assertThrows(IllegalArgumentException.class, () -> hunt("spider", 181));
        assertThrows(IllegalArgumentException.class, () -> new ChatStep("give", "bread", 1, null, 30));
    }

    @Test void returnTowardTheRequestOnlyOnSafeGroundAndGiveUpStaleContact() {
        var origin = here.add(12, 0, 0);
        plan.hunt.start(origin, 0, null);
        assertNull(plan.hunt.search(here, null, 1, false).returnTo());
        assertNotNull(plan.hunt.search(here, null, 2, true).returnTo());
        plan.hunt.sighted(43, here.add(0, 0, 5), 3);
        assertFalse(plan.hunt.recent(94));
        var lead = plan.hunt.search(here, null, 94, true);
        assertEquals(76, lead.returnTo().getX());
        assertEquals(10, lead.returnTo().getZ());
    }

    @Test void anUnconfirmedSearchEndsWithAnHonestReasonRatherThanSuccess() {
        plan.hunt.start(here, 0, null);
        plan.hunt.sighted(5, here.add(0, 0, 3), 0);
        for (int i = 1; i < 400; i++) {
            var result = plan.hunt.search(here, null, i, true);
            if (result.failure() != null) {
                assertTrue(i > 90);
                assertEquals("hunt_lost", result.failure());
                assertEquals(0, plan.confirmedDefeats());
                return;
            }
        }
        fail("unbounded search");
    }

    @Test void directionsRefineAHuntWithoutStackingItAgainOrLosingThePreviousFollow() {
        var tasks = new PlayerTasks();
        var follow = new ChatPlan(speaker, List.of(new ChatStep("follow", "speaker", 1, null)));
        for (var p : List.of(follow, plan, hunt("skeleton", -90)))
            assertTrue(tasks.add(new PlayerTasks.Request(null, 1, PlayerTasks.After.RESUME, speaker, p, ""), j -> 0));
        assertSame(plan, tasks.active().request.plan());
        assertFalse(plan.sameHunt(hunt("zombie", null)));
        plan.hunt.start(here, 60, null);
        tasks.forgetHunts();
        assertFalse(plan.hunt.started());
        tasks.cancel(j -> 0);
        assertSame(follow, tasks.active().request.plan());
    }
}
