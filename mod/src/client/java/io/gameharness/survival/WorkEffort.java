package io.gameharness.survival;

import com.google.gson.JsonObject;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Objects;
import net.minecraft.util.math.BlockPos;

/** Per-visit clocks. Job age counts dispatches, never elapsed time since an order
 * was accepted. Body and area history survive replacement, safety and idle time. */
final class WorkEffort {
    private static final class Job {
        int ticks, stall, credited;
        int lastAdvance = -1;
        String reason;
    }

    private final LinkedHashMap<String, Job> jobs = new LinkedHashMap<>();
    private final LinkedHashMap<BlockPos, Double> approaches = new LinkedHashMap<>();
    private final LinkedHashSet<BlockPos> steps = new LinkedHashSet<>();
    private final LinkedHashSet<BlockPos> cuts = new LinkedHashSet<>();
    private BlockPos area;
    private int bodyTick, regionTick, safetyTicks, ownerSince, now;
    private String owner = "idle";
    private Task foreground;
    private Task previousInput;

    WorkEffort(int start) {
        bodyTick = regionTick = ownerSince = now = start;
    }

    // Bound a control change to the actual preceding input. A new task
    // must not inherit another task's contact. Only measured progress
    // releases the body stall, even if a controller repeatedly replans.
    boolean reconsider(Task work, MotionProgress.Status motion, int tick) {
        if (work == null || work != previousInput || work != foreground || now != tick - 1
                || !"work".equals(owner)) return false;
        int still = now - bodyTick;
        return switch (motion) {
            case PINNED, GUARDED -> still >= 12;
            case CIRCLING -> still >= 24;
            default -> still >= 50;
        };
    }

    boolean bodyAdvanced() { return bodyTick == now; }
    boolean regionAdvanced() { return regionTick == now; }
    String owner() { return owner; }
    String workId() { return foreground == null ? null : foreground.id(); }

    // Motion and cuts settle from the preceding input. Only fresh physical
    // evidence earns credit, even when the name of the order has changed.
    boolean observe(int tick, Task dispatched, Task active, boolean safety, boolean settling,
                    BlockPos feet, boolean supported, BlockPos cut, int credited, boolean gained) {
        now = tick;
        Task previous = previousInput;
        Job job = previous == null ? null : jobs.get(previous.id());
        boolean stepped = supported && remember(steps, feet);
        boolean cleared = cut != null && remember(cuts, cut);
        boolean closer = false;
        if (job != null && supported && previous.kind() == TaskKind.NAVIGATE && previous.pos() != null) {
            double distance = feet.getSquaredDistance(previous.pos());
            if (distance < approaches.getOrDefault(previous.pos(), distance)) {
                approaches.put(previous.pos(), distance);
                closer = true;
            }
        }
        boolean forward = stepped && job != null && active != null && active.id().equals(previous.id())
            && credited > job.credited;
        if (area == null && supported) area = feet;
        boolean newArea = stepped && area.getSquaredDistance(feet) >= 36;
        // A newly explored area or a real stock gain can justify the same
        // return trip again. A new task id cannot.
        if (newArea || gained) approaches.clear();
        if (newArea || closer || gained) {
            regionTick = tick;
            if (supported) area = feet;
        }
        if (stepped || closer || cleared || gained) bodyTick = tick;
        if (job != null) {
            // A stable stock delta can be late, unrelated to this job or an
            // alias. Leave it on the body clock, with a separate receipt.
            String advance = cleared ? "cut" : closer ? "toward_destination"
                : forward ? "expedition_credit" : stepped && previous.kind() != TaskKind.NAVIGATE
                    ? "new_footing" : null;
            if (advance != null) {
                job.stall = 0;
                job.lastAdvance = tick;
                job.reason = advance;
            }
        }

        Task input = safety || settling ? null : dispatched;
        if (input != null) {
            Job current = jobs.computeIfAbsent(input.id(), id -> new Job());
            if (jobs.size() > 32) jobs.pollFirstEntry();
            current.ticks++;
            current.stall++;
            current.credited = Math.max(current.credited, credited);
            if (input.kind() == TaskKind.NAVIGATE && input.pos() != null && supported) {
                approaches.merge(input.pos(), feet.getSquaredDistance(input.pos()), Math::min);
                if (approaches.size() > 64) approaches.pollFirstEntry();
            }
        }
        previousInput = input;
        if (safety) safetyTicks++;
        String next = safety ? "safety" : settling ? "settlement"
            : input != null && active != null && active.id().equals(input.id()) ? "work" : "idle";
        boolean changed = !next.equals(owner) || !Objects.equals(workId(), active == null ? null : active.id());
        if (changed) ownerSince = tick;
        foreground = active;
        owner = next;
        return changed;
    }

    private static boolean remember(LinkedHashSet<BlockPos> seen, BlockPos at) {
        if (!seen.add(at.toImmutable())) return false;
        if (seen.size() > 256) seen.removeFirst();
        return true;
    }

    // A receipt can concern an earlier job. Never use the foreground clock
    // as a substitute, nor assume the unobserved terminal tick was productive.
    void addHistory(String id, JsonObject out) {
        Job job = jobs.get(id);
        if (job == null) return;
        out.addProperty("effortThroughTick", now);
        out.addProperty("workTicks", job.ticks);
        out.addProperty("workStallTicks", job.stall);
        if (job.lastAdvance >= 0) {
            out.addProperty("lastAdvanceTick", job.lastAdvance);
            out.addProperty("lastAdvance", job.reason);
        }
    }

    JsonObject snapshot() {
        var view = new JsonObject();
        view.addProperty("owner", owner);
        view.addProperty("ownerTicks", now - ownerSince + 1);
        view.addProperty("safetyTicks", safetyTicks);
        view.addProperty("bodyStallTicks", now - bodyTick);
        view.addProperty("regionStallTicks", now - regionTick);
        view.addProperty("workTicks", 0);
        view.addProperty("workStallTicks", 0);
        if (foreground != null) {
            view.addProperty("workId", foreground.id());
            view.addProperty("workKind", foreground.kind().name().toLowerCase(Locale.ROOT));
            view.addProperty("workTarget", foreground.target());
            addHistory(workId(), view);
        }
        return view;
    }
}
