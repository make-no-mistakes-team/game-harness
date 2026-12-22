package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.item.BoatItem;
import net.minecraft.item.Item;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** One interrupted crossing can leave a paid boat on the beach. The last
 * mounted position buys a brief look, never movement or a strike by itself. */
final class BoatReturn {
    private AbstractBoatEntity mounted;
    private Item type;
    private int id, riddenAt;
    private Vec3d lastRide;
    private boolean running, triedIdle, triedOrder;
    private Task owner;
    private int started, lastSeen, contact;
    private Pathfinder.Plan path;
    private BoatRecovery recovery;
    private BlockPos bank;
    private double inland;
    private String status;

    void reset() {
        mounted = null;
        lastRide = null;
        path = null;
        bank = null;
        owner = null;
        recovery = null;
        running = triedIdle = triedOrder = false;
    }

    void mounted(AbstractBoatEntity boat, Item launched, int tick) {
        if (!(launched instanceof BoatItem) || Registries.ITEM.getId(launched).getPath().contains("_chest_")) return;
        if (mounted != boat) reset();
        mounted = boat;
        id = boat.getId();
        type = launched;
        lastRide = boat.getBoundingBox().getCenter();
        riddenAt = tick;
    }

    boolean running() { return running; }
    String status() { return status; }

    boolean canHandOff(Task next) {
        return running && owner == null && requested(next, type);
    }

    boolean returned(Task work, MinecraftClient client) {
        return running && work != null && (owner == work || canHandOff(work))
            && recovery != null && recovery.struck() && GuiHands.countItem(client.player, type) > 0;
    }

    void expire(BoatCrossing crossing, int tick) {
        if (mounted != null && !running && (crossing.recovered() || tick - riddenAt > 1800)) reset();
    }

    static boolean requested(Task work, Item boat) {
        if (!(boat instanceof BoatItem) || work == null || work.target() == null
                || work.kind() != TaskKind.CRAFT && work.kind() != TaskKind.USE_ITEM) return false;
        String item = VanillaRecipeCatalog.stripNamespace(work.target().trim().toLowerCase(java.util.Locale.ROOT));
        return "boat".equals(item) || item.equals(Registries.ITEM.getId(boat).getPath());
    }

    static boolean local(Vec3d pos, Vec3d last, int elapsed, boolean idle) {
        return last != null && elapsed >= 0 && elapsed <= 1800 && Math.abs(last.y - pos.y) <= 3
            && last.subtract(pos).horizontalLengthSquared() <= (idle ? 36 : 100);
    }

    static boolean exact(Object owned, int id, Item item, Object seen, int currentId, Item current,
                         boolean occupied, Vec3d last, Vec3d pos) {
        return owned != null && owned == seen && id == currentId && item == current && !occupied
            && last.squaredDistanceTo(pos) <= 4 * 4;
    }

    private boolean matches(AbstractBoatEntity boat) {
        return exact(mounted, id, type, boat, boat.getId(), boat.getPickBlockStack().getItem(),
            boat.hasPassengers(), lastRide, boat.getBoundingBox().getCenter());
    }

    static double inland(BlockPos p, Vec3d hull) {
        return Math.atan2(p.getZ() + .5 - hull.z, p.getX() + .5 - hull.x);
    }

    /** A reachable hit is useful only if we can collect from that tread
     * and still get back onto dry land when the item floats off the lip. */
    static boolean usable(BlockPos bank, Vec3d feet, Vec3d hull, ShoreExit.Probe probe) {
        if (!ShoreExit.dry(bank, probe) || feet.add(0, 1.62, 0).squaredDistanceTo(hull) > 3 * 3
                || Math.abs(hull.y - bank.getY()) > 1) return false;
        return BoatRecovery.reach(feet, hull, bank, inland(bank, hull), false, probe) != null;
    }

