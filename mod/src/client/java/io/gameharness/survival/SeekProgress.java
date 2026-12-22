package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.Deque;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A detour can run its own resource search while the queued journey keeps
 * its original course, displacement and active travel budget. */
final class SeekProgress {
    final CaveJourney cave = new CaveJourney();
    private final ResourceExpedition journey = new ResourceExpedition();
    private final ResourceExpedition scout = new ResourceExpedition();
    private ResourceExpedition surface = scout;
    private Task owner;
    private boolean caveSearch;
    private TravelProgress.Budget paused;

    ResourceExpedition surface() { return surface; }

    void reset() {
        cave.reset();
        journey.reset();
        scout.reset();
        surface = scout;
        owner = null;
        paused = null;
    }

    // replaceQueue can revise the same model journey. An appended task
    // or a new field grant with a matching label is a separate search.
    void replaced(Task retained, Deque<Task> queue) {
        if (owner == null || owner == retained || queue.stream().anyMatch(t -> t == owner)) return;
        // A live lava order can change its distance or bearing in place,
        // including while a repair owns the hands. A field grant is separate.
        if (TaskPolicy.lavaSurvey(owner) && "model".equals(owner.source())) {
            Task revision = retained == null ? queue.peekFirst() : retained;
            if (TaskPolicy.lavaSurvey(revision) && "model".equals(revision.source())) {
                owner = revision;
                return;
            }
        }
        Task next = queue.peekFirst();
        boolean revision = retained == null && "model".equals(owner.source()) && ResourceExpedition.directed(next)
            && "model".equals(next.source()) && next.target().equals(owner.target());
        owner = revision ? next : null;
        paused = null;
    }

    boolean admit(Task task, Vec3d pos, boolean underground) {
        return admit(task, pos, underground, false);
    }

    // The dry survey has its own distance measure. It uses the same
    // physical owner and saved travel budget as an ordinary expedition.
    boolean startLava(Task task) {
        if (owner == task) return false;
        owner = task;
        paused = null;
        return true;
    }

    boolean admit(Task task, Vec3d pos, boolean underground, boolean ceiling) {
        if (ResourceExpedition.measured(task)) {
            if (owner == task) {
                // A side trip may end beneath a roof or out in daylight.
                underground = caveSearch;
            } else {
                cave.newOrder();
                journey.reset();
                paused = null;
                owner = task;
            }
            scout.reset();
            surface = journey;
            caveSearch = cave.admit(task, pos, underground, ceiling);
            return !caveSearch && surface.request(task, pos);
        }
        cave.pause();
        if (paused == null && "model".equals(task.source()) && !TaskPolicy.lavaSurvey(task)) owner = null;
        surface = scout;
        if (ResourceExpedition.supports(task)) return surface.request(task, pos);
        surface.pause();
        return false;
    }

    int begin(Task task, TravelProgress travel, BlockPos feet, int tick) {
        travel.begin(feet, task != null && task.kind() == TaskKind.NAVIGATE ? task.pos() : null, tick);
        if (paused == null || task != owner) return 0;
        var budget = paused;
        paused = null;
        return travel.resume(budget, feet);
    }

    void finish(Task work, TaskReceipt result, TravelProgress travel, int activeTicks) {
        cave.pause();
        if (ResourceExpedition.measured(work)) journey.pause();
        if (work != owner) return;
        if (result != null && "interrupted".equals(result.outcome())) paused = travel.budget(activeTicks);
        else if (TaskPolicy.lavaSurvey(work) || !"model".equals(work.source())) owner = null;
    }
}
