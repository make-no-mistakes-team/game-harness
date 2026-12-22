package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.util.math.BlockPos;

/**
 * One-shot, model-chosen alternatives for this visit. A sighting can interrupt
 * travel at a safe boundary. Reserve work is eligible only after the queue
 * drains. Both use the normal hands, safety checks and result reporting.
 */
final class FieldWork {
    enum When { NEARBY, IDLE, IF_PARTIAL }

    record Rule(When when, TaskKind kind, String target, int count, String after, Integer bearing) {
        Rule(When when, TaskKind kind, String target, int count, String after) {
            this(when, kind, target, count, after, null);
        }
        Rule(When when, TaskKind kind, String target, int count) { this(when, kind, target, count, null); }

        boolean sameResult(Rule other) {
            return kind == other.kind && target.equals(other.target) && count == other.count;
        }

        // Anchor at dispatch, after the interrupted order and any retreat.
        // The point supplies a direction, never an observation or destination.
        BlockPos heading(BlockPos feet) {
            if (bearing == null) return null;
            double radians = Math.toRadians(bearing);
            return feet.add((int) Math.round(256 * Math.cos(radians)), 0, (int) Math.round(256 * Math.sin(radians)));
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
                case HUNT_ENTITY -> when == When.NEARBY && count == 1 && "enderman".equals(target);
                case SMELT -> when == When.IDLE && stock
                    && List.of("raw_iron", "raw_gold", "raw_copper", "raw_meat", "sand").contains(target);
                case MINE_ORE -> stock && List.of("iron", "coal", "diamond").contains(target);
                case EXPLORE -> when == When.IDLE && count >= 0 && count <= 512
                    && ("surface".equals(target) || "lava".equals(target)
                        || target.startsWith("seek:") && !target.substring(5).isBlank());
                case EXPLORE_CAVE -> count >= -64 && count <= 320 && ("lava".equals(target)
                    || when == When.IDLE && List.of("iron", "coal", "diamond").contains(target));
                case CAST_PORTAL -> count == 1 && List.of("shore", "frame", "either").contains(target);
                default -> false;
            };
            if (when == When.IF_PARTIAL) {
                valid = after != null && !after.isBlank() && (kind == TaskKind.EXPLORE && count > 0 && count <= 512
                    && target.startsWith("seek:") && !target.replaceFirst("^seek:(surface:|underground:)?", "").isBlank()
                    || kind == TaskKind.NAVIGATE && "last_opening".equals(target) && count == 2);
            } else if (after != null) valid = false;
            if (bearing != null && (kind != TaskKind.EXPLORE || !target.startsWith("seek:")
                    || bearing < 0 || bearing >= 360)) valid = false;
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
    private Task missedSearch;
    private final LinkedHashMap<BlockPos, OreDeposits.Refusal> misses = new LinkedHashMap<>();
    private Rule branch;
    private boolean ready;
    private int revised = -1;
    private int branchStarted = -1;

    void clear() {
        remaining.clear();
        branch = null;
        ready = false;
        revised = -1;
        branchStarted = -1;
        used.clear();
        excursion = waitingSearch = null;
        interruptedSearch = deposit = filled = null;
        missedSearch = null;
        misses.clear();
        from = null;
        arrival = false;
    }
    boolean pending() { return !remaining.isEmpty(); }

    boolean switchedSince(int basisTick) { return branchStarted > basisTick; }

    void protectSmelts(InventoryTriage.Stock stock) {
        for (var option : remaining) {
            Rule rule = option.rule();
            if (rule.when() == When.IDLE && rule.kind() == TaskKind.SMELT) stock.reserveSmelt(rule.target());
        }
    }

    boolean waitingBatch(Predicate<Rule> funded) {
        for (var option : remaining)
            if (option.rule().kind() == TaskKind.SMELT && funded.test(option.rule())) return true;
        return false;
    }

    // An older request may cross a terminal receipt, never an explicit clear
    // or a new decision about which work to keep.
    void revisedAt(int tick) { revised = tick; }

    /** A null revision keeps the existing alternatives unless replacing the plan. */
    void accept(String id, boolean replace, List<Rule> rules) {
        if (rules == null && !replace) return;
        cancelBranch();
        arrival = false;
        remaining.clear();
        if (rules != null) append(id, rules);
    }

    /** A single conditional addition never replaces existing permissions. */
    boolean reserve(String plan, Rule rule, int basis, OrderLedger orders) {
        if (basis < revised || branch != null || rule.when() != When.IF_PARTIAL
                || remaining.size() >= 3 || overlaps(rule, basis)) return false;
        Task search = orders.finalSearch(rule.after());
        if (search == null) search = orders.partialSince(rule.after(), basis);
        if (search == null || rule.target().equals(search.target())) return false;
        branch = rule;
        append(plan, List.of(rule));
        reconcile(orders);
        return true;
    }

