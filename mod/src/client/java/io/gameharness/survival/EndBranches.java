package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.Deque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.Block;
import net.minecraft.util.math.BlockPos;

/** Each option belongs to one physical job. A selected trip can have its
 * own explicit options, never the unused alternatives of its parent. */
final class EndBranches {
    record Rule(String job, String when, Task next, Block landmark, BlockPos landing, List<Rule> after) {
        Rule(String job, String when, Task next) { this(job, when, next, null, null, List.of()); }
        Rule {
            after = List.copyOf(after);
            for (var child : after) {
                if (!child.after.isEmpty() || !child.job.equals(next.id()) || child.next.id().equals(job)
                        || child.repeats(next) || "blind".equals(child.when)
                            && (!ResourceExpedition.directed(next) || LocalObservation.EXITS.equals(next.target())))
                    throw new IllegalArgumentException("invalid second departure");
            }
            var point = next.pos();
            boolean valid = switch (next.kind()) {
                case SEARCH_ROOMS -> point == null && next.count() == 1 && "portal_room:probe".equals(next.target());
                case NAVIGATE -> point != null && next.count() >= 1 && next.count() <= 64;
                case EXPLORE -> LocalObservation.EXITS.equals(next.target())
                    ? point == null && (next.count() == 4 || next.count() == 8 || next.count() == 12)
                    : ResourceExpedition.directed(next) && next.count() >= 1 && next.count() <= 512
                    && !next.target().replaceFirst("^seek:(surface:|underground:)?", "").isBlank();
                default -> false;
            };
            if (!valid || job.isBlank() || next.id().equals(job) || next.prerequisite() != null
                    || !"field".equals(next.source()) || next.target().isBlank() || next.target().length() > 85
                    || point != null && (Math.abs((long) point.getX()) > 30_000_000
                        || Math.abs((long) point.getZ()) > 30_000_000 || Math.abs((long) point.getY()) > 30_000_000)
                    || !Set.of("blind", "partial", "blocked", "success", "stopped").contains(when))
                throw new IllegalArgumentException("invalid outcome alternative");
        }

        boolean matches(String result) {
            return when.equals(result) || when.equals("stopped")
                && Set.of("blocked", "partial", "blind", "cancelledByParent").contains(result);
        }

        boolean repeats(Task other) {
            return next.kind() == other.kind() && Objects.equals(next.pos(), other.pos())
                && (next.kind() == TaskKind.NAVIGATE || next.target().equals(other.target()));
        }

        boolean overlaps(Rule other) { return job.equals(other.job) && when.equals(other.when) && repeats(other.next); }

        Rule withChildren(List<Rule> children) { return new Rule(job, when, next, landmark, landing, children); }

        Rule bind(Perception sight) {
            if (sight == null) return this;
            var children = after.stream().map(child -> child.bind(sight)).toList();
            if (next.kind() != TaskKind.NAVIGATE) return after.isEmpty() ? this : withChildren(children);
            var seen = sight.getObserved(next.pos());
            // Navigation requests a radius. A previously walked landing
            // inside it can justify returning to a distant landmark even
            // when the centre was water, lava or no longer in local memory.
            BlockPos direct = Perception.isSolidSupport(seen) ? next.pos().up() : next.pos();
            // Navigation uses a minimum 1.5-block arrival radius. Rounding
            // that down here loses a safe diagonal landing (sqrt(2) away).
            double radius = Math.max(1.5, next.count());
            BlockPos landing = LavaSurvey.tread(sight, direct) && LavaSearch.safeColumn(sight, direct)
                ? null : sight.stairs().visitedNear(next.pos(), (int) Math.ceil(radius),
                    p -> p.getSquaredDistance(next.pos()) <= radius * radius
                        && LavaSurvey.tread(sight, p) && LavaSearch.safeColumn(sight, p));
            return new Rule(job, when, next, seen == null ? null : seen.getBlock(), landing, children);
        }
    }

    /** Resolve an ordinal only in the candidate that created it. Old aliases
     * cannot stand in for today's physical work. A blocked one-shot has no
     * future result, so never transfer its fallback onto another job. */
    static List<Rule> resolve(List<Rule> offer, List<Task> requests, List<Task> jobs,
                              boolean replacing, List<OrderLedger.Disposition> slots) {
        if (offer == null || offer.isEmpty() || requests.isEmpty()) return offer;
        String id = requests.getLast().id();
        if (offer.stream().anyMatch(rule -> !rule.job().equals(id))) return offer;
        var slot = slots.stream().filter(d -> d.id().equals(id)).findFirst().orElse(null);
        if (slot == null) return offer;
        if ("blocked".equals(slot.status()) && replacing && slots.stream().anyMatch(d -> "waiting".equals(d.status())))
            return List.of();
        if (!"retained".equals(slot.status()) || jobs.isEmpty()) return offer;
        Task tail = jobs.getLast();
        if (!tail.id().equals(slot.workId()) || !TaskPolicy.sameWork(tail, requests.getLast())) return offer;
        return offer.stream().map(r -> new Rule(tail.id(), r.when, r.next, r.landmark, r.landing, r.after)).toList();
    }

