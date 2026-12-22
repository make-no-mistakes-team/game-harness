package io.gameharness.survival;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.List;
import java.util.Set;
import java.util.function.ToIntFunction;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.BlazeEntity;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A single local attempt attached to one physical journey. It never replaces
 * the parent in the ledger or lends its target to a defensive counterattack. */
final class Encounter {
    record Grant(String job, String target, int radius, int ticks, int arrows, int keepArrows, boolean revoke) {
        Grant {
            if (!revoke && (job.isBlank() || job.length() > 120 || !Set.of("blaze", "enderman").contains(target)
                    || radius < 2 || radius > 18 || ticks < 20 || ticks > 600
                    || arrows < 0 || arrows > 16 || keepArrows < 0 || keepArrows > 64
                    || "enderman".equals(target) && arrows != 0)) throw new IllegalArgumentException("invalid encounter");
        }
    }

    static Grant parse(JsonElement value) {
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonObject()) throw new IllegalArgumentException("invalid encounter");
        var obj = value.getAsJsonObject();
        if (obj.size() == 1 && obj.has("revoke") && obj.getAsJsonPrimitive("revoke").isBoolean()
                && obj.get("revoke").getAsBoolean()) return new Grant("", "", 0, 0, 0, 0, true);
        if (!obj.keySet().equals(Set.of("job", "target", "radius", "ticks", "arrows", "keepArrows"))
                || !obj.getAsJsonPrimitive("job").isString() || !obj.getAsJsonPrimitive("target").isString())
            throw new IllegalArgumentException("invalid encounter");
        return new Grant(obj.get("job").getAsString(), obj.get("target").getAsString(), integer(obj, "radius"),
            integer(obj, "ticks"), integer(obj, "arrows"), integer(obj, "keepArrows"), false);
    }

    private static int integer(JsonObject obj, String name) {
        var n = obj.getAsJsonPrimitive(name);
        if (!n.isNumber()) throw new IllegalArgumentException("invalid encounter budget");
        return n.getAsBigDecimal().intValueExact();
    }

    record Target(int id, String species, Vec3d at, boolean angry, float health) {}

    private Grant grant;
    private String id;
    private int revised = -1;
    private LootOrder claim;
    private Vec3d origin;
    private int entity, bound, arrows, allowance, melee, lastSeen;
    private int approvedAt, gainingAt, deadline, actedAt, lastShot;
    private boolean paid, drewGaze;
    private String stopped, result;
    private TaskRunner.TaskReceipt receipt;

    void clear() {
        grant = null;
        claim = null;
        origin = null;
        stopped = result = null;
        receipt = null;
        paid = drewGaze = false;
        melee = arrows = 0;
        gainingAt = approvedAt = revised = actedAt = lastShot = -1;
    }

    static boolean travel(Task job) {
        return job != null && ("model".equals(job.source()) || "field".equals(job.source()))
            && switch (job.kind()) {
                case EXPLORE, EXPLORE_CAVE, NAVIGATE, DIG_DOWN -> true;
                default -> false;
            };
    }

    String refusal(Grant next, int basis, List<Task> jobs, boolean expired) {
        if (next == null || next.revoke()) return "";
        if (basis < revised) return "encounter changed since observation";
        if (claim != null && result == null) return "settle or revoke the current encounter first";
        if (!expired && jobs.stream().noneMatch(job -> travel(job) && job.id().equals(next.job())))
            return "encounter needs a live physical travel job";
        return "";
    }

    void accept(String plan, Grant next, boolean replace, int tick) {
        if (next == null && !replace) return;
        if (grant != null && result == null && (next == null || next.revoke())) {
            stop("permission withdrawn", tick);
            return;
        }
        clear();
        revised = tick;
        if (next != null && !next.revoke()) {
            grant = next;
            id = plan + "-encounter";
        }
    }

    boolean follows(Task parent) {
        return grant != null && result == null && travel(parent) && parent.id().equals(grant.job());
    }

    boolean open() { return grant != null && result == null; }
    boolean bound() { return open() && claim != null; }
    boolean controls(Task parent) { return bound() && follows(parent); }
    boolean settling() { return stopped != null || gainingAt >= 0; }
    boolean checkingGain() { return gainingAt >= 0; }
    boolean acted(int tick) { return actedAt == tick; }
    void acting(int tick) { actedAt = tick; }
    boolean owns(Task order) { return bound() && order == claim.owner; }
    LootOrder claim() { return claim; }
    int entity() { return entity; }

    Task order(Task parent) {
        return controls(parent) && approvedAt >= 0 && !settling() ? claim.owner : parent;
    }

    private boolean inside(Vec3d at) { return origin.squaredDistanceTo(at) <= grant.radius() * grant.radius(); }

    private static String species(Entity mob) {
        return mob instanceof BlazeEntity ? "blaze" : mob instanceof EndermanEntity ? "enderman" : "";
    }

    LivingEntity visible(Perception sight, Vec3d from) {
        for (var mob : sight.visibleLiving()) {
            if (claim == null && from.squaredDistanceTo(mob.getPos()) > grant.radius() * grant.radius()) break;
            if ((claim == null || mob.getId() == entity) && mob.isAlive() && mob.canHit() && !mob.isSpectator()
                    && species(mob).equals(grant.target())) return mob;
        }
        return null;
    }

    static Target sighting(LivingEntity mob) {
        return mob == null ? null : new Target(mob.getId(), species(mob), mob.getPos(),
            mob instanceof EndermanEntity e && e.isAngry(), mob.getHealth());
    }

    /** Bind sight and baseline together, even if a reflex owns the whole fight.
     * With no settled stock observation, neither a new claim nor a new attack
     * is permitted. Preserve a paid claim during an interruption. */
    void observe(Task parent, int tick, Vec3d from, Target seen, ToIntFunction<Item> stock) {
        approvedAt = -1;
        if (!open()) return;
        if (claim == null) {
            if (!follows(parent) || stock == null || seen == null || seen.id() == -1
                    || !grant.target().equals(seen.species())
                    || from.squaredDistanceTo(seen.at()) > grant.radius() * grant.radius()) return;
            var hunt = new Task(id, TaskKind.HUNT_ENTITY, grant.target(), 1, null, parent.safeMode(), "encounter");
            claim = new LootOrder(hunt, stock, tick);
            allowance = Math.min(grant.arrows(), Math.max(0, stock.applyAsInt(Items.ARROW) - grant.keepArrows()));
            origin = from;
            entity = seen.id();
            revised = bound = lastSeen = tick;
            deadline = tick + grant.ticks();
        }
        if (stock != null && stock.applyAsInt(claim.item()) > claim.before()) {
            if (gainingAt == tick - 1 && claim.acquired(stock, tick)) {
                finish("completed", "stable inventory gain", tick);
                return;
            }
            gainingAt = tick;
        } else gainingAt = -1;
        if (!follows(parent) || !inside(from)) stop("left encounter scope", tick);
        if (!bound()) return;
        // A pickup already in the bag may still settle a retired claim. Once
        // a new order has established its own baseline for this material, a
        // later gain must not satisfy both requests.
        if (stock != null && !checkingGain() && conflictingOrder(parent)) {
            finish("partial", "new order tracking this material", tick);
            return;
        }
        if (tick >= deadline) {
            stop("encounter time limit", tick);
            if (bound() && tick >= deadline + 20) finish("partial", stopped, tick);
            return;
        }
        if (stopped != null) return;
        if (seen == null || seen.id() != entity || !seen.species().equals(grant.target())) {
            if (tick - lastSeen > 40) stop("lost sight of target", tick);
            return;
        }
        if (!inside(seen.at())) {
            stop("target left encounter scope", tick);
            return;
        }
        lastSeen = tick;
        claim.seeQuarry(entity, seen.at(), tick);
        claim.pursuit.observeHealth(seen.health(), tick);
        if (claim.enderman != null) claim.enderman.sight(entity, seen.angry(), tick);
        if (stock != null && !settling()) approvedAt = tick;
    }

    private boolean conflictingOrder(Task work) {
        if (!LootOrder.applies(work)) return false;
        if (work.kind() == TaskKind.HUNT_ENTITY) return LootOrder.material(FoodRecovery.target(work)) == claim.item();
        var drop = TaskRunner.requestedDrop(work);
        return drop == null || drop == claim.item();
    }

    /** Current safety may withhold an opportunity without transferring it. */
    void pause() { approvedAt = -1; }

    boolean allows(Task order, int mob, int tick) {
        return owns(order) && entity == mob && approvedAt == tick && !settling() && tick < deadline;
    }

    boolean permits(Task order, Entity mob, ClientPlayerEntity player, Perception sight, int tick) {
        return mob != null && allows(order, mob.getId(), tick) && player.isAlive() && player.isOnGround()
            && !player.isOnFire() && !player.isTouchingWater() && !player.isInLava() && !player.hasVehicle()
            && !sight.hasIncomingArrow() && inside(player.getPos()) && inside(mob.getPos())
            && visible(sight, player.getPos()) == mob;
    }

    boolean canShoot(Task order, int mob, int tick, int carried) {
        return allows(order, mob, tick) && lastShot != tick && arrows < allowance && carried > grant.keepArrows();
    }

    void released(int tick, int carried) {
        allowance = Math.min(allowance, arrows + carried - grant.keepArrows());
        lastShot = tick;
        arrows++;
        paid = true;
    }
    void struck() { melee++; paid = true; }
    void challenged() { drewGaze = paid = true; }

    void defensiveHit(int mob) { if (bound() && entity == mob) paid = true; }

    void stop(String reason, int tick) {
        if (!open() || stopped != null) return;
        pause();
        stopped = reason;
        revised = tick;
        if (claim == null || !paid && !claim.sawDrop() && gainingAt < 0) finish("blocked", reason, tick);
        else deadline = Math.min(deadline, tick + 100);
    }

    /** Keep listening for a late pickup, without re-planning a refused walk. */
    void refusedWalk(String reason, int tick) {
        stop(reason, tick);
        if (bound()) {
            stopped = reason;
            deadline = Math.min(deadline, tick);
        }
    }

    private void finish(String outcome, String reason, int tick) {
        result = outcome;
        stopped = reason;
        revised = tick;
        String detail = reason + (claim == null ? "" : ", " + claim.report());
        receipt = new TaskRunner.TaskReceipt(id, "encounter", grant.target(), outcome, detail, tick);
    }

    TaskRunner.TaskReceipt takeReceipt() {
        var next = receipt;
        receipt = null;
        return next;
    }

    boolean canCollect(Task parent, Vec3d from, int tick) {
        return controls(parent) && tick < deadline && inside(from) && gainingAt < 0;
    }

    boolean acceptsDrop(Vec3d at) { return bound() && inside(at); }

    static boolean dry(Perception sight, BlockPos feet) {
        return Pathfinder.dry(sight.getObserved(feet)) && Pathfinder.dry(sight.getObserved(feet.up()))
            && Perception.isSolidSupport(sight.getObserved(feet.down()))
            && !sight.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ());
    }

    /** A visible flying mob does not establish a landing for its drops. */
    static BlockPos landing(Perception sight, BlockPos target) {
        for (int i = 0; i <= 5; i++) {
            BlockPos floor = target.down(i);
            if (!Pathfinder.dry(sight.getObserved(floor))) return null;
            if (dry(sight, floor)) return floor;
        }
        return null;
    }

    static boolean exit(Perception sight, BlockPos feet, BlockPos toward) {
        if (!dry(sight, feet)) return false;
        for (var side : Direction.Type.HORIZONTAL) {
            var next = feet.offset(side);
            if (next.getSquaredDistance(toward) >= feet.getSquaredDistance(toward) && dry(sight, next)) return true;
        }
        return false;
    }

    /** Only walk witnessed ground with no new cuts, construction, or blind
     * detours. The ordinary route executor will recheck the actual next step. */
    Pathfinder.Plan walk(Pathfinder paths, Perception sight, BlockPos feet, BlockPos destination) {
        if (!inside(Vec3d.ofBottomCenter(destination)) || !dry(sight, destination)) return null;
        var goal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) { return destination.equals(new BlockPos(x, y, z)); }
            public double heuristic(int x, int y, int z) {
                return Pathfinder.ticksEstimate(x, y, z, destination.getX(), destination.getY(), destination.getZ());
            }
            public boolean allowsStep(Pathfinder.Step step) {
                return step.toBreak().isEmpty() && step.toPlace().isEmpty() && inside(Vec3d.ofBottomCenter(step.to()))
                    && dry(sight, step.to());
            }
            public boolean acceptsPartial(int x, int y, int z) { return false; }
        };
        var plan = paths.search(sight, null, feet, goal, HuntPursuit.incidentalPath());
        return plan.complete() ? plan : null;
    }

    JsonObject state(int tick) {
        if (grant == null) return null;
        var out = new JsonObject();
        out.addProperty("id", id);
        out.addProperty("job", grant.job());
        out.addProperty("target", grant.target());
        out.addProperty("radius", grant.radius());
        out.addProperty("ticks", grant.ticks());
        out.addProperty("arrows", grant.arrows());
        out.addProperty("keepArrows", grant.keepArrows());
        out.addProperty("status", result != null ? result : claim == null ? "pending" : settling() ? "settling" : "bound");
        if (stopped != null) out.addProperty("reason", stopped);
        if (claim != null) {
            out.addProperty("entity", entity);
            out.addProperty("boundAt", bound);
            out.addProperty("x", origin.x);
            out.addProperty("y", origin.y);
            out.addProperty("z", origin.z);
            out.addProperty("ticksLeft", result == null ? Math.max(0, deadline - tick) : 0);
            out.addProperty("lastSeen", lastSeen);
            out.addProperty("baseline", claim.before());
            out.addProperty("melee", melee);
            out.addProperty("challenge", drewGaze);
            out.addProperty("sawDrop", claim.witnessedDrop());
            out.addProperty("released", arrows);
            out.addProperty("shotsLeft", result == null && !settling() ? allowance - arrows : 0);
            out.addProperty("stock", claim.report());
        }
        return out;
    }
}
