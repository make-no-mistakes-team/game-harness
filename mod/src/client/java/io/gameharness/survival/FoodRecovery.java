package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.Locale;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A short-lived local meal order, independent of the strategist's queue and replans. */
final class FoodRecovery {
    enum Preparation { NONE, FUEL, COOK }

    private Task order;
    private int protectUntil;
    private int retryAfter;
    private int foodDrop = -1;
    private int pickupDeadline;

    void reset() {
        order = null;
        protectUntil = retryAfter = 0;
        foodDrop = -1;
    }

    static boolean needed(float hp, int hunger) {
        // At 18 food an injured player can lose regeneration on the very next exertion.
        return hunger <= 12 || hp <= 16 && hunger <= 18;
    }

    Task commit(Task task, int tick) {
        order = task;
        protectUntil = tick + 400;
        return task;
    }

    boolean owns(Task active) {
        return active != null && active == order;
    }

    boolean committed(Task active, int tick) {
        return owns(active) && tick < protectUntil;
    }

    void exhausted(int tick) {
        order = null;
        retryAfter = tick + 200;
    }

    /** The long approach must not spend the ordinary close-range pickup's retry allowance. */
    boolean pursueDrop(int entityId, int tick) {
        if (entityId != foodDrop) {
            foodDrop = entityId;
            pickupDeadline = tick + 120;
        }
        return tick < pickupDeadline;
    }

    boolean shouldSearch(int tick, float hp, int hunger, int ready, boolean lead) {
        return ready == 0 && needed(hp, hunger) && (lead || tick >= retryAfter);
    }

    static Preparation prepare(boolean furnace, boolean canMakeFurnace, boolean table,
                               int planks, int logs, int fuelUnits, boolean canGatherWood) {
        if (!furnace && !canMakeFurnace) return Preparation.NONE;
        // Don't count the same last log as both a crafting table and the fuel for the meal.
        int wood = planks + logs * 4;
        boolean needTable = !furnace && !table;
        if (fuelUnits > 0 && (!needTable || wood > 4 || wood == 4 && fuelUnits > planks * 3 / 2 + logs)) {
            return Preparation.COOK;
        }
        return canGatherWood ? Preparation.FUEL : Preparation.NONE;
    }

    private static String target(Task task) {
        return task.target() == null ? "" : VanillaRecipeCatalog.stripNamespace(task.target().trim().toLowerCase(Locale.ROOT));
    }

    static boolean fishing(String target) { return target.equals("cod") || target.equals("salmon"); }

    static boolean hunt(Task task) {
        if (task == null || task.kind() != TaskKind.HUNT_ENTITY) return false;
        return switch (target(task)) {
            case "", "animal", "food", "meat", "cow", "pig", "sheep", "chicken", "rabbit", "cod", "salmon" -> true;
            default -> false;
        };
    }

    static boolean cooking(Task task) {
        return task != null && task.kind() == TaskKind.SMELT && TaskRunner.isMeatSmeltTarget(task.target());
    }

    static boolean alternative(Task task, Task next) {
        if (task == null) return false;
        String target = target(task);
        return switch (task.kind()) {
            case GATHER_FOOD, BUILD_SHELTER, RECOVER_ITEMS, COLLECT_DROPS, SLEEP -> true;
            case CAMP -> target.equals("resupply") || target.equals("return");
            case HUNT_ENTITY -> hunt(task);
            case SMELT -> cooking(task) || target.contains("potato");
            case CRAFT -> target.endsWith("boat") || target.equals("bread") || target.endsWith("stew")
                || (target.equals("furnace") || target.equals("crafting_table")) && cooking(next);
            case USE_ITEM -> target.endsWith("boat") || target.contains("apple") || target.equals("bread")
                || target.endsWith("berries") || target.endsWith("stew") || TaskRunner.isMeatSmeltTarget(target);
            case GATHER_BLOCK, INTERACT_BLOCK -> switch (target) {
                case "melon", "carrots", "potatoes", "beetroots", "sweet_berry_bush", "cave_vines",
                    "cave_vines_plant", "wheat", "hay_block", "chest", "barrel", "furnace" -> true;
                default -> false;
            };
            case GATHER_WOOD -> next != null && next.kind() == TaskKind.CRAFT && target(next).endsWith("boat");
            case NAVIGATE, EXPLORE -> !TaskPolicy.lavaSurvey(task) && next != null
                && (next.kind() == TaskKind.GATHER_FOOD || hunt(next));
            default -> false;
        };
    }

    /** Short surface pickups only. Check both sides of diagonal corners and leave room to breathe. */
    static boolean floatingReach(Vec3d from, Vec3d drop, BlockPos water, ShoreExit.Probe probe) {
        return from.squaredDistanceTo(drop) <= 12 && from.y >= water.getY() && from.y <= water.getY() + 1.5
            && ShoreExit.breathable(water, probe) && ShoreExit.clearLane(from, drop, water.getY(), .3, false, probe);
    }
}
