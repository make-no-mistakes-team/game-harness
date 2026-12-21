package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;

/**
 * One-shot, model-chosen alternatives for this visit. A sighting can interrupt
 * travel at a safe boundary. Reserve work is eligible only after the queue
 * drains. Both use the normal hands, safety checks and result reporting.
 */
final class FieldWork {
    enum When { NEARBY, IDLE }

    record Rule(When when, TaskKind kind, String target, int count) {
        boolean sameResult(Rule other) {
            return kind == other.kind && target.equals(other.target) && count == other.count;
        }

        Rule {
            if (when == null || kind == null || target == null || target.isBlank() || target.length() > 85)
                throw new IllegalArgumentException("missing field instruction");
            boolean stock = count >= 1 && count <= 64;
            boolean valid = switch (kind) {
                case GATHER_WOOD -> stock && "logs".equals(target);
                case MINE_STONE -> stock && "stone".equals(target);
                case GATHER_FLINT -> stock && "flint".equals(target);
                case FILL_WATER -> count == 1 && "water".equals(target);
                case GATHER_FOOD -> when == When.IDLE && stock && "food".equals(target);
                case MINE_ORE -> stock && List.of("iron", "coal", "diamond").contains(target);
                case EXPLORE -> when == When.IDLE && count >= 0 && count <= 512
                    && ("surface".equals(target) || "lava".equals(target)
                        || target.startsWith("seek:") && !target.substring(5).isBlank());
                case EXPLORE_CAVE -> count >= -64 && count <= 320 && ("lava".equals(target)
                    || when == When.IDLE && List.of("iron", "coal", "diamond").contains(target));
                case CAST_PORTAL -> count == 1 && List.of("shore", "frame", "either").contains(target);
                default -> false;
            };
            if (!valid) throw new IllegalArgumentException("invalid field instruction");
        }
    }

    private record Option(String id, Rule rule) {}
    private record Used(Rule rule, int tick) {}
    // At most three options can be consumed while a single decision is in flight.
    private final ArrayDeque<Used> used = new ArrayDeque<>();
    private final List<Option> remaining = new ArrayList<>();
    private String excursion;
    private BlockPos from;
    private int began;
    private boolean arrival;
    private String waitingSearch;
    private int spotted;
    private Task interruptedSearch, deposit, filled;

    void clear() {
        remaining.clear();
        used.clear();
        excursion = waitingSearch = null;
        interruptedSearch = deposit = filled = null;
        from = null;
        arrival = false;
    }
    boolean pending() { return !remaining.isEmpty(); }

    /** A null revision keeps the existing alternatives unless replacing the plan. */
    void accept(String id, boolean replace, List<Rule> rules) {
        if (rules == null && !replace) return;
        arrival = false;
        remaining.clear();
        if (rules != null) append(id, rules);
    }

    // Validate before admitting any accompanying tasks. Never reconstruct
    // the old list from a stale snapshot or restore a consumed one-shot.
    boolean canAppendIdle(List<Rule> rules, int basis) {
        if (rules == null || rules.isEmpty() || remaining.size() + rules.size() > 3) return false;
        for (Rule rule : rules) {
            if (rule.when() != When.IDLE || remaining.stream().anyMatch(o -> o.rule().sameResult(rule))
                    || used.stream().anyMatch(u -> u.tick() >= basis && u.rule().sameResult(rule))) return false;
        }
        return true;
    }

    void append(String id, List<Rule> rules) {
        for (int i = 0; i < rules.size(); i++) {
            remaining.add(new Option(id + "-field-" + (i + 1), rules.get(i)));
        }
    }

    private void consumed(Rule rule, int tick) {
        if (used.size() == 3) used.removeFirst();
        used.addLast(new Used(rule, tick));
    }

    static boolean travel(Task work) {
        if (work == null || "field".equals(work.source())) return false;
        return switch (work.kind()) {
            case EXPLORE, EXPLORE_CAVE, DIG_DOWN -> true;
            case NAVIGATE -> "model".equals(work.source());
            default -> false;
        };
    }

