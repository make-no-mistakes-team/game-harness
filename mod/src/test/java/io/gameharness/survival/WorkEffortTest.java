package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class WorkEffortTest {
    private static final BlockPos HERE = new BlockPos(-77, 75, -60);
    private final WorkEffort effort = new WorkEffort(10_545);

    private Task toward(String id, BlockPos destination) {
        return new Task(id, TaskKind.NAVIGATE, "waypoint", 1, destination, true, "model");
    }

    @Test void proposeAnotherMethodOnlyForTheActualStalledOwner() {
        var job = toward("a", HERE.north(12));
        for (int tick=10545; tick<=10562; tick++)
            effort.observe(tick, job, job, false, false, HERE, true, null, 0, false);
        assertTrue(effort.reconsider(job,MotionProgress.Status.PINNED,10563));
        assertFalse(effort.reconsider(job,MotionProgress.Status.CLEAR,10563));
        assertFalse(effort.reconsider(toward("a",HERE.north(12)),MotionProgress.Status.PINNED,10563));
        assertFalse(effort.reconsider(job,MotionProgress.Status.PINNED,10564));
        effort.observe(10563,job,job,false,false,HERE.north(),true,null,0,false);
        assertFalse(effort.reconsider(job,MotionProgress.Status.PINNED,10564));
        for (int tick=10564; tick<=10624; tick++)
            effort.observe(tick, null, job, true, false, HERE.north(), true, null, 0, false);
        assertFalse(effort.reconsider(job,MotionProgress.Status.PINNED,10625));
    }

    private int count(String key) { return effort.snapshot().get(key).getAsInt(); }

    @Test void oldAreaStallSurvivesLongIdleAndAnUnrelatedNewJobStartsAtZero() {
        for (int tick = 10_545; tick < 11_320; tick++)
            effort.observe(tick, null, null, tick < 10_620, false, HERE, true, null, 0, false);
        var task = toward("new", HERE.north(12));
        for (int tick = 11_320; tick <= 11_325; tick++)
            effort.observe(tick, task, task, false, false, HERE, true, null, 0, false);
        assertEquals(780, count("regionStallTicks"));
        assertEquals(780, count("bodyStallTicks"));
        assertEquals(6, count("workTicks"));
        assertEquals(6, count("workStallTicks"));
        assertEquals(75, count("safetyTicks"));
        assertFalse(effort.snapshot().has("lastAdvanceTick"));
    }

    @Test void anIssuedCutCanSettleUnderDefenseButSafetyAndSettlementAreNotJobTime() {
        var task = toward("original", HERE.north(12));
        effort.observe(10_545, task, task, false, false, HERE, true, null, 0, false);
        effort.observe(10_546, null, task, true, false, HERE, true, HERE.north(), 0, false);
        assertEquals("safety", effort.owner());
        assertEquals(10_546, count("lastAdvanceTick"));
        assertEquals("cut", effort.snapshot().get("lastAdvance").getAsString());
        effort.observe(10_547, null, task, true, false, HERE.north(4), true, null, 0, false);
        effort.observe(10_548, task, task, false, true, HERE.north(5), true, null, 0, false);
        assertEquals(1, count("workTicks"));
        assertEquals(2, count("safetyTicks"));
        assertEquals(10_546, count("lastAdvanceTick"));
        effort.observe(10_549, task, task, false, false, HERE.north(5), true, null, 0, false);
        assertEquals(2, count("workTicks"));
        assertEquals(10_546, count("lastAdvanceTick"));
        effort.observe(10_550, task, task, false, false, HERE.north(6), true, null, 0, false);
        assertEquals(10_550, count("lastAdvanceTick"));
        assertEquals("toward_destination", effort.snapshot().get("lastAdvance").getAsString());
    }

    @Test void renamingTheSameRouteDoesNotRewardBouncingYetAWalkHomeCanEarnCredit() {
        var original = toward("a", HERE.east(10));
        effort.observe(10_545, original, original, false, false, HERE, true, null, 0, false);
        effort.observe(10_546, original, original, false, false, HERE.east(3), true, null, 0, false);
        var renamed = toward("b", HERE.east(10));
        for (int tick = 10_547; tick < 10_600; tick++)
            effort.observe(tick, renamed, renamed, false, false, tick % 2 == 0 ? HERE.east(3) : HERE,
                true, null, 0, false);
        assertEquals(53, count("regionStallTicks"));
        assertEquals(53, count("bodyStallTicks"));
        assertFalse(effort.snapshot().has("lastAdvanceTick"));
        var home = toward("home", HERE);
        effort.observe(10_600, home, home, false, false, HERE.east(3), true, null, 0, false);
        effort.observe(10_601, home, home, false, false, HERE, true, null, 0, false);
        assertEquals(0, count("regionStallTicks"));
        assertEquals(10_601, count("lastAdvanceTick"));
        assertEquals(2, count("workTicks"));
    }

    @Test void aDelayedGainIsBodyEvidenceAndDoesNotAdvanceTheNewJob() {
        var original = toward("old", HERE.east(10));
        var another = toward("new", HERE.west(10));
        effort.observe(10_545, original, original, false, false, HERE, true, null, 0, false);
        effort.observe(10_546, another, another, false, false, HERE, true, HERE.east(), 0, true);
        assertEquals(0, count("bodyStallTicks"));
        assertFalse(effort.snapshot().has("lastAdvanceTick"));
        effort.observe(10_547, another, another, false, false, HERE, true, HERE.east(), 0, false);
        assertEquals(1, count("regionStallTicks"));
        assertEquals(1, count("bodyStallTicks"));
        assertFalse(effort.snapshot().has("lastAdvanceTick"));
        var receipt = new JsonObject();
        effort.addHistory(original.id(), receipt);
        assertEquals(1, receipt.get("workTicks").getAsInt());
        assertEquals(10_546, receipt.get("lastAdvanceTick").getAsInt());
        assertEquals(10_547, receipt.get("effortThroughTick").getAsInt());
        var alias = new JsonObject();
        effort.addHistory("logical_alias", alias);
        assertTrue(alias.isEmpty());
    }

    @Test void freshDistanceCountersOnTheSameTwoTreadsDoNotAdvanceARepeatedProbe() {
        for (int tick = 10_545; tick <= 10_580; tick++) {
            var probe = new Task("trip-" + tick / 2, TaskKind.EXPLORE, "seek:ridge", 24, null, true, "model");
            effort.observe(tick, probe, probe, false, false, tick % 2 == 0 ? HERE : HERE.east(),
                true, null, tick % 2, false);
        }
        assertEquals(34, count("bodyStallTicks"));
        assertEquals(35, count("regionStallTicks"));
        assertFalse(effort.snapshot().has("lastAdvanceTick"));
    }
}
