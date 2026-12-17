package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;

/** Decisions at the boundary between delayed strategic advice and present conditions. */
final class TaskPolicy {
    private TaskPolicy() {}

    static boolean sameWork(Task current, Task proposed) {
        // A water coordinate is a lead, not a second bucket quota.
        if (current.kind() == TaskKind.FILL_WATER && proposed.kind() == TaskKind.FILL_WATER) return true;
        return current.kind() == proposed.kind() && current.count() == proposed.count()
            && (Objects.equals(current.target(), proposed.target()) || lavaSurvey(current) && lavaSurvey(proposed)
                || current.kind() == TaskKind.NAVIGATE && current.pos() != null)
            && Objects.equals(current.pos(), proposed.pos());
    }

    static boolean lavaSurvey(Task task) {
        return task != null && task.kind() == TaskKind.EXPLORE && SurfaceSurvey.lava(task.target());
    }

    /** A reply may arrive after the player finished its first orders. Skip
     * only a matching prefix. A later repeat after spending stock is valid. */
    static final class History {
        private record Finished(Task task, int tick) {}
        private final ArrayDeque<Finished> recent = new ArrayDeque<>();

        void record(Task task, int tick, String outcome) {
            if ("replaced".equals(outcome) || task.kind() == TaskKind.FILL_WATER && !"completed".equals(outcome)) return;
            if (recent.size() == 16) recent.removeFirst();
            recent.addLast(new Finished(task, tick));
        }

        int firstPending(List<Task> tasks, int basisTick) {
            int i = 0;
            for (Finished finished : recent) {
                if (i == tasks.size()) break;
                if (finished.tick <= basisTick) continue;
                Task next = tasks.get(i);
                if (!individualAction(next) && sameWork(finished.task, next)) i++;
            }
            return i;
        }

        void clear() { recent.clear(); }
    }

    private static boolean replenishableAfter(Task proposed, Task intervening) {
        return switch (proposed.kind()) {
            case MINE_ORE -> intervening.kind() == TaskKind.SMELT || intervening.kind() == TaskKind.CRAFT;
            case SMELT -> intervening.kind() == TaskKind.CRAFT || intervening.kind() == TaskKind.MINE_ORE
                || intervening.kind() == TaskKind.GATHER_FOOD;
            case CRAFT -> intervening.kind() == TaskKind.USE_ITEM || intervening.kind() == TaskKind.PLACE_BLOCK
                || intervening.kind() == TaskKind.CAMP || intervening.kind() == TaskKind.CRAFT
                    && !Objects.equals(intervening.target(), proposed.target());
            case FILL_WATER -> intervening.kind() == TaskKind.USE_ITEM || intervening.kind() == TaskKind.CAST_PORTAL
                || intervening.kind() == TaskKind.DESCEND_DROP;
            case GATHER_FLINT -> intervening.kind() == TaskKind.CRAFT;
            case GATHER_WOOD, MINE_STONE, GATHER_BLOCK -> intervening.kind() == TaskKind.CRAFT
                || intervening.kind() == TaskKind.SMELT || intervening.kind() == TaskKind.PLACE_BLOCK;
            case GATHER_FOOD -> intervening.kind() == TaskKind.SMELT || intervening.kind() == TaskKind.USE_ITEM;
            case EXPLORE_CAVE, DIG_DOWN, NAVIGATE, EXPLORE -> switch (intervening.kind()) {
                case DIG_DOWN, NAVIGATE, DESCEND_DROP, EXPLORE, EXPLORE_CAVE, RECOVER_ITEMS -> true;
                default -> false;
            };
            default -> false;
        };
    }

    private static boolean individualAction(Task task) {
        return switch (task.kind()) {
            case EYE, USE_ITEM, INTERACT_BLOCK, PLACE_BLOCK, CAMP -> true;
            default -> false;
        };
    }

    static void append(Deque<Task> queue, Task active, Task proposed) {
        // A course belongs to the expedition, not to the number of times a plan listed it.
        // Repeated clicks (use_item) and later production after consumption are distinct work.
        if (lavaSurvey(proposed) && (lavaSurvey(active) || queue.stream().anyMatch(TaskPolicy::lavaSurvey))) return;
        if (individualAction(proposed)) {
            if (queue.size() < 8) queue.addLast(proposed);
            return;
        }
        Task pending = active;
        for (Task task : queue) {
            if (replenishableAfter(proposed, task)) pending = null;
            if (sameWork(task, proposed)) pending = task;
        }
        if (pending != null && sameWork(pending, proposed)) return;
        if (queue.size() < 8) queue.addLast(proposed);
    }

    /** A separate refill request can use a nearby bank before the preceding
     * descent. Never reorder a sequence the model sent together. */
    static final class WaterStop {
        private Task descent;
        private Task refill;
        private Task paused;
        private String detourId;

        void append(Deque<Task> queue, Task active, Task proposed) {
            Task previous = queue.isEmpty() ? active : queue.peekLast();
            TaskPolicy.append(queue, active, proposed);
            if (previous != null && previous != paused && proposed.kind() == TaskKind.FILL_WATER
                    && (previous.kind() == TaskKind.EXPLORE_CAVE || previous.kind() == TaskKind.DIG_DOWN)
                    && queue.peekLast() == proposed) {
                descent = previous;
                refill = proposed;
            }
        }

        Task due(Deque<Task> queue, Task active, int y) {
            if (refill == null || (active == null ? queue.peekFirst() : active) != descent) return null;
            int destination = descent.kind() == TaskKind.DIG_DOWN && descent.pos() != null
                ? descent.pos().getY() : descent.count();
            if (y - destination <= 12) return null;
            if (active != null) return queue.peekFirst() == refill ? refill : null;
            var it = queue.iterator();
            it.next();
            return it.hasNext() && it.next() == refill ? refill : null;
        }

