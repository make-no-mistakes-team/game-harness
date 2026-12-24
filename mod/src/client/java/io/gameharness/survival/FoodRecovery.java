package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.Locale;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A short-lived local meal order, independent of the strategist's queue and replans. */
final class FoodRecovery {
    enum Preparation { NONE, FUEL, COOK }
    private static final int MEAL_BATCH = 6;

    /** Keep one critical climb through a local blockage. A landed rise,
     * not a new order id, a jump, or circling on a landing, renews retries. */
    static final class Ascent {
        private static final int TIMEOUT = 12000;
        private static final int STALL = 750;
        private int high, lastRepairY, repairs, lastRise, started, credit;
        private Task owner;

        void clear() { owner = null; }

        boolean observe(Task food, int tick, int activeTicks, int y, boolean grounded) {
            if (owner != food) {
                owner = food;
                started = lastRise = tick;
                high = lastRepairY = grounded ? y : Integer.MIN_VALUE;
                credit = repairs = 0;
            } else if (grounded && y > high) {
                high = y;
                lastRise = tick;
                if (tick - started < TIMEOUT) credit = activeTicks;
                if (lastRepairY == Integer.MIN_VALUE || high - lastRepairY >= 4) {
                    repairs = 0;
                    lastRepairY = high;
                }
            }
            return tick - started < TIMEOUT && tick - lastRise <= STALL;
        }

        // Surface foraging must still have a budget after a long, successful
        // climb. A tool swap may restart the task clock, never the climb bound.
        int travelCredit(Task task, int activeTicks) {
            if (task != owner) return 0;
            if (activeTicks < credit) credit = 0;
            return credit;
        }

        boolean reroute(Task task, int tick) {
            if (owner == null || owner != task || repairs >= 2 || tick - started >= TIMEOUT || tick - lastRise > STALL)
                return false;
            repairs++;
            return true;
        }
    }

    final Ascent ascent = new Ascent();

    static boolean critical(float health, int hunger) { return health <= 6 && hunger < 18; }

    boolean criticalClimb(Task task, Task next, float health, int hunger, boolean underground) {
        return underground && owns(task) && task.kind() == TaskKind.GATHER_FOOD && !leadOnly(task, next)
            && critical(health, hunger) && ready == 0 && raw == 0;
    }

    private Task order;
    private Task interrupted;
    private boolean leadOnly;
    private int protectUntil;
    private int retryAfter;
    private int nextPreparation;
    private int blockedUntil;
    private int mealExpectedUntil;
    private int foodDrop = -1;
    private int pickupDeadline;
    private Task gathering;
    private int ready, raw, hunger, gainedReady, gainedRaw, eaten, restored;
    private Vec3d searchOrigin;
    private double bestDisplacement;
    private int lastAdvance;
    private BlockPos deferredAt;
    private int retryClimb;

    void reset() {
        ascent.clear();
        order = null;
        interrupted = null;
        leadOnly = false;
        gathering = null;
        deferredAt = null;
        protectUntil = retryAfter = nextPreparation = blockedUntil = mealExpectedUntil = 0;
        foodDrop = -1;
    }

    static boolean needed(float hp, int hunger) {
        // At 18 food an injured player can lose regeneration on the very next exertion.
        return hunger <= 12 || hp <= 16 && hunger <= 18;
    }

    // A long blind climb can cost more food and tools than finishing a
    // local approach. An actual meal or deteriorating health takes priority.
    boolean deferClimb(BlockPos feet, int tick, float hp, int food, int ascentCost, boolean lead,
                        boolean nearbyWork) {
        if (lead || hp < 12 || food < 15 || ascentCost < 600 || !nearbyWork) return false;
        if (deferredAt == null || deferredAt.getSquaredDistance(feet) > 48 * 48) {
            deferredAt = feet.toImmutable();
            retryClimb = tick + 600;
        }
        return tick < retryClimb;
    }

    // A confirmed hot batch is a reason to wait briefly, never proof of a
    // meal in the pack. Bound the wait if access is lost during collection.
    void expectMeal(int checkTick) { mealExpectedUntil = checkTick + 40; }
    void endCooking() { mealExpectedUntil = 0; }
    boolean mealExpected(int tick) { return tick < mealExpectedUntil && mealExpectedUntil - tick <= 240; }

