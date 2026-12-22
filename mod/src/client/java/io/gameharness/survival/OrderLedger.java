package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Actor-thread ownership of logical model orders. The runner executes one physical
 * task per job. Slots bind directly to that job, never through another alias.
 */
final class OrderLedger {
    record Disposition(String id, String status, String workId, String reason) {}
    record Admission(boolean accepted, String reason, List<Disposition> dispositions) {
        boolean addsOrders() {
            return dispositions.stream().anyMatch(d -> "waiting".equals(d.status) || "retained".equals(d.status));
        }
    }
    record Change(Admission admission, boolean replacing, Task retained, Task refill) {}
    @FunctionalInterface interface Guard {
        String refusal(List<Task> jobs, boolean replacing, List<Disposition> slots);
    }
    private record Slot(Task request, String workId) {}
    private record Finished(Task task, TaskReceipt receipt) {}

    private static final int MAX_PENDING = 8;
    private static final int MAX_SLOTS = 2 * (MAX_PENDING + 1);
    private static final int HISTORY = 32;

    private List<Slot> slots = new ArrayList<>();
    private final Set<String> paused = new HashSet<>();
    private final Deque<Finished> recent = new ArrayDeque<>();
    // There is at most one foreground owner. Retirement removes its logical
    // slots immediately, but the skill may still observe a pending effect.
    private Task settling;
    private Finished partialSearch;
    private int lostThrough = -1;

    List<Disposition> liveOrders() {
        return slots.stream().map(slot -> new Disposition(slot.request.id(),
            slot.request.id().equals(slot.workId) ? "waiting" : "retained", slot.workId, "")).toList();
    }

    List<TaskReceipt> executionReceipts() {
        return recent.stream().map(Finished::receipt).filter(r -> !"replaced".equals(r.outcome())).toList();
    }

    void clear() {
        partialSearch = null;
        slots.clear();
        paused.clear();
        recent.clear();
        settling = null;
        lostThrough = -1;
    }

    // Only the last physical search may carry a conditional follow-on.
    // A logical alias, an unstarted child behind a prerequisite and a
    // superseded action settling late are not evidence of this outcome.
    Task finalSearch(String id) {
        Task work = null;
        for (Slot slot : slots) {
            if (!slot.workId.equals(id)) return null;
            if (slot.request.id().equals(id)) work = slot.request;
        }
        return isSearch(work) ? work : null;
    }

    private static boolean isSearch(Task work) {
        return work != null && (work.kind() == TaskKind.EXPLORE || work.kind() == TaskKind.EXPLORE_CAVE);
    }

    Task partialSince(String id, int basis) {
        return partialSearch != null && partialSearch.receipt.id().equals(id)
            && partialSearch.receipt.tick() > Math.max(basis, lostThrough)
            ? partialSearch.task : null;
    }

    void forgetPartial() { partialSearch = null; }

    static Change decline(List<Task> tasks, String reason) {
        var decisions = tasks.stream().map(t -> new Disposition(t.id(), "declined", "", reason)).toList();
        return new Change(new Admission(false, reason, decisions), false, null, null);
    }

    private static boolean model(Task task) { return "model".equals(task.source()); }

    private static boolean individual(Task task) {
        return switch (task.kind()) {
            case EYE, USE_ITEM, INTERACT_BLOCK, PLACE_BLOCK, CLEAR_BLOCK, CAMP, ENGAGE, BARTER, TRADE,
                 HUNT_ENTITY, COLLECT_DROPS, BUILD_SHELTER -> true;
            default -> false;
        };
    }

    private static boolean sameBatch(Task a, Task b) {
        if (a.safeMode() != b.safeMode() || !Objects.equals(a.pos(), b.pos())) return false;
        if (a.kind() == TaskKind.CRAFT && b.kind() == TaskKind.CRAFT)
            return Objects.equals(a.target(), b.target());
        return TaskRunner.sameSmelt(a, b);
    }

    // Neither the excavation preference nor a rewritten count changes one
    // click. A different explicit block is a different target.
    private static boolean sameAction(Task a, Task b) {
        // Changing the reserve cannot turn a delayed duplicate into another search.
        if (EyeSearch.searching(a) && EyeSearch.searching(b) || EndActivation.overlap(a, b)) return true;
        if (a.kind() == TaskKind.TRADE && b.kind() == TaskKind.TRADE) return true;
        return a.kind() == b.kind()
            && VanillaRecipeCatalog.stripNamespace(a.target()).equalsIgnoreCase(VanillaRecipeCatalog.stripNamespace(b.target()))
            && (Objects.equals(a.pos(), b.pos()) || a.kind() == TaskKind.BARTER
                || a.kind() == TaskKind.EYE && "locate".equals(a.target()));
    }

