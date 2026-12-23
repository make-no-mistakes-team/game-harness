package io.gameharness.survival;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A brief sighting gap is not a reason to switch quarry. Never retain a live, hidden entity. */
final class HuntPursuit {
    record Lead(int id, Vec3d pos, int tick, boolean fish) {}

    /** A reserve shortage can justify picking up food without justifying a chase.
     * Only incidental work uses this gate. Direct food and species orders use Mode. */
    record Opportunity(boolean urgent, boolean woodFirst, boolean primaryReady, int stock,
                       int hunger, double weaponScore) {
        boolean efficient(boolean inReach, float preyHealth) {
            return urgent || weaponScore >= 7 || inReach && preyHealth <= 1;
        }

        boolean canRetrieve(boolean room, boolean supported, boolean surfaceFish) {
            return room && (urgent || supported || surfaceFish);
        }

        boolean admits(boolean inReach, boolean levelLane, double distance, float preyHealth) {
            if (urgent) return true;
            if (primaryReady || stock >= 3 || stock > 0 && hunger >= 17) return false;
            // A wounded animal already in reach can be finished even by hand.
            // A pickaxe is not a reason to interrupt tool preparation for a herd.
            if (!efficient(inReach, preyHealth)) return false;
            return inReach || !woodFirst && stock == 0 && levelLane && distance <= 5;
        }

        double rank(double distance, double dy, boolean substantial, boolean inReach, float preyHealth) {
            return score(distance, dy, substantial) - (inReach ? 4 : 0) - (preyHealth <= 1 ? 2 : 0);
        }
    }

    enum Mode {
        PASS_BY, FORAGE, SPECIES;

        /** A rabbit runs before a slow melee chase reaches it. Preserve an
         * explicit hunt, a real contact and a last chance when starving. */
        boolean chaseRabbit(double weapon, int hunger, boolean contact, boolean pursuing, double distance) {
            if (this == SPECIES || contact || pursuing) return true;
            if (this == PASS_BY) return weapon >= 4 && distance <= 5;
            return distance <= (weapon >= 4 || hunger <= 3 ? 9 : 4);
        }

        /** A fish on the far side of the water is not an incidental meal. */
        boolean affordable(boolean fish, boolean inReach, double distance, double dy, float health) {
            if (inReach) return true;
            if (health <= 6 && (fish || distance > 10 || Math.abs(dy) > 2)) return false;
            if (fish && this != SPECIES) return this == FORAGE && distance <= 8 && Math.abs(dy) <= 2;
            return this == PASS_BY ? distance <= 12 && Math.abs(dy) <= 4 : distance <= 40 && Math.abs(dy) <= 12;
        }
    }

    // Perception supplies nearest first. Keep only a position per species, never a hidden entity.
    private final Map<String, Lead> recent = new HashMap<>();
    private final Map<Integer, Integer> retryAfter = new HashMap<>();
    private int id = -1;
    private Vec3d lastSeen;
    private int sightTick;
    private int deadline;
    private int followUpUntil;
    private double bestDistance;
    private int progressTick;
    private boolean checking, fishing, sawTarget, reached;
    private int collected, lastInventoryDelta;
    private Vec3d failedSchool;
    private int avoidUntil;
    private TaskRunner.Task detour;
    private Vec3d departure;
    private int startingFood, nextDetour;
    private float lowestHealth;

    void beginDetour(TaskRunner.Task work, Vec3d from, int stock) {
        detour = work;
        departure = from;
        startingFood = stock;
    }

    boolean incidental() { return detour != null; }
    boolean belongsTo(TaskRunner.Task work) { return detour != null && detour == work; }

    boolean canStart(int tick) { return tick >= nextDetour; }

    boolean continuing(TaskRunner.Task work, Vec3d at, int stock, boolean urgent) {
        return belongsTo(work) && stock <= startingFood
            && departure.squaredDistanceTo(at) <= (urgent ? 144 : 64);
    }

    static Pathfinder.Options incidentalPath() {
        return new Pathfinder.Options(false, true, false, false, false, true, 1, 0);
    }

    // Visible damage can justify time for a second swing. It never credits
    // an item, extends the deadline, or renews the displacement allowance.
    void observeHealth(float health, int tick) {
        if (reached && health < lowestHealth) progressTick = tick;
        lowestHealth = Math.min(lowestHealth, health);
    }

    void remember(String species, int candidate, Vec3d pos, int tick) {
        if (tick < retryAfter.getOrDefault(candidate, 0)) return;
        Lead previous = recent.get(species);
        if (previous == null || previous.tick() != tick) {
            recent.put(species, new Lead(candidate, pos, tick, FoodRecovery.fishing(species)));
        }
    }

    boolean avoidedSchool(Vec3d pos, int tick) {
        return tick < avoidUntil && failedSchool.squaredDistanceTo(pos) < 36;
    }

    Lead recall(String species, Vec3d from, int tick) {
        return recall(species, from, tick, 20);
    }

    Lead recall(String species, Vec3d from, int tick, float health) {
        Mode mode = species == null ? Mode.FORAGE : Mode.SPECIES;
        Lead best = null;
        double nearest = 40 * 40;
        for (var entry : recent.entrySet()) {
            Lead lead = entry.getValue();
            if (species != null && !species.equals(entry.getKey()) || tick - lead.tick() > 300
                    || !accepts(lead.id(), tick) || lead.fish() && avoidedSchool(lead.pos(), tick)) continue;
            double distance = from.squaredDistanceTo(lead.pos());
            if (species == null && "rabbit".equals(entry.getKey())) continue;
            // A remembered school moves too quickly for a general food search.
            if (lead.fish() && species == null && tick - lead.tick() > 40) continue;
            if (distance < nearest && mode.affordable(lead.fish(), false, Math.sqrt(distance), lead.pos().y - from.y, health)) {
                best = lead;
                nearest = distance;
            }
        }
        return best;
    }

