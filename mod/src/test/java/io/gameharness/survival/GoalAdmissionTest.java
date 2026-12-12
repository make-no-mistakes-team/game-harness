package io.gameharness.survival;

import java.util.EnumMap;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GoalAdmissionTest {
    @Test
    void eachInheritedItemGoalIsRejectedWhileOtherTargetsRemainAvailable() {
        for (var job : PlayerTasks.Job.values()) {
            if (job.counted() || job == PlayerTasks.Job.NETHER_PORTAL) continue;
            ToIntFunction<PlayerTasks.Job> inventory = item -> item == job ? 1 : 0;
            var admission = new GoalAdmission(inventory);
            assertTrue(admission.rejects(job.id(), inventory));
            for (var alternative : PlayerTasks.Job.values()) {
                if (alternative != job) assertFalse(admission.rejects(alternative.id(), inventory));
            }
        }
    }

    @Test
    void newlyCraftedToolsAndCollectedDiamondsCanSupportALaterGoalChange() {
        var carried = new EnumMap<PlayerTasks.Job, Integer>(PlayerTasks.Job.class);
        ToIntFunction<PlayerTasks.Job> inventory = job -> carried.getOrDefault(job, 0);
        carried.put(PlayerTasks.Job.IRON_PICKAXE, 1);
        var admission = new GoalAdmission(inventory);
        carried.put(PlayerTasks.Job.STONE_PICKAXE, 1);
        carried.put(PlayerTasks.Job.DIAMOND, 1);
        assertFalse(admission.rejects("stone_pickaxe", inventory));
        assertFalse(admission.rejects("diamond", inventory));
        assertTrue(admission.rejects("iron_pickaxe", inventory));
        carried.remove(PlayerTasks.Job.IRON_PICKAXE);
        assertFalse(admission.rejects("iron_pickaxe", inventory));
    }
}