    /** A permission to engage on a journey expires with that journey.
     * Its independent successor can still match the exact physical result. */
    boolean settledJourney(String job, int basis, List<Rule> offer) {
        return terminal != null && terminal.tick > basis && terminal.work.id().equals(job)
            && Encounter.travel(terminal.work) && offer != null
            && offer.stream().anyMatch(rule -> rule.job.equals(job) && rule.matches(terminal.result));
    }

    record Selection(List<Rule> rules, String notice) {}

    // A brand new independent order can stand on its own if some
    // contingencies are redundant. Never prune an existing job's list
    // during an amendment, or move an orphan option to a different job.
    static Selection independent(List<Rule> offer, Task newTail, Predicate<Rule> duplicatesField,
                                 Predicate<String> endedSinceBasis) {
        if (newTail == null || offer == null || offer.isEmpty())
            return new Selection(offer, "");
        var kept = new ArrayList<Rule>();
        var omitted = new java.util.LinkedHashSet<String>();
        for (var option : offer) {
            if (!newTail.id().equals(option.job)) {
                if (!endedSinceBasis.test(option.job)) return new Selection(offer, "");
                omitted.add("attached to a job that ended during planning");
                continue;
            }
            if ("blind".equals(option.when) && (!ResourceExpedition.directed(newTail)
                    || LocalObservation.EXITS.equals(newTail.target()))) {
                omitted.add("requiring a blind tunnel result from a different skill");
                continue;
            }
            if (option.repeats(newTail)) {
                omitted.add("repeating the final job");
                continue;
            }
            if (duplicatesField.test(option.withChildren(List.of()))) {
                omitted.add("duplicating field work");
                continue;
            }
            var children = new ArrayList<Rule>();
            for (var child : option.after) {
                if (child.repeats(newTail)) omitted.add("repeating the original approach after a departure");
                else if (duplicatesField.test(child)) omitted.add("duplicating field work after a departure");
                else children.add(child);
            }
            kept.add(children.size() == option.after.size() ? option : option.withChildren(children));
        }
        return new Selection(List.copyOf(kept), omitted.isEmpty() ? ""
            : "omitted alternative " + String.join(", ", omitted));
    }

    // A reply may be extending work that is still live or has just
    // finished. Keep the primary departure in either case. A child
    // repeating the original payment can be omitted without granting
    // a different route, an implicit clear, or a duplicate effect.
    Selection amendment(List<Rule> offer, List<Task> jobs, boolean replacing, int basis) {
        if (offer == null || offer.isEmpty() || replacing) return new Selection(offer, "");
        Task live = tail(null, jobs);
        Task parent = live != null ? live : terminal != null && terminal.tick > basis ? terminal.work : null;
        if (parent == null || offer.stream().anyMatch(rule -> !rule.job.equals(parent.id())))
            return new Selection(offer, "");
        var kept = new ArrayList<Rule>();
        boolean omitted = false;
        for (var option : offer) {
            var children = option.after.stream().filter(r -> !r.repeats(parent)).toList();
            omitted |= children.size() != option.after.size();
            kept.add(children.size() == option.after.size() ? option : option.withChildren(children));
        }
        return new Selection(List.copyOf(kept), omitted
            ? "omitted alternative repeating the original approach after a departure" : "");
    }

    private record Terminal(Task work, String result, int tick) {}
    private record Decision(Rule rule, String result, String reason, int tick) {}
    private List<Rule> rules = List.of();
    private Terminal terminal;
    private Decision last;
    private int revised = -1;
    private List<Rule> refused = List.of();
    private Task selectedRoom;
    private BlockPos heldAt;

    // The physical task itself is the capability. Copying its fields,
    // matching an ID or merely having an armed option is insufficient.
    boolean authorizesRoom(Task work) { return work != null && work == selectedRoom; }

    void clear() {
        heldAt = null;
        selectedRoom = null;
        rules = List.of();
        terminal = null;
        last = null;
        revised = -1;
        refused = List.of();
    }

    boolean pending() { return !rules.isEmpty(); }
    boolean ready() { return pending() && terminal != null; }
    boolean deferred() { return heldAt != null && ready(); }
    void supersedeHeld(int tick) {
        if (deferred()) close("skipped", "independent field work departed", tick);
    }
    List<Rule> rules() { return rules; }