        void promote(Deque<Task> queue, Task active) {
            queue.remove(refill);
            if (active != null) queue.addFirst(active);
            queue.addFirst(refill);
            detourId = refill.id();
            paused = descent;
            descent = refill = null;
        }

        boolean detour(Task task) { return task.id().equals(detourId); }

        void clear() {
            descent = refill = paused = null;
            detourId = null;
        }
    }

    static Task localWaterOrder(Task task, double x, double z) {
        if (task.kind() != TaskKind.FILL_WATER || task.pos() == null) return task;
        double dx = task.pos().getX() + .5 - x, dz = task.pos().getZ() + .5 - z;
        if (dx * dx + dz * dz <= 24 * 24) return task;
        return new Task(task.id(), task.kind(), task.target(), task.count(), null, task.safeMode(), task.source());
    }

    /** A blocked auto-craft can be retried after making room, not simply
     * because the next poll happened or a stack of rubble grew by one. */
    static final class Workspace {
        private int failedAt = -1;

        void failed(int freeSlots) { failedAt = freeSlots; }
        void clear() { failedAt = -1; }

        boolean available(int freeSlots) {
            if (failedAt >= 0 && freeSlots <= failedAt) return false;
            clear();
            return true;
        }
    }

    // Follow explicit edges from the failed task; never guess dependencies
    // from a recipe name or throw away an independent detour.
    static void cancelDependents(Deque<Task> queue, String id, String outcome) {
        if (!"failed".equals(outcome) && !"blocked".equals(outcome) && !"refused".equals(outcome)
                && !"timeout".equals(outcome)) return;
        var iter = queue.iterator();
        while (iter.hasNext()) {
            Task task = iter.next();
            if (id.equals(task.prerequisite())) {
                id = task.id();
                iter.remove();
            }
        }
    }

    static boolean deferBatch(Task work, float health, int hunger, int ready, int raw) {
        return health <= 6 && hunger < 18 && ready == 0 && raw == 0 && work.kind() == TaskKind.SMELT
            && !TaskRunner.isMeatSmeltTarget(work.target());
    }

    static boolean recoveryRoute(Task task) {
        return task != null && switch (task.kind()) {
            case NAVIGATE, CLEAR_INVENTORY, RECOVER_ITEMS, BUILD_SHELTER, GATHER_WOOD, GATHER_FOOD,
                 PLACE_BLOCK, USE_ITEM, CAMP, SLEEP -> true;
            default -> false;
        };
    }

    /** A portable furnace can supply light without sending a deep dig back for coal.
     * Leave wood for sticks and a return trip, including planks spent on the fire. */
    static int lightingBatch(Task work, int logs, int planks, int sticks) {
        if (work == null || work.kind() != TaskKind.DIG_DOWN && work.kind() != TaskKind.EXPLORE_CAVE) return 0;
        int reserve = 8 + (sticks >= 4 ? 0 : 2);
        for (int batch = 2; batch >= 1; batch--) {
            int fuelPlanks = Math.ceilDiv(2 * batch, 3);
            if (logs >= batch && 4 * (logs - batch) + planks >= reserve + fuelPlanks) return batch;
        }
        return 0;
    }

    static int rawForNextCraft(int ingots, int raw, int cost, int smeltTarget) {
        int shortfall = cost - ingots - raw;
        if (shortfall <= 0 || shortfall > 2 || smeltTarget < cost) return 0;
        return cost - ingots;
    }

    static int fundedIron(int allocated, int available, int cost, int missing) {
        int affordable = (available - allocated) / cost;
        return allocated + cost * Math.min(affordable, Math.max(0, missing));
    }

    static int ingredientCount(String[] rows, char ingredient) {
        int total = 0;
        for (String row : rows) {
            for (int i = 0; i < row.length(); i++) if (row.charAt(i) == ingredient) total++;
        }
        return total;
    }

    /** One execution must be affordable before placing a table. Sticks and planks
     * can be made from logs, including material needed for the table itself. */
    static String missingIngredient(String[] rows, boolean needsTable, boolean hasTable,
                                    int logs, int planks, int sticks, int stone,
                                    int ingots, int diamonds, int flint, int fuel) {
        int iron = ingredientCount(rows, 'i');
        if (ingots < iron) return "iron_ingot " + ingots + "/" + iron;
        int gems = ingredientCount(rows, 'd');
        if (diamonds < gems) return "diamond " + diamonds + "/" + gems;
        if (stone < ingredientCount(rows, 'r')) return "stone";
        if (flint < ingredientCount(rows, 'f')) return "flint";
        if (fuel < ingredientCount(rows, 'c')) return "coal or charcoal";
        if (logs < ingredientCount(rows, 'l')) return "logs";
        if (!TaskRunner.hasWoodForRecipe(ingredientCount(rows, 's'), ingredientCount(rows, 'p'),
                needsTable, sticks, planks, logs, hasTable)) return "wood for recipe and table";
        return null;
    }

    static boolean needFurnace(boolean available, boolean input, int output, int target,
                               int stone, boolean canMine, boolean craftBlocked) {
        return !available && input && output < target && !craftBlocked && (stone >= 8 || canMine);
    }

    static boolean canPursue(float health, boolean burning, boolean inFluid, boolean besideLava,
                              boolean hostile, boolean disengaged) {
        // Local reflexes still defend the player. A model hunt order is not authority to
        // chase an occluded or unreachable enemy off a ledge or through a lava field.
        return !burning && !inFluid && !besideLava && !disengaged && (!hostile || health > 8);
    }
}