    static Pathfinder.Plan approach(Perception sight, BlockPos feet, Vec3d hull, ShoreExit.Probe probe,
                                    Predicate<BlockPos> permitted) {
        var walks = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, 10, Set.of(),
            (from, to) -> permitted.test(to) && ShoreExit.dry(to, probe)
                && !PortalWorksite.exposedDrop(sight, from, to));
        BlockPos best = null;
        double score = Double.POSITIVE_INFINITY;
        for (var entry : walks.entrySet()) {
            BlockPos p = entry.getKey();
            Vec3d at = Vec3d.ofBottomCenter(p);
            if (!usable(p, at, hull, probe)) continue;
            double cost = entry.getValue().distance() + 1.5 * at.distanceTo(hull);
            if (cost < score) {
                best = p;
                score = cost;
            }
        }
        return best == null ? null : PortalWorksite.path(walks, best);
    }

    private boolean stop(RouteExecutor route, ShoreExit exit, boolean wet, int tick) {
        if (path != null && route.currentPlan() == path) route.clear();
        if (wet && !exit.active() && bank != null && recovery != null && recovery.struck()) exit.land(bank, inland, tick);
        if (recovery != null && recovery.struck()) reset();
        running = false;
        path = null;
        bank = null;
        recovery = null;
        owner = null;
        return false;
    }

    boolean tick(MinecraftClient client, Perception sight, Motor motor, RouteExecutor route, ShoreExit exit,
                 ShoreExit.Probe probe, Predicate<BlockPos> permitted, Task work, BooleanSupplier authorized, int tick) {
        var player = client.player;
        boolean wet = player.isTouchingWater();
        if (mounted == null || !running && work != null && !requested(work, type)) return false;
        if (canHandOff(work)) {
            // Dispatch clears local walking plans. Reprice the remaining
            // dry steps without renewing the deadline or resetting a hit.
            owner = work;
            triedOrder = true;
            if (recovery == null) path = null;
        }
        if (!local(player.getPos(), lastRide, tick - riddenAt, work == null)
                || !authorized.getAsBoolean() || !BoatRecovery.safe(player, sight)
                || SafeDescent.countBoats(player) > 0
                || !InventoryTriage.canAccept(player.getInventory(), type.getDefaultStack(), false)
                || running && (owner != work || tick - started >= 120)) {
            return stop(route, exit, wet, tick);
        }
        boolean visible = sight.seesBoat(mounted);
        if (!running) {
            if (route.hasPlan() || wet || !player.isOnGround() || triedOrder
                    || work == null && (triedIdle || !visible)) return false;
            triedIdle = true;
            triedOrder = work != null;
            owner = work;
            started = lastSeen = tick;
            running = true;
        }
        if (recovery == null || !recovery.struck()) {
            if (!visible) {
                if (tick - lastSeen >= 14) return stop(route, exit, wet, tick);
                status = "checking the last boat position";
                motor.lookAtPoint(lastRide, Motor.LookMode.NORMAL);
                return true;
            }
            if (!matches(mounted)) return stop(route, exit, wet, tick);
            lastSeen = tick;
        }
        if (recovery == null) {
            if (wet) return stop(route, exit, true, tick);
            Vec3d hull = mounted.getBoundingBox().getCenter();
            if (path == null) {
                path = approach(sight, player.getBlockPos(), hull, probe, permitted);
                if (path == null) return stop(route, exit, false, tick);
                bank = path.bestNode();
                if (!path.isEmpty()) route.setPlan(path);
            }
            if (!path.isEmpty() && route.hasPlan() && path == route.currentPlan()) {
                var result = route.tick(tick, false);
                if (result == RouteExecutor.Status.RUNNING) {
                    status = "walking back to the deployed boat";
                    return true;
                }
                route.clear();
                if (result != RouteExecutor.Status.COMPLETE) return stop(route, exit, false, tick);
            }
            if (!player.isOnGround() || !player.getBlockPos().equals(bank)
                    || !usable(bank, player.getPos(), hull, probe)) return stop(route, exit, false, tick);
            inland = inland(bank, hull);
            contact = tick;
            recovery = new BoatRecovery(id, type, hull, bank, inland);
        }
        if (!recovery.tick(client, motor, sight, probe, tick, tick - contact,
                b -> authorized.getAsBoolean() && b == mounted && sight.seesBoat(b) && matches(b)))
            return stop(route, exit, wet, tick);
        status = recovery.status();
        return true;
    }
}