    static boolean wellSupplied(int ready, int hunger) {
        return ready >= (hunger <= 12 ? 4 : 3);
    }

    // Let explicit orders decide whether to prepare extra meals. A healthy
    // miner with a full stomach and a spare meal can carry uncooked meat.
    static boolean hasRecoveryMeal(float hp, int hunger, int ready) {
        return ready > 0 && (needed(hp, hunger) || hp >= 18 && hunger >= 17 || wellSupplied(ready, hunger));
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
        if (meals + meat > 0) interrupted = null;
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

    // A replacement plan can interrupt a blind search immediately. Let a short,
    // already engaged catch finish within the original commitment, never renew it.
    boolean holdSearch(Task active, int tick, boolean replacing, boolean engaged) {
        return committed(active, tick) && (!replacing || engaged || active.kind() != TaskKind.GATHER_FOOD);
    }

    private static boolean relocation(Task task) {
        return task != null && switch (task.kind()) {
            case NAVIGATE, DESCEND_DROP -> true;
            case EXPLORE -> "model".equals(task.source()) || ResourceExpedition.directed(task);
            default -> false;
        };
    }

    static boolean travelling(Task work, Task next) {
        return relocation(work) || work != null && work.kind() == TaskKind.FILL_WATER && relocation(next);
    }

    boolean mayInterrupt(Task work, Task next, boolean lead) {
        if (work == null) return true;
        if (alternative(work, next) || work.kind() == TaskKind.HUNT_ENTITY) return false;
        // A waypoint may itself be the route out of a barren area. Do not
        // require a food order immediately behind each leg of the journey.
        if (travelling(work, next)) return false;
        // A cooldown expiring is not new evidence. Let the interrupted model
        // order make progress unless something worth picking up actually appears.
        return lead || work != interrupted;
    }

    // Let the player reach timber and equip a tool before looking for
    // game. A blind search at every handoff spends hunger and can even
    // send the player back up through the roof of a working quarry.
    boolean mayForage(Task work, Task next, boolean lead, float health, int hunger) {
        if (!mayInterrupt(work, next, lead)) return false;
        if (work == null || lead || hunger <= 3 || critical(health, hunger)
                || !"model".equals(work.source())) return true;
        if (work.kind() == TaskKind.CRAFT || work.kind() == TaskKind.SMELT) return false;
        if (work.kind() == TaskKind.MINE_STONE && next != null && next.kind() == TaskKind.CRAFT) return false;
        // Healthy miners should finish core progression or dig safely instead of abandoning
        // a quarry/shaft to wander a barren surface with no visible food.
        return health < 17 || work.kind() != TaskKind.GATHER_WOOD && work.kind() != TaskKind.MINE_STONE
            && work.kind() != TaskKind.MINE_ORE && work.kind() != TaskKind.DIG_DOWN
            && work.kind() != TaskKind.EXPLORE_CAVE;
    }

    Task startSearch(Task task, Task work, int tick, boolean lead) {
        interrupted = work;
        leadOnly = work != null && lead;
        return commit(task, tick);
    }

    // Advice can also append a journey while local fallback is already running.
    boolean leadOnly(Task task, Task next) {
        return owns(task) && (leadOnly || relocation(next));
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

    static int firstBatch(int raw, boolean urgent) {
        return Math.min(raw, urgent ? 1 : MEAL_BATCH);
    }

    boolean canReuseMealFire(Task task, int collected) {
        return collected == 1 && owns(task) && "local".equals(task.source()) && cooking(task);
    }

    // The first urgent meal has already been collected. Commit at most the
    // rest of a normal six-meal stop, without displacing an explicit recipe.
    static int secondBatch(Task next, Iterable<Task> queued, int raw, int ready, boolean stillHungry) {
        if (raw <= 0 || ready > 0) return 0;
        if (next == null) return stillHungry ? 1 : 0;
        if (next.kind() != TaskKind.GATHER_FOOD) return 0;
        for (Task task : queued) {
            if (cooking(task) || task.kind() == TaskKind.USE_ITEM && TaskRunner.isMeatSmeltTarget(task.target())) return 0;
        }
        return stillHungry ? 1 : Math.min(Math.min(raw, MEAL_BATCH - 1), Math.max(1, next.count()));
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
            case USE_ITEM -> target.endsWith("boat") || target.contains("apple") || target.equals("bread") || target.equals("rotten_flesh")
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