    // Only the adjacent job can absorb a quota. Another job may consume its
    // output or move away from the destination. Never move a child before its parent.
    private static Task append(List<Task> jobs, Task request) {
        if (request.prerequisite() == null && !individual(request) && !jobs.isEmpty()) {
            int index = jobs.size() - 1;
            // Clearing room doesn't restart an interrupted journey.
            if (request.kind() == TaskKind.EXPLORE_CAVE || request.kind() == TaskKind.DIG_DOWN
                    || request.kind() == TaskKind.EXPLORE || request.kind() == TaskKind.NAVIGATE) {
                while (index > 0 && jobs.get(index).kind() == TaskKind.CLEAR_INVENTORY) index--;
            }
            Task tail = jobs.get(index);
            if (model(tail) && tail.prerequisite() == null) {
                if (TaskPolicy.sameWork(tail, request)) return tail;
                if (sameBatch(tail, request)) {
                    if (tail.count() >= request.count()) return tail;
                    Task expanded = new Task(tail.id(), tail.kind(), tail.target(), request.count(),
                        tail.pos(), tail.safeMode(), tail.source());
                    jobs.set(index, expanded);
                    return expanded;
                }
            }
        }
        jobs.add(request);
        return request;
    }

    private Finished since(Task request, int basis) {
        for (var it = recent.descendingIterator(); it.hasNext();) {
            Finished finished = it.next();
            if (finished.receipt.tick() <= basis) break;
            Task work = finished.task;
            if (individual(request)) {
                if (sameAction(work, request)) return finished;
            } else if (TaskPolicy.sameWork(work, request)
                    || work.count() >= request.count() && sameBatch(work, request)) {
                return finished;
            }
        }
        return null;
    }

    // The first physical model job may already be queued behind other work.
    // A paused job can also be behind a promoted model pick.
    private int resumeIndex(List<Task> live, Task first) {
        boolean firstModel = true;
        for (int i = 0; i < live.size(); i++) {
            Task work = live.get(i);
            if (!model(work)) continue;
            if ((firstModel || paused.contains(work.id())) && TaskPolicy.sameWork(work, first)) return i;
            firstModel = false;
        }
        return -1;
    }

    // A real interruption keeps the parent, the detour and its repairs.
    // An idle trip ahead of an unstarted order never interrupted that order.
    // Drop the trip and its helpers, preserving any prerequisites of the order.
    private int resumeFrom(List<Task> live, int resume) {
        if (paused.contains(live.get(resume).id())) return 0;
        for (int i = resume - 1; i >= 0; i--) {
            Task earlier = live.get(i);
            if ("field".equals(earlier.source()) || FieldWork.observation(earlier)) return i + 1;
        }
        return 0;
    }

    private boolean validRequests(List<Task> requests, List<Task> live) {
        var ids = new HashSet<String>();
        if (settling != null) ids.add(settling.id());
        for (Task task : live) ids.add(task.id());
        for (Slot slot : slots) ids.add(slot.request.id());
        String previous = null;
        for (Task task : requests) {
            if (!model(task) || task.id() == null || task.id().isBlank() || !ids.add(task.id())
                    || task.prerequisite() != null && !task.prerequisite().equals(previous)) return false;
            previous = task.id();
        }
        return true;
    }

    /**
     * Build a candidate first. No queue, slot, preference or receipt changes on refusal.
     * During handoff, the old owner can still be settling a paid action.
     * It cannot accept new work or release a second use.
     */
    Change admit(Task owner, boolean retiring, Deque<Task> queue, List<Task> requests, boolean replace,
                 Set<String> seenIds, int basis, int tick, Predicate<Task> satisfied, Consumer<TaskReceipt> receipt) {
        return admit(owner, retiring, queue, requests, replace, seenIds, basis, tick, satisfied, receipt,
            (jobs, replacing, slots) -> "");
    }