    // A landmark may first come into view on the last step. Recheck the
    // granted nearby options once before spending on the onward itinerary.
    void finish(Task work, String result) {
        if (deposit != null && deposit.id().equals(work.id())) {
            if ("completed".equals(result)) filled = interruptedSearch;
            interruptedSearch = deposit = null;
        }
        arrival = "completed".equals(result) && "model".equals(work.source()) && travel(work)
            && remaining.stream().anyMatch(option -> option.rule().when() == When.NEARBY);
    }

    /** A vein can come into view between the five-tick opportunity checks,
     * even mid-step. Keep the search live briefly for the authorized pickup. */
    boolean handoffPending(Task search, int tick) {
        if (!"model".equals(search.source()) || search.kind() != TaskKind.EXPLORE_CAVE
                || remaining.stream().noneMatch(o -> o.rule().when() == When.NEARBY
                    && o.rule().kind() == TaskKind.MINE_ORE && o.rule().target().equals(search.target()))) return false;
        if (!search.id().equals(waitingSearch)) {
            waitingSearch = search.id();
            spotted = tick;
        }
        return tick - spotted < 10;
    }

    void interrupted(Task search, Task trip) {
        if (search.kind() != TaskKind.EXPLORE_CAVE || trip.kind() != TaskKind.MINE_ORE
                || !search.target().equals(trip.target()) || !"model".equals(search.source())) return;
        interruptedSearch = search;
        deposit = trip;
    }

    boolean filledSearch(Task search) {
        if (filled == null || !filled.id().equals(search.id())) return false;
        filled = null;
        return true;
    }

    boolean takeArrival() {
        boolean check = arrival;
        arrival = false;
        return check;
    }

    // The last order can finish mid-jump, during a menu change or in
    // water. An unassigned scout is still idle when safe footing returns.
    static boolean unassigned(Task work, boolean queueEmpty) {
        return queueEmpty && observation(work);
    }

    static boolean observation(Task work) {
        return work != null && "local".equals(work.source()) && work.kind() == TaskKind.EXPLORE
            && ("surface".equals(work.target()) || "inspect".equals(work.target()));
    }

    Task choose(boolean idle, boolean safeMode, BlockPos feet, int tick, Predicate<Task> satisfied, Function<Task, Task> resolve) {
        for (var it = remaining.iterator(); it.hasNext();) {
            Option option = it.next();
            Rule rule = option.rule();
            if (!idle && rule.when() == When.IDLE) continue;
            Task request = new Task(option.id(), rule.kind(), rule.target(), rule.count(), null, safeMode, "field");
            if (satisfied.test(request)) {
                consumed(rule, tick);
                it.remove();
                continue;
            }
            Task chosen = rule.when() == When.NEARBY || rule.kind() == TaskKind.CAST_PORTAL
                ? resolve.apply(request) : request;
            if (chosen == null) continue;
            consumed(rule, tick);
            it.remove();
            if (rule.when() == When.NEARBY && rule.kind() != TaskKind.CAST_PORTAL) {
                excursion = chosen.id();
                from = feet.toImmutable();
                began = tick;
            }
            return chosen;
        }
        return null;
    }

    boolean limited(Task task) { return task != null && task.id().equals(excursion); }

    boolean beyondReach(Task task, BlockPos feet, int tick) {
        return limited(task) && (feet.getSquaredDistance(from) > 24 * 24 || tick - began >= 600);
    }

    JsonArray summary() {
        JsonArray list = new JsonArray();
        for (var option : remaining) {
            var rule = option.rule();
            JsonObject entry = new JsonObject();
            entry.addProperty("id", option.id());
            entry.addProperty("when", rule.when().name().toLowerCase(Locale.ROOT));
            entry.addProperty("kind", rule.kind().name().toLowerCase(Locale.ROOT));
            entry.addProperty("target", rule.target());
            entry.addProperty("count", rule.count());
            list.add(entry);
        }
        return list;
    }
}
