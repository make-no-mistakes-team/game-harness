package io.gameharness.survival;

import java.util.Deque;
import java.util.Objects;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;

/** Decisions at the boundary between delayed strategic advice and present conditions. */
final class TaskPolicy {
    private TaskPolicy() {}

    static boolean sameWork(Task current, Task proposed) {
        return current.kind() == proposed.kind() && current.count() == proposed.count()
            && (Objects.equals(current.target(), proposed.target()) || lavaSurvey(current) && lavaSurvey(proposed))
            && Objects.equals(current.pos(), proposed.pos());
    }

    static boolean lavaSurvey(Task task) {
        return task != null && task.kind() == TaskKind.EXPLORE && SurfaceSurvey.lava(task.target());
    }

    static void append(Deque<Task> queue, Task active, Task proposed) {
        // A course belongs to the expedition, not to the number of times a plan listed it.
        // Repeated clicks (use_item) and later production after consumption are distinct work.
        if (lavaSurvey(proposed) && (lavaSurvey(active) || queue.stream().anyMatch(TaskPolicy::lavaSurvey))) return;
        if (switch (proposed.kind()) {
            case CRAFT, SMELT, GATHER_FLINT, FILL_WATER, CLEAR_INVENTORY, SLEEP -> true;
            default -> false;
        }) {
            Task tail = queue.isEmpty() ? active : queue.getLast();
            if (tail != null && sameWork(tail, proposed)) return;
        }
        if (queue.size() < 8) queue.addLast(proposed);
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