    Change admit(Task owner, boolean retiring, Deque<Task> queue, List<Task> requests, boolean replace,
                 Set<String> seenIds, int basis, int tick, Predicate<Task> satisfied, Consumer<TaskReceipt> receipt,
                 Guard guard) {
        Task active = retiring ? null : owner;
        if (requests.size() > 5) return decline(requests, "too many orders");
        var live = new ArrayList<Task>();
        if (active != null) live.add(active);
        live.addAll(queue);
        // A newly authorized quota can still be using an older physical handle.
        if (replace && seenIds != null && (live.stream().anyMatch(t -> (model(t) || "field".equals(t.source()))
                && !seenIds.contains(t.id()))
                || slots.stream().anyMatch(s -> !seenIds.contains(s.request.id()))))
            return decline(requests, "replacement would remove unseen work");
        if (!validRequests(requests, live)) return decline(requests, "invalid order identity or prerequisite");

        var dispositions = new ArrayList<Disposition>();
        var terminals = new ArrayList<TaskReceipt>();
        var pending = new ArrayList<Task>();
        boolean blocked = false;
        boolean continuingAction = false;
        for (Task task : requests) {
            String reason = task.prerequisite() != null && blocked ? "preceding order blocked" : null;
            boolean prefix = pending.isEmpty();
            Finished prior = since(task, basis);
            boolean met = false;
            if (reason == null && individual(task)) {
                if (prior != null || basis < lostThrough) {
                    reason = "review prior action before repeating";
                } else if (pending.stream().anyMatch(t -> EndActivation.overlap(t, task))
                        || live.stream().anyMatch(t -> EndActivation.overlap(t, task))
                            && !(replace && prefix && resumeIndex(live, task) >= 0)) {
                    reason = "review existing frame use before another activation";
                } else if ((task.kind() == TaskKind.BARTER || task.kind() == TaskKind.TRADE)
                        && (pending.stream().anyMatch(t -> t.kind() == task.kind())
                        || live.stream().anyMatch(t -> t.kind() == task.kind())
                            && !(replace && prefix && resumeIndex(live, task) >= 0))) {
                    // A revised sighting, interrupted order or queued retry must
                    // never open another budget before seeing the first result.
                    reason = task.kind() == TaskKind.TRADE ? "review the Fletcher receipt before another purchase"
                        : "review existing barter before offering more gold";
                } else if (owner != null && sameAction(owner, task) && !continuingAction) {
                    // A replacement may retain the active order and explicitly
                    // authorize another ordinal. Appending a possible retry is ambiguous.
                    continuingAction = active != null && model(active) && replace && prefix
                        && TaskPolicy.sameWork(active, task);
                    if (!continuingAction) reason = "equivalent action still in progress";
                }
            } else if (reason == null && prefix && prior != null && resumeIndex(live, task) < 0) {
                // A failed or partial receipt cannot stand in for the requested result.
                // A consumed quota needs a fresh order or an intervening production step.
                boolean completed = "completed".equals(prior.receipt.outcome());
                boolean search = task.kind() == TaskKind.EXPLORE || task.kind() == TaskKind.EXPLORE_CAVE;
                met = completed && search || satisfied.test(task);
                boolean freshBank = task.kind() == TaskKind.FILL_WATER && !completed
                    && !Objects.equals(prior.task.pos(), task.pos());
                if (!met && !freshBank) reason = "prior " + prior.receipt.outcome() + ", result not confirmed now";
            }
            blocked = reason != null;
            if (!met && !blocked) {
                pending.add(task);
                continue;
            }
            String detail = met ? "confirmed now" : reason;
            dispositions.add(new Disposition(task.id(), met ? "satisfied" : "blocked",
                prior == null ? "" : prior.task.id(), detail));
            terminals.add(result(task, met ? "completed" : "blocked", detail, tick));
        }

        boolean replacing = replace && !pending.isEmpty();
        var jobs = new ArrayList<Task>();
        var next = new ArrayList<Slot>();
        boolean keepActive = active != null;
        Task retained = null;
        if (!replacing) {
            jobs.addAll(live);
            next.addAll(slots);
        } else {
            Task first = pending.getFirst();
            int resume = resumeIndex(live, first);
            if (resume >= 0) {
                jobs.addAll(live.subList(resumeFrom(live, resume), resume + 1));
                retained = live.get(resume);
            }
            // Field jobs have no logical slot to retire below.
            for (Task work : live) {
                if ("field".equals(work.source()) && !jobs.contains(work))
                    terminals.add(result(work, "replaced", "field work retired by replacement", tick));
            }
            for (Slot slot : slots) {
                if (jobs.stream().anyMatch(t -> t.id().equals(slot.workId))) {
                    next.add(slot);
                } else {
                    String reason = "order retired before a physical result was confirmed";
                    dispositions.add(new Disposition(slot.request.id(), "superseded", slot.workId, reason));
                    terminals.add(result(slot.request, "replaced", reason, tick));
                }
            }
            // Retaining the queued job's ID does not keep its former
            // foreground owner or let the new job skip normal dispatch.
            keepActive = active != null && (retained != null ? jobs.getFirst() == active : model(active)
                && (TaskPolicy.lavaSurvey(active) && TaskPolicy.lavaSurvey(first)
                    || sameBatch(active, first) && (active.kind() == TaskKind.SMELT || CraftBatch.picks(active))));
        }

        Task refill = null;
        for (Task task : pending) {
            Task work = task == pending.getFirst() && retained != null ? retained : append(jobs, task);
            boolean shared = work != task;
            if (!replace && task == requests.getFirst() && !shared && task.kind() == TaskKind.FILL_WATER)
                refill = task;
            next.add(new Slot(task, work.id()));
            dispositions.add(new Disposition(task.id(), shared ? "retained" : "waiting", work.id(), ""));
        }

        // Check all grants against the resulting physical work before making
        // any changes. A satisfied or aliased ordinal is not a new job.
        String refusal = guard.refusal(List.copyOf(jobs), replacing, List.copyOf(dispositions));
        if (!refusal.isEmpty()) return decline(requests, refusal);
        Task head = keepActive ? jobs.removeFirst() : null;
        // Local overlays have their own bounded skills. Never truncate a repair to make room.
        if (next.size() > MAX_SLOTS || jobs.stream().filter(OrderLedger::model).count() > MAX_PENDING)
            return decline(requests, "order capacity exceeded");

        // Return each submitted ordinal first, followed by any retired ids.
        var ordinal = new HashMap<String, Integer>();
        for (int i = 0; i < requests.size(); i++) ordinal.put(requests.get(i).id(), i);
        dispositions.sort(Comparator.comparingInt(d -> ordinal.getOrDefault(d.id(), requests.size())));

        queue.clear();
        queue.addAll(jobs);
        if (!pending.isEmpty()) partialSearch = null;
        if (replacing && active != null && head == null && (model(active) || "field".equals(active.source())))
            settling = active;
        slots = next;
        paused.removeIf(id -> slots.stream().noneMatch(s -> s.workId.equals(id)));
        terminals.forEach(receipt);
        return new Change(new Admission(true, "", List.copyOf(dispositions)), replacing, head, refill);
    }

