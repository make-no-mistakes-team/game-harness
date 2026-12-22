package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.HashMap;
import java.util.Map;
import java.util.function.IntPredicate;
import java.util.function.ToIntFunction;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.Vec3d;

/** Acquisition belongs to a physical order, including ticks when defense owns the controls.
 * A sighting, an attack and losing sight of a mob are all independent of the inventory. */
final class LootOrder {
    record Sighting(int id, Vec3d position, int tick) {}

    /** Perception supplies nearest first. A delayed order may justify a look at
     * the last sighting, never a swing or a route to an unseen target. */
    static final class Leads {
        private final Map<Item, Sighting> drops = new HashMap<>();
        private final Map<String, Sighting> mobs = new HashMap<>();

        void clear() {
            drops.clear();
            mobs.clear();
        }

        void drop(Item item, int id, Vec3d at, int tick) {
            Sighting previous = drops.get(item);
            if (previous == null || previous.tick() != tick) drops.put(item, new Sighting(id, at, tick));
        }

        void mob(String species, int id, Vec3d at, int tick) {
            Sighting previous = mobs.get(species);
            if (previous == null || previous.tick() != tick) mobs.put(species, new Sighting(id, at, tick));
        }

        Vec3d bearing(LootOrder work, Vec3d from, int tick) {
            Sighting drop = drops.get(work.item);
            if (drop != null && tick - drop.tick() <= 60 && from.squaredDistanceTo(drop.position()) <= 18 * 18)
                return drop.position();
            if (work.owner.kind() != TaskKind.HUNT_ENTITY) return null;
            Sighting mob = mobs.get(FoodRecovery.target(work.owner));
            return mob != null && tick - mob.tick() <= 90 && from.squaredDistanceTo(mob.position()) <= 28 * 28
                ? mob.position().add(0, .6, 0) : null;
        }
    }

    final Task owner;
    final HuntPursuit pursuit = new HuntPursuit();
    final EndermanHunt enderman;
    final BlazeHunt blaze;
    private final boolean any;
    private Item item;
    private int before, gained;
    private Sighting last;
    private int checkUntil;
    private int defenseTick = -1, lookUntil = -1;
    private boolean sawDrop;
    private int victim = -1, attackedAt, deaths;

    static boolean applies(Task task) {
        return task != null && (task.kind() == TaskKind.COLLECT_DROPS
            || task.kind() == TaskKind.HUNT_ENTITY && !FoodRecovery.hunt(task));
    }

    static Item material(String species) {
        return switch (species) {
            case "blaze" -> Items.BLAZE_ROD;
            case "enderman" -> Items.ENDER_PEARL;
            case "spider", "cave_spider" -> Items.STRING;
            case "skeleton", "stray", "bogged" -> Items.ARROW;
            default -> null;
        };
    }

    LootOrder(Task task, ToIntFunction<Item> count, int tick) {
        owner = task;
        blaze = BlazeVolley.hunting(task) ? new BlazeHunt() : null;
        enderman = EndermanHunt.ordered(task) ? new EndermanHunt() : null;
        item = task.kind() == TaskKind.COLLECT_DROPS
            ? TaskRunner.requestedDrop(task) : material(FoodRecovery.target(task));
        any = task.kind() == TaskKind.COLLECT_DROPS && item == null;
        if (item != null) before = count.applyAsInt(item);
        checkUntil = tick + 20;
    }

    Item item() { return item; }
    int before() { return before; }
    boolean any() { return any; }
    boolean sawDrop() { return sawDrop || gained > 0; }
    boolean witnessedDrop() { return sawDrop; }

    /** Unmapped species have a defeat quota. A defensive swing at a different
     * mob and the disappearance of a target cannot satisfy that quota. */
    void attacked(int id, int tick) {
        if (item != null && blaze == null || owner.kind() != TaskKind.HUNT_ENTITY || id == -1
                || !pursuit.tracking() || !pursuit.accepts(id, tick)) return;
        victim = id;
        attackedAt = tick;
    }

    void observeDeath(int tick, IntPredicate confirmedDead) {
        if (victim == -1) return;
        if (tick - attackedAt <= 16) {
            if (!confirmedDead.test(victim)) return;
            // Release a confirmed fallen Blaze for the next close target.
            // Only a pickup can satisfy the material order.
            if (blaze == null) deaths++;
            else blaze.defeated(tick);
            pursuit.retire(tick);
        }
        victim = -1;
    }

    /** Only an inventory observation can settle a material claim. Use a high-water
     * mark so moving a stack through the cursor cannot count it again. */
    boolean acquired(ToIntFunction<Item> count, int tick) {
        if (item == null) return !any && deaths >= Math.max(1, owner.count());
        if (item == Items.AIR) return false;
        int now = count.applyAsInt(item) - before;
        if (now > gained) {
            gained = now;
            if (blaze != null) {
                blaze.collected();
                pursuit.forgetQuarry();
            }
            forgetDrop();
            checkUntil = tick + 20;
        }
        return gained >= (any ? 1 : Math.max(1, owner.count()));
    }

    String report() {
        if (item == null && !any) return "observed " + deaths + " " + FoodRecovery.target(owner) + " deaths after melee";
        if (item == null || item == Items.AIR) return "no pickup confirmed";
        return "gained " + gained + " " + Registries.ITEM.getId(item).getPath()
            + " of " + (any ? 1 : Math.max(1, owner.count())) + " requested";
    }

    boolean accepts(Item seen, int tick) {
        return item == seen || any && recent(tick) == null;
    }

    void sight(Item seen, int id, Vec3d at, int tick, ToIntFunction<Item> count) {
        if (!accepts(seen, tick)) return;
        if (any && item != seen) {
            item = seen;
            before = count.applyAsInt(item);
        }
        last = new Sighting(id, at, tick);
        lookUntil = -1;
        sawDrop = true;
        checkUntil = tick + 24;
    }

    void forgetDrop() {
        last = null;
        lookUntil = -1;
    }

    void defense(int tick) { defenseTick = tick; }

    void seeQuarry(int id, Vec3d position, int tick) {
        pursuit.sight(id, position, tick, false);
        if (interruptedDrop() == null) lookUntil = -1;
    }

    Sighting interruptedDrop() {
        return last != null && last.tick() <= defenseTick ? last : null;
    }

    boolean interruptedQuarry(int tick) {
        return pursuit.interruptedSight(defenseTick, tick);
    }

    boolean checkingQuarry(int tick) {
        return (lookUntil < 0 || tick < lookUntil) && interruptedQuarry(tick);
    }

    /** The first safe tick can be much later than pickup contact. Start one
     * short look from a real sighting. More defense cannot restart the look. */
    Vec3d lookAfterDefense(Vec3d from, int tick) {
        if (lookUntil >= 0 && tick >= lookUntil) return null;
        Sighting drop = interruptedDrop();
        Vec3d point;
        if (drop != null) {
            if ((lookUntil < 0 && tick - drop.tick() > 60) || from.squaredDistanceTo(drop.position()) > 18 * 18)
                return null;
            point = drop.position();
        } else {
            if (!checkingQuarry(tick) || from.squaredDistanceTo(pursuit.lastSeen()) > 28 * 28) return null;
            point = pursuit.lastSeen().add(0, .35, 0);
        }
        if (lookUntil < 0) lookUntil = tick + 16;
        return point;
    }

    Sighting recent(int tick) { return tick <= checkUntil ? last : null; }
    boolean checking(int tick) { return tick <= checkUntil; }
}
