package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.Locale;
import net.minecraft.item.Item;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** One emergency serving from available supplies. A fresh supply run needs
 * a model order or a bounded field permission. */
final class FoodRecovery {
    static boolean canHunt(Task work, boolean retiring) {
        return !retiring && work != null && ("model".equals(work.source()) || "field".equals(work.source()))
            && (work.kind() == TaskKind.GATHER_FOOD || hunt(work));
    }

    /** Item use, its debit and a hunger increase can arrive on separate
     * ticks. The same receipt is available during unrelated work or reflexes. */
    static final class Meal {
        private ItemUse bite;
        private int served, lastServedAt = -1, restored;
        private Item item;
        private boolean attempted;
        private boolean available;

        void observe(int tick, Item using, java.util.function.ToIntFunction<Item> carried,
                     int hunger, boolean urgent, boolean settled) {
            if (!urgent) attempted = false;
            if (!settled) { bite = null; return; }
            if (bite != null) {
                if (tick - bite.tick() > 8 || using != null && using != bite.item()) bite = null;
                else if (bite.confirmed(carried.applyAsInt(bite.item()), 0, hunger, 0)) {
                    served++;
                    lastServedAt = tick;
                    item = bite.item();
                    restored = hunger - bite.food();
                    bite = null;
                    return;
                }
            }
            if (using != null && (bite == null || carried.applyAsInt(using) == bite.count())) {
                bite = new ItemUse(using, carried.applyAsInt(using), 0, hunger, null, 0, null, tick);
            }
        }

        boolean canStart(boolean urgent, int ready, int raw, boolean furnace, int fuel) {
            return available = urgent && !attempted && ready == 0 && raw > 0 && furnace && fuel > 0;
        }

        void start() { attempted = true; available = false; }

        boolean available() { return available; }

        com.google.gson.JsonObject describe(int ready, int raw, boolean needed, boolean cooking) {
            var out = new com.google.gson.JsonObject();
            out.addProperty("ready", ready);
            out.addProperty("raw", raw);
            out.addProperty("served", served);
            out.addProperty("lastServedAt", lastServedAt);
            out.addProperty("restored", restored);
            out.addProperty("needed", needed);
            out.addProperty("needsProcurement", needed && ready == 0 && !available && !cooking);
            if (item != null) out.addProperty("item", Registries.ITEM.getId(item).getPath());
            return out;
        }
    }

    Meal meal = new Meal();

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
        return underground && gathering == task && task.kind() == TaskKind.GATHER_FOOD && !relocation(next)
            && critical(health, hunger) && ready == 0 && raw == 0;
    }

    private Task order;
    private int protectUntil;
    private int nextPreparation;
    private int blockedUntil;
    private int mealExpectedUntil;
    private int preparingUntil;
    private int foodDrop = -1;
    private int pickupDeadline;
    private Task gathering;
    private int ready, raw, hunger, gainedReady, gainedRaw, servedBefore, restored;
    private Vec3d searchOrigin;
    private double bestDisplacement;
    private int lastAdvance;

    void reset() {
        ascent.clear();
        meal = new Meal();
        order = null;
        gathering = null;
        protectUntil = nextPreparation = blockedUntil = mealExpectedUntil = preparingUntil = 0;
        foodDrop = -1;
    }

    static boolean needed(float hp, int hunger) {
        // At 18 food an injured player can lose regeneration on the very next exertion.
        return hunger <= 12 || hp <= 16 && hunger <= 18;
    }

    // A confirmed hot batch is a reason to wait briefly, never proof of a
    // meal in the pack. Bound the wait if access is lost during collection.
    void expectMeal(int checkTick) {
        preparingUntil = 0;
        mealExpectedUntil = checkTick + 40;
    }

    void releasePreparation() { preparingUntil = 0; }
    void endCooking() { mealExpectedUntil = 0; }
    boolean mealExpected(int tick) { return tick < mealExpectedUntil && mealExpectedUntil - tick <= 240; }

    // The first serving has already spent its permission to start. Keep its
    // input while readying the stove, until a witnessed batch takes over.
    boolean canCookSoon(int tick) {
        return mealExpected(tick) || !preparationBlocked(tick) && (meal.available() || tick < preparingUntil);
    }

    static boolean wellSupplied(int ready, int hunger) {
        return ready >= (hunger <= 12 ? 4 : 3);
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
            gainedReady = gainedRaw = restored = 0;
            servedBefore = meal.served;
            searchOrigin = null;
        } else {
            gainedReady += Math.max(0, meals - ready);
            gainedRaw += Math.max(0, meat - raw);
            restored += Math.max(0, foodLevel - hunger);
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
        if (ready + raw == 0) return false;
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

    String report(Task task, String reason) {
        if (gathering != task) return reason;
        gathering = null;
        int eaten = meal.served - servedBefore;
        if (gainedReady + gainedRaw + restored + eaten == 0) return reason;
        return reason + "; gained " + gainedReady + " ready, " + gainedRaw + " raw"
            + (eaten > 0 ? "; ate " + eaten : "") + (restored > 0 ? "; hunger restored +" + restored : "")
            + "; carrying " + ready + " ready, " + raw + " raw";
    }

    Task commit(Task task, int tick) {
        order = task;
        protectUntil = tick + 40;
        preparingUntil = nextPreparation = tick + 200;
        return task;
    }

    boolean owns(Task active) {
        return active != null && active == order;
    }

    boolean committed(Task active, int tick) {
        return owns(active) && tick < protectUntil;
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

    /** A waypoint can itself be the route to supplies. Cooking on a
     * surface expedition is only useful from a safe stop with held stock. */
    boolean mayInterrupt(Task work, Task next, boolean expeditionStop) {
        if (work == null) return true;
        if (alternative(work, next) || work.kind() == TaskKind.HUNT_ENTITY) return false;
        return !travelling(work, next) || work.kind() == TaskKind.EXPLORE && expeditionStop;
    }

    void preparationFailed(int tick) {
        releasePreparation();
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