    private static Task tail(Task owner, java.util.SequencedCollection<Task> jobs) {
        for (Task job : jobs.reversed()) if (!"local".equals(job.source())) return job;
        return owner != null && !"local".equals(owner.source()) ? owner : null;
    }

    String refusal(List<Rule> offer, boolean replacing, List<Task> jobs, int basis, boolean legacy, Task newTail) {
        if (offer == null) return "";
        if (basis < revised) return "outcome alternatives changed since observation";
        if (offer.isEmpty()) return "";
        if (legacy) return "search already has an if_partial alternative";
        Task parent = tail(null, jobs);
        if (parent == null) {
            if (replacing || terminal == null || terminal.tick <= basis || !jobs.stream().allMatch(FieldWork::observation)
                    || offer.stream().noneMatch(r -> r.matches(terminal.result)))
                return "no matching physical result since observation";
            parent = terminal.work;
            if (offer.stream().filter(r -> r.matches(terminal.result)).allMatch(this::alreadyRefused))
                return "no new approach after declined departure";
        }
        for (Rule rule : offer) {
            if (!rule.job.equals(parent.id())) return "outcome needs the final physical job, not an alias";
            if ("blind".equals(rule.when) && (!ResourceExpedition.directed(parent) || LocalObservation.EXITS.equals(parent.target())))
                return "only a directed survey can end blind";
            // Only a new physical job can stand on its own if we omit a repeat.
            // Never turn a revision of existing work into an implicit revocation.
            if (parent != newTail && rule.repeats(parent)) return "alternative repeats the same approach";
            for (var child : rule.after) {
                if (child.repeats(parent)) return "second departure repeats the original approach";
                if (jobs.stream().anyMatch(t -> t.id().equals(child.next.id())))
                    return "alternative identity already in use";
            }
            if (jobs.stream().anyMatch(t -> t.id().equals(rule.next.id())))
                return "alternative identity already in use";
        }
        return "";
    }

    // Only call after committing the validated itinerary. An independent
    // order outranks a previous conditional. An alias leaves the same tail.
    void revise(List<Rule> offer, boolean replacing, Task owner, Deque<Task> queue, int tick) {
        if (offer != null || replacing) heldAt = null;
        if (replacing) selectedRoom = null;
        Task tail = tail(owner, queue);
        if (tail != null || replacing) {
            terminal = null;
            refused = List.of();
        }
        if (offer != null || replacing) {
            rules = offer == null ? List.of() : offer;
            revised = tick;
            if (rules.isEmpty()) terminal = null;
            else if (terminal != null) match(tick);
        } else if (pending() && tail != null && !tail.id().equals(rules.getFirst().job)) {
            close("skipped", "independent work appended", tick);
        }
    }

    // Only the exact queued dependent can supply a skipped result. Never
    // manufacture it for an alias, a replacement or a changed visit.
    Task watchedTail(Deque<Task> queue) {
        if (queue.isEmpty() || !pending()) return null;
        var last = queue.getLast();
        return last.prerequisite() != null && rules.stream().anyMatch(r ->
            r.job.equals(last.id()) && r.when.equals("stopped")) ? last : null;
    }

    void finish(Task work, TaskReceipt receipt, Deque<Task> queue) {
        finish(work, receipt, queue, null);
    }

    void finish(Task work, TaskReceipt receipt, Deque<Task> queue, Task watched) {
        if (work == selectedRoom && !("interrupted".equals(receipt.outcome()) && queue.stream().anyMatch(t -> t == work)))
            selectedRoom = null;
        if ("local".equals(work.source()) || "interrupted".equals(receipt.outcome())) return;
        if (pending() && !rules.getFirst().job.equals(work.id())) {
            if (queue.stream().anyMatch(t -> rules.getFirst().job.equals(t.id()))) return;
            if (watched != null && watched.id().equals(rules.getFirst().job) && queue.isEmpty()
                    && Set.of("failed","blocked","refused","timeout").contains(receipt.outcome())) {
                terminal = new Terminal(watched, "cancelledByParent", receipt.tick());
                match(receipt.tick());
                return;
            }
            close("skipped", "parent retired without a result", receipt.tick());
        }
        String result = switch (receipt.outcome()) {
            case "completed" -> "success";
            case "partial" -> "blind".equals(receipt.reasonCode()) ? "blind" : "partial";
            case "failed", "timeout", "refused", "blocked" -> "blocked";
            default -> "";
        };
        terminal = result.isEmpty() || !queue.isEmpty() ? null : new Terminal(work, result, receipt.tick());
        if (!pending()) return;
        if (terminal == null) close("skipped", "no eligible terminal result", receipt.tick());
        else match(receipt.tick());
    }

