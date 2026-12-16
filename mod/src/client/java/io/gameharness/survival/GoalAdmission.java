package io.gameharness.survival;

import java.util.EnumSet;
import java.util.function.ToIntFunction;

/** Item milestones require new action in the attempt; reject inherited items before playing. */
final class GoalAdmission {
    private final EnumSet<PlayerTasks.Job> inherited = EnumSet.noneOf(PlayerTasks.Job.class);

    GoalAdmission(ToIntFunction<PlayerTasks.Job> inventory) {
        for (PlayerTasks.Job job : PlayerTasks.Job.values()) {
            if (!job.counted() && job != PlayerTasks.Job.NETHER_PORTAL && inventory.applyAsInt(job) > 0) {
                inherited.add(job);
            }
        }
    }

    boolean rejects(String goal, ToIntFunction<PlayerTasks.Job> inventory) {
        PlayerTasks.Job job = PlayerTasks.Job.named(goal);
        return job != null && inherited.contains(job) && inventory.applyAsInt(job) > 0;
    }
}
