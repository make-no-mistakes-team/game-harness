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
    private int nextPreparation;
    private int blockedUntil;
    private int foodDrop = -1;
    private int pickupDeadline;
    private Task gathering;
    private int ready, raw, hunger, gainedReady, gainedRaw, eaten, restored;
    private Vec3d searchOrigin;
    private double bestDisplacement;
    private int lastAdvance;

    void reset() {
        order = null;
        gathering = null;
        protectUntil = retryAfter = nextPreparation = blockedUntil = 0;
        foodDrop = -1;
    }

    static boolean needed(float hp, int hunger) {
        // At 18 food an injured player can lose regeneration on the very next exertion.
        return hunger <= 12 || hp <= 16 && hunger <= 18;
    }

    static boolean wellSupplied(int ready, int hunger) {
        return ready >= (hunger <= 12 ? 4 : 3);
    }

    static boolean woodReserve(int logs, int planks, int sticks) {
        return sticks >= 2 || planks >= 2 || logs > 0;
    }

    // Keep an explicit hunt while there's prey, produce or a pickup to pursue.
    // With no lead, even a useful top-up needn't cost a full trip out of a deep mine.
    static boolean deferSearch(int ready, int hunger, int ascentCost, boolean lead) {
        return !lead && (ready >= 6 || ascentCost >= 600 && wellSupplied(ready, hunger));
    }

    boolean observe(Task task, int meals, int meat, int foodLevel) {
        boolean caught = gathering == task && meat > raw;
        if (gathering != task) {
            gathering = task;
            gainedReady = gainedRaw = eaten = restored = 0;
            searchOrigin = null;
        } else {
            gainedReady += Math.max(0, meals - ready);
            gainedRaw += Math.max(0, meat - raw);
            restored += Math.max(0, foodLevel - hunger);
            if (foodLevel > hunger && (meals < ready || meat < raw)) eaten++;
        }
        ready = meals;
        raw = meat;
        hunger = foodLevel;
        return caught;
    }

    int ready() { return ready; }
    int raw() { return raw; }
    boolean stocked(Task task) { return ready + raw >= Math.max(1, task.count()); }

    /** A stocking order before a descent can spend more time on new ground, never on laps. */
    boolean searchSpent(int elapsed, Vec3d pos, boolean underground, Iterable<Task> queued) {
        if (underground) return elapsed > 750;
        if (searchOrigin == null) {
            searchOrigin = pos;
            bestDisplacement = 0;
            lastAdvance = elapsed;
        }
        double distance = Math.hypot(pos.x - searchOrigin.x, pos.z - searchOrigin.z);
        if (distance > bestDisplacement + 5) {
            bestDisplacement = distance;
            lastAdvance = elapsed;
        }
        if (elapsed - lastAdvance > 220 || elapsed > 1200) return true;
        if (elapsed <= 500) return false;
        if (ready + raw == 0 && !owns(gathering)) return false;
        if (ready + raw >= 6) return true;
        for (Task task : queued) {
            if (task.kind() == TaskKind.CRAFT || task.kind() == TaskKind.SMELT) continue;
            return !descent(task);
        }
        return true;
    }

    static boolean descent(Task task) {
        return task != null && switch (task.kind()) {
            case EXPLORE_CAVE, DIG_DOWN, DESCEND_DROP -> true;
            default -> false;
        };
    }

    static boolean climbingOut(Task work, int feetY) {
        return work != null && work.kind() == TaskKind.NAVIGATE && work.pos() != null
            && work.pos().getY() > feetY + 4;
    }

    String report(Task task, String reason) {
        if (gathering != task) return reason;
        gathering = null;
        if (gainedReady + gainedRaw + restored == 0) return reason;
        return reason + "; gained " + gainedReady + " ready, " + gainedRaw + " raw"
            + (eaten > 0 ? "; ate " + eaten : "") + (restored > 0 ? "; hunger restored +" + restored : "")
            + "; carrying " + ready + " ready, " + raw + " raw";
    }

    Task commit(Task task, int tick) {
        order = task;
        // Protect a short pursuit, not a whole chain of unpaid crafting prerequisites.
        // Paid inputs have their own commitment in TaskRunner.
        boolean search = task.kind() == TaskKind.GATHER_FOOD;
        protectUntil = tick + (search ? 120 : 40);
        if (!search) nextPreparation = tick + 200;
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

    void preparationFailed(int tick) {
        blockedUntil = tick + 200;
        protectUntil = tick;
    }

    boolean preparationBlocked(int tick) { return tick < blockedUntil; }

    boolean canPrepare(int tick) {
        return tick >= nextPreparation && !preparationBlocked(tick);
    }

    /** The long approach must not spend the ordinary close-range pickup's retry allowance. */
    boolean pursueDrop(int entityId, int tick) {
        if (entityId != foodDrop) {
            foodDrop = entityId;
            pickupDeadline = tick + 120;
        }
        return tick < pickupDeadline;
    }

    boolean shouldSearch(int tick, float hp, int hunger, int ready, int rawMeat, boolean lead) {
        return ready == 0 && rawMeat == 0 && needed(hp, hunger) && (lead || tick >= retryAfter);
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

    static String target(Task task) {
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

    /** A change of site or a tool can be a prerequisite for cooking the catch. */
    static boolean preparing(Task work, Iterable<Task> queued) {
        if (work == null) return false;
        switch (work.kind()) {
            case GATHER_WOOD, MINE_STONE, CLEAR_INVENTORY -> { return true; }
            case CRAFT -> {
                String item = target(work);
                if (item.equals("crafting_table") || item.equals("furnace") || item.endsWith("_pickaxe")
                        || item.equals("stick") || item.endsWith("planks")) return true;
            }
            case MINE_ORE -> { if (target(work).equals("coal")) return true; }
            case PLACE_BLOCK -> { if (station(work)) return true; }
            default -> {}
        }
        for (Task task : queued) {
            if (cooking(task) || (task.kind() == TaskKind.PLACE_BLOCK || task.kind() == TaskKind.CRAFT)
                    && station(task)) return true;
        }
        return false;
    }

    private static boolean station(Task task) {
        String item = target(task);
        return item.equals("crafting_table") || item.equals("furnace");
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