    void reconcile(OrderLedger orders) {
        if (branch == null || ready || orders.finalSearch(branch.after()) != null) return;
        if (orders.partialSince(branch.after(), -1) == null) {
            cancelBranch();
            return;
        }
        orders.forgetPartial();
        ready = true;
    }

    void cancelBranch() {
        if (branch != null) remaining.removeIf(o -> o.rule() == branch);
        branch = null;
        ready = false;
    }

    // Appending a logical alias of the same search adds no physical work.
    // Any different follow-on, including one after a terminal partial,
    // takes priority over the conditional alternative.
    void ordersAdded(OrderLedger orders) {
        if (branch != null && orders.finalSearch(branch.after()) == null) cancelBranch();
    }

    // Validate before admitting any accompanying tasks. Never reconstruct
    // the old list from a stale snapshot or restore a consumed one-shot.
    boolean canAppendIdle(List<Rule> rules, int basis) {
        if (rules == null || rules.isEmpty() || remaining.size() + rules.size() > 3) return false;
        for (Rule rule : rules) {
            if (rule.when() != When.IDLE || overlaps(rule, basis)) return false;
        }
        return true;
    }

    // A regular revision can carry over an unspent alternative. It cannot
    // copy it back from an observation taken before the actor used it.
    boolean spentSince(Rule rule, int basis) {
        // State for the basis tick is published after its dispatch.
        return used.stream().anyMatch(u -> u.tick() > basis && u.rule().sameResult(rule));
    }

    private boolean overlaps(Rule rule, int basis) {
        return remaining.stream().anyMatch(o -> o.rule().sameResult(rule)) || spentSince(rule, basis);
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
        if (work == null) return false;
        // A directed reserve can encounter another authorized lead. A
        // short nearby detour cannot recursively start a second one.
        if ("field".equals(work.source())) return ResourceExpedition.directed(work);
        return switch (work.kind()) {
            case EXPLORE, EXPLORE_CAVE, DIG_DOWN -> true;
            case NAVIGATE -> "model".equals(work.source());
            default -> false;
        };
    }

    // A landmark may first come into view on the last step. Recheck the
    // granted nearby options once before spending on the onward itinerary.
    void finish(Task work, String result) {
        finish(work, result, List::of);
    }

    void finish(Task work, String result, Supplier<List<OreDeposits.Refusal>> rejected) {
        if ("interrupted".equals(result)) return;
        if (work == missedSearch) {
            missedSearch = null;
            misses.clear();
        }
        if (deposit != null && deposit.id().equals(work.id())) {
            if ("completed".equals(result)) filled = interruptedSearch;
            else if (!"replaced".equals(result)) {
                if (missedSearch != interruptedSearch) misses.clear();
                missedSearch = interruptedSearch;
                for (var miss : rejected.get()) misses.putLast(miss.site(), miss);
                while (misses.size() > 16) misses.pollFirstEntry();
            }
            interruptedSearch = deposit = null;
        }
        arrival = "completed".equals(result) && "model".equals(work.source()) && travel(work)
            && remaining.stream().anyMatch(option -> option.rule().when() == When.NEARBY);
    }

    OreDeposits.Refusal refusal(Task search, BlockPos site) {
        return search != null && search == missedSearch ? misses.get(site) : null;
    }

    boolean repeatsMiss(Task search, BlockPos site, Predicate<OreDeposits.Refusal> unchanged) {
        var miss = refusal(search, site);
        return miss != null && unchanged.test(miss);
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
            if (!idle && rule.when() != When.NEARBY || rule.when() == When.IF_PARTIAL && !ready) continue;
            Task request = new Task(option.id(), rule.kind(), rule.target(), rule.count(), rule.heading(feet), safeMode, "field");
            if (rule.kind() == TaskKind.NAVIGATE) {
                request = resolve.apply(request);
                if (request == null) {
                    // A new view, a hazard or a distant opening invalidates
                    // this return. Never defer it to some unrelated idle tick.
                    it.remove();
                    cancelBranch();
                    continue;
                }
            }
            if (satisfied.test(request)) {
                consumed(rule, tick);
                it.remove();
                if (rule == branch) cancelBranch();
                continue;
            }
            Task chosen = rule.when() == When.NEARBY || rule.kind() == TaskKind.CAST_PORTAL || rule.kind() == TaskKind.SMELT
                ? resolve.apply(request) : request;
            if (chosen == null) continue;
            if (rule.when() == When.IF_PARTIAL) branchStarted = tick;
            consumed(rule, tick);
            it.remove();
            if (ready) cancelBranch();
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
            if (rule.bearing() != null) entry.addProperty("bearing", rule.bearing());
            if (rule.after() != null) entry.addProperty("after", rule.after());
            list.add(entry);
        }
        return list;
    }
}