    private static TaskReceipt result(Task task, String outcome, String detail, int tick) {
        boolean blind = "blind".equals(outcome);
        return new TaskReceipt(task.id(), task.kind().name().toLowerCase(java.util.Locale.ROOT),
            task.target(), blind ? "partial" : outcome, detail, tick, blind ? "blind" : "");
    }

    /** Return the physical result so detours and their parents see the same interruption. */
    TaskReceipt finish(Task work, Deque<Task> queue, String outcome, String detail, int tick,
                Predicate<Task> satisfied, Consumer<TaskReceipt> receipt) {
        // An unassigned look is neither an execution attempt nor evidence for
        // a delayed survey order. Do not evict paid receipts with idle ticks.
        if (FieldWork.observation(work)) return null;
        boolean retired = work.equals(settling);
        if (model(work) && !retired && slots.stream().noneMatch(s -> s.workId.equals(work.id()))) return null;
        if (queue.stream().anyMatch(t -> t.id().equals(work.id()))) {
            if (model(work)) paused.add(work.id());
            TaskReceipt pause = result(work, "interrupted", detail, tick);
            receipt.accept(pause);
            return pause;
        }
        paused.remove(work.id());
        TaskReceipt physical = result(work, outcome, retired ? "settled after retirement, " + detail : detail, tick);
        if (!"replaced".equals(outcome) || individual(work)) {
            if (recent.size() == HISTORY) lostThrough = recent.removeFirst().receipt.tick();
            recent.addLast(new Finished(work, physical));
        }
        if (retired) {
            settling = null;
            if (!"replaced".equals(outcome)) receipt.accept(physical);
            return physical;
        }
        if (!model(work)) {
            if ("field".equals(work.source())) partialSearch = null;
            receipt.accept(physical);
            return physical;
        }
        // Every explicit edge goes to an earlier ordinal. One forward scan also
        // covers children of aliases when the physical job has a different id.
        var failed = new HashSet<String>();
        partialSearch = null;
        for (var it = slots.iterator(); it.hasNext();) {
            Slot slot = it.next();
            Task request = slot.request;
            boolean cancelled = failed.contains(request.prerequisite());
            if (!cancelled && !work.id().equals(slot.workId)) continue;
            it.remove();
            String verdict = outcome;
            String why = detail;
            if (cancelled) {
                verdict = "blocked";
                why = "prerequisite " + request.prerequisite() + " failed";
            } else if (request.count() < work.count() && satisfied.test(request)) {
                verdict = "completed";
                why = "confirmed smaller quota from " + work.id();
            }
            TaskReceipt settled = result(request, verdict, why, tick);
            receipt.accept(settled);
            if (work.id().equals(request.id()) && isSearch(work) && "partial".equals(settled.outcome()))
                partialSearch = new Finished(work, settled);
            switch (verdict) {
                case "failed", "blocked", "refused", "timeout" -> failed.add(request.id());
            }
        }
        if (!failed.isEmpty()) queue.removeIf(t -> failed.contains(t.id()));
        if (!slots.isEmpty()) partialSearch = null;
        return physical;
    }
}