    private boolean alreadyRefused(Rule rule) {
        return refused.stream().anyMatch(old -> old.job.equals(rule.job) && old.repeats(rule.next));
    }

    private void match(int tick) {
        var matching = rules.stream().filter(r -> r.matches(terminal.result) && !alreadyRefused(r)).toList();
        // A mismatched option never fired. A decision already in flight
        // can still cover the actual result until something else starts.
        if (matching.isEmpty()) last = new Decision(rules.getFirst(), "skipped", "actual result was " + terminal.result, tick);
        rules = matching;
    }

    private void close(String result, String reason, int tick) {
        heldAt = null;
        last = new Decision(rules.getFirst(), result, reason, tick);
        rules = List.of();
        terminal = null;
        revised = tick;
    }

    Task take(int tick, Function<Rule, String> refusal) {
        return take(tick, null, refusal);
    }

    Task take(int tick, BlockPos feet, Function<Rule, String> refusal) {
        if (!ready()) return null;
        if (heldAt != null && (feet == null || heldAt.getSquaredDistance(feet) > 16
                || tick - terminal.tick > 160)) {
            close("declined", "departure no longer at the same safe handoff", tick);
            return null;
        }
        String first = null;
        var delayed = new ArrayList<Rule>();
        for (var option : rules) {
            String reason = refusal.apply(option);
            if (reason.isEmpty()) {
                last = new Decision(option, "started", "", tick);
                heldAt = null;
                selectedRoom = option.next.kind() == TaskKind.SEARCH_ROOMS ? option.next : null;
                rules = option.after;
                terminal = null;
                revised = tick;
                return option.next;
            }
            if (first == null) first = reason;
            // A firing line may close just as a hunt or pickup ends.
            // Keep only explicit travel, never a new strike, probe or
            // purchase. A second viable option still leaves immediately.
            if (feet != null && tick - terminal.tick <= 160
                    && (terminal.work.kind() == TaskKind.HUNT_ENTITY || terminal.work.kind() == TaskKind.COLLECT_DROPS)
                    && (option.next.kind() == TaskKind.NAVIGATE || option.next.kind() == TaskKind.EXPLORE)
                    && switch (reason) {
                        case "incoming projectile", "threat near departure", "threat controls approach",
                             "unsafe to check passage exits", "unsafe departure" -> true;
                        default -> false;
                    }) {
                if (delayed.isEmpty()) first = reason;
                delayed.add(option);
            }
        }
        if (!delayed.isEmpty()) {
            if (heldAt == null) heldAt = feet.toImmutable();
            rules = List.copyOf(delayed);
            if (last == null || last.rule != rules.getFirst() || !"deferred".equals(last.result) || !first.equals(last.reason))
                last = new Decision(rules.getFirst(), "deferred", first, tick);
            return null;
        }
        // A refusal didn't start a journey or revise strategic authority.
        // Preserve the receipt for a different alternative already in flight.
        // Its basis must predate the result, so at most one revision can bind.
        last = new Decision(rules.getFirst(), "declined", first, tick);
        heldAt = null;
        refused = rules;
        rules = List.of();
        return null;
    }

    void publish(JsonObject root, TaskRunner actor, Function<Rule, String> refusal) {
        var list = new JsonArray();
        for (var rule : rules) {
            var item = new JsonObject();
            String reason = refusal.apply(rule);
            item.addProperty("job", rule.job);
            item.addProperty("when", rule.when);
            item.add("next", StrategistBridge.taskJson(rule.next, actor));
            item.addProperty("ready", ready());
            item.addProperty("eligible", reason.isEmpty());
            item.addProperty("reason", reason);
            list.add(item);
            for (var child : rule.after) {
                var reserved = new JsonObject();
                reserved.addProperty("job", child.job);
                reserved.addProperty("when", child.when);
                reserved.add("next", StrategistBridge.taskJson(child.next, actor));
                reserved.addProperty("ready", false);
                reserved.addProperty("eligible", false);
                reserved.addProperty("reason", "requires the named alternative to run first");
                list.add(reserved);
            }
        }
        root.add("onEnd", list);
        if (last == null) return;
        var decision = new JsonObject();
        decision.addProperty("job", last.rule.job);
        decision.addProperty("when", last.rule.when);
        decision.addProperty("id", last.rule.next.id());
        decision.addProperty("result", last.result);
        decision.addProperty("reason", last.reason);
        decision.addProperty("tick", last.tick);
        root.add("lastBranch", decision);
    }
}