    void beginOrder() {
        release();
        sawTarget = false;
        collected = lastInventoryDelta = 0;
    }

    /** A disappearing mob is not a catch. Count new drops even if a reflex ate a previous one. */
    int collected(int inventoryDelta) {
        if (inventoryDelta > lastInventoryDelta) {
            collected += inventoryDelta - lastInventoryDelta;
            forgetQuarry();
        }
        lastInventoryDelta = inventoryDelta;
        return collected;
    }

    void spotted() { sawTarget = true; }
    boolean sawTarget() { return sawTarget; }
    boolean fishing() { return fishing; }

    void check(Lead lead, int tick) {
        sight(lead.id(), lead.pos(), tick, false, lead.fish());
        checking = true;
        deadline = Math.min(tick + 120, lead.tick() + 320);
    }

    Vec3d lastSeen() { return lastSeen; }
    boolean tracking() { return id != -1; }
    boolean inspecting(int tick) { return checking && tick - sightTick < 8; }
    boolean committed(int tick) {
        if (tracking() && tick < followUpUntil) return true;
        return tracking() && tick <= deadline && (checking || tick - sightTick <= (fishing ? 40 : 18));
    }

    // A hit near the end of a long approach needs a full axe recharge
    // and a chance to reacquire the fleeing animal. Never extend a
    // pass-by detour, grant another chase for each swing or credit a kill.
    void struck(int tick) {
        if (!tracking() || incidental() || fishing || followUpUntil != 0) return;
        followUpUntil = tick + 40;
        deadline = Math.max(deadline, tick + 80);
        progressTick = tick;
    }

    boolean checkAfterStrike(int tick, double distance) {
        return tracking() && tick < followUpUntil && distance <= 4;
    }

    /** A defense interruption may justify one look without renewing the
     * pursuit deadline. A recalled lead alone is not a sighting. */
    boolean interruptedSight(int defenseTick, int tick) {
        return tracking() && !checking && sightTick <= defenseTick && tick <= deadline && tick - sightTick <= 90;
    }

    boolean accepts(int candidate, int tick) {
        return tracking() ? candidate == id : tick >= retryAfter.getOrDefault(candidate, 0);
    }

    void sight(int candidate, Vec3d pos, int tick, boolean opportunistic) {
        sight(candidate, pos, tick, opportunistic, false);
    }

    void sight(int candidate, Vec3d pos, int tick, boolean opportunistic, boolean fish) {
        if (id != candidate) {
            id = candidate;
            followUpUntil = 0;
            deadline = tick + (opportunistic ? 120 : 180);
            bestDistance = Double.POSITIVE_INFINITY;
            progressTick = tick;
            reached = false;
            lowestHealth = Float.POSITIVE_INFINITY;
        }
        checking = false;
        fishing = fish;
        sawTarget = true;
        lastSeen = pos;
        sightTick = tick;
    }

    /** Reaching melee late still leaves time to aim, recharge and land a second hit. */
    void contact(int tick) {
        if (reached) return;
        reached = true;
        progressTick = tick;
        deadline = Math.max(deadline, tick + 45);
    }

    boolean closing(double distance, int tick) {
        if (distance < bestDistance - .75) {
            bestDistance = distance;
            progressTick = tick;
        }
        return tick - progressTick < 70;
    }

    void release() {
        id = -1;
        lastSeen = null;
        detour = null;
        departure = null;
        checking = fishing = false;
    }

    void forgetQuarry() {
        if (!tracking()) return;
        recent.values().removeIf(lead -> lead.id() == id);
        release();
    }

    void retire(int tick) {
        if (tracking()) {
            if (incidental()) nextDetour = tick + 80;
            retryAfter.values().removeIf(until -> until <= tick);
            retryAfter.put(id, tick + 160);
            if (fishing) {
                failedSchool = lastSeen;
                avoidUntil = tick + 200;
            }
            forgetQuarry();
        }
    }

    /** Only close the final few metres on a witnessed, breathable surface with a return bank. */
    static boolean waterline(Vec3d from, Vec3d fish, ShoreExit exit, int tick, ShoreExit.Probe probe) {
        if (from.squaredDistanceTo(fish) > 12) return false;
        BlockPos water = ShoreExit.surface(BlockPos.ofFloored(fish), probe);
        return fish.y >= water.getY() - 1 && FoodRecovery.floatingReach(from, fish, water, probe)
            && exit.findBank(water, tick, Math.atan2(from.z - fish.z, from.x - fish.x), probe) != null;
    }

    static boolean needsFood(int ready, int raw, int hunger, float health, boolean preparing) {
        if (raw > 0 && (preparing || FoodRecovery.needed(health, hunger) && (ready == 0 || raw >= 3))) return false;
        return ready + raw < (hunger < 17 ? 8 : 6);
    }

    static double score(double distance, double verticalGap, boolean substantial) {
        return distance + Math.abs(verticalGap) * 1.7 - (substantial ? 2 : 0);
    }
}
