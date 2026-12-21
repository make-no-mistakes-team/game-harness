package io.gameharness.survival;

import net.minecraft.client.MinecraftClient;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.CrossbowItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Aimed bow and arrow-loaded crossbow shots through ordinary item-use controls. */
final class DragonBow {
    static final double SPEED = 3.0, DRAG = (double) 0.99f, GRAVITY = 0.05;
    static final double CROSSBOW_SPEED = (double) 3.15f;
    record Solution(Vec3d direction, double flightTicks) {}

    private final MinecraftClient client;
    private final Motor motor;
    private boolean drawing, obstructed;
    private int shots, nextShot, started;
    private int loadingUntil;
    private double lastReleaseError;
    private double maxTargetDistanceAtRelease;

    DragonBow(MinecraftClient client, Motor motor) { this.client = client; this.motor = motor; }
    boolean drawing() { return drawing; }
    boolean obstructed() { return obstructed; }
    int shots() { return shots; }
    double lastReleaseErrorDegrees() { return lastReleaseError; }
    double maxTargetDistanceAtRelease() { return maxTargetDistanceAtRelease; }

    boolean hasAmmo() {
        var player = client.player;
        if (player == null) return false;
        for (int i = 0; i < player.getInventory().size(); i++) {
            var weapon = player.getInventory().getStack(i);
            if (usableWeapon(weapon, player.getProjectileType(weapon))) return true;
        }
        return false;
    }

    static boolean usableWeapon(ItemStack weapon, ItemStack ammunition) {
        if (!weapon.isOf(Items.BOW) && !weapon.isOf(Items.CROSSBOW)) return false;
        if (weapon.getMaxDamage() > 0 && weapon.getDamage() >= weapon.getMaxDamage()) return false;
        if (CrossbowItem.isCharged(weapon)) return loadedArrows(weapon);
        // Vanilla Infinity still requires one arrow. getProjectileType also handles held and tipped arrows.
        return arrow(ammunition);
    }

    private static boolean arrow(ItemStack stack) {
        return !stack.isEmpty() && (stack.isOf(Items.ARROW) || stack.isOf(Items.SPECTRAL_ARROW) || stack.isOf(Items.TIPPED_ARROW));
    }

    private static boolean loadedArrows(ItemStack stack) {
        var projectiles = stack.get(DataComponentTypes.CHARGED_PROJECTILES);
        return stack.isOf(Items.CROSSBOW) && projectiles != null && !projectiles.isEmpty()
            && projectiles.getProjectiles().stream().allMatch(DragonBow::arrow);
    }

    /** Target and velocity must come from the caller's current visual observation. */
    String tick(Vec3d target, Vec3d velocity, int tick) {
        obstructed = false;
        var player = client.player;
        if (player == null || client.world == null || client.interactionManager == null
                || client.currentScreen != null || target == null || velocity == null) {
            reset();
            return "waiting for a visible bow target";
        }
        if (tick < nextShot) return "settling after the arrow";
        var inventory = player.getInventory();
        int slot = -1;
        if (usableWeapon(player.getMainHandStack(), player.getProjectileType(player.getMainHandStack()))) slot = inventory.selectedSlot;
        if (slot < 0) for (int i = 0; i < 9; i++) {
            var weapon = inventory.getStack(i);
            if (usableWeapon(weapon, player.getProjectileType(weapon))) { slot = i; if (loadedArrows(weapon)) break; }
        }
        if (slot < 0) {
            reset();
            return hasAmmo() ? "ranged weapon needed in the hotbar" : "ranged weapon and arrows needed";
        }
        var weapon = inventory.getStack(slot);
        boolean crossbow = weapon.isOf(Items.CROSSBOW);
        if (player.isUsingItem() && !player.getActiveItem().isOf(Items.BOW) && !player.getActiveItem().isOf(Items.CROSSBOW)) {
            drawing = false;
            return "finishing the current item use";
        }
        Vec3d origin = player.getEyePos().add(0, -0.1, 0);
        Vec3d movement = player.getMovement();
        // CrossbowItem uses the direction overload, which does not inherit shooter movement.
        Vec3d inherited = crossbow ? Vec3d.ZERO : new Vec3d(movement.x, player.isOnGround() ? 0 : movement.y, movement.z);
        double speed = crossbow ? CROSSBOW_SPEED : SPEED;
        Solution solution = solve(origin, target, velocity, inherited, speed);
        if (solution == null) { reset(); return "target outside bow range"; }
        // The motor turns the actual view. Arrow creation uses that view on release.
        double targetSpeed = velocity.length();
        motor.lookAtPoint(player.getEyePos().add(solution.direction().multiply(30)),
            targetSpeed > 0.03 ? Motor.LookMode.COMBAT : Motor.LookMode.FINE);
        if (!clearArc(origin, solution, inherited, speed)) {
            reset();
            obstructed = true;
            return "bow trajectory blocked";
        }
        inventory.selectedSlot = slot;
        double tolerance = aimTolerance(origin.distanceTo(target), targetSpeed);
        Vec3d actualDirection = Vec3d.fromPolar(player.getPitch(), player.getYaw());
        double error = alignmentError(actualDirection, solution.direction());
        boolean aligned = error <= tolerance;
        if (crossbow && loadedArrows(weapon)) {
            drawing = false;
            if (player.isUsingItem()) client.interactionManager.stopUsingItem(player);
            if (aligned && clearArc(origin, new Solution(actualDirection, solution.flightTicks()), inherited, speed)
                    && motor.requestUseOnce()) {
                recordShot(tick, error, target);
                return "firing an aimed crossbow bolt";
            }
            return "aiming the loaded crossbow";
        }
        if (crossbow && tick < loadingUntil) return "waiting for the crossbow to finish loading";
        if (!player.isUsingItem()) {
            if (drawing && tick - started < 5) { motor.requestHoldUse(); return "drawing the bow"; }
            drawing = motor.requestUseOnce();
            if (drawing) { started = tick; motor.requestHoldUse(); }
            return drawing ? "drawing the bow" : "readying the bow";
        }
        drawing = true;
        if (crossbow) {
            if (player.getItemUseTime() >= CrossbowItem.getPullTime(weapon, player)) {
                client.interactionManager.stopUsingItem(player);
                drawing = false;
                loadingUntil = tick + 10;
                return "loading the charged crossbow";
            }
            motor.requestHoldUse();
            return "charging the crossbow";
        }
        if (player.getItemUseTime() >= 20 && error <= tolerance
                && clearArc(origin, new Solution(actualDirection, solution.flightTicks()), inherited, speed)) {
            // Release through vanilla while the checked view and trajectory still agree.
            client.interactionManager.stopUsingItem(player);
            drawing = false;
            recordShot(tick, error, target);
            return "releasing an aimed arrow";
        }
        motor.requestHoldUse();
        return "tracking the target with a drawn bow";
    }

    private void recordShot(int tick, double error, Vec3d target) {
        shots++;
        lastReleaseError = error;
        maxTargetDistanceAtRelease = Math.max(maxTargetDistanceAtRelease, client.player.getEyePos().distanceTo(target));
        nextShot = tick + 6;
    }

    /** A flying target changes bearing while the hand turns. Allow a bounded body-sized miss
     * around its predicted point, while stationary crystal shots retain fine alignment. */
    static double aimTolerance(double distance, double targetSpeed) {
        if (targetSpeed <= 0.03)
            return Math.max(0.35, Math.min(1.0, Math.toDegrees(Math.atan2(0.45, distance))));
        double radius = 0.7 + Math.min(1.5, targetSpeed * 1.5);
        return Math.max(0.65, Math.min(3.0, Math.toDegrees(Math.atan2(radius, distance))));
    }

    /** View directions stay continuous across the yaw wrap and when the target passes overhead. */
    static double alignmentError(Vec3d actual, Vec3d desired) {
        double lengths = actual.length() * desired.length();
        if (lengths < 1e-12 || !Double.isFinite(lengths)) return Double.POSITIVE_INFINITY;
        return Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, actual.dotProduct(desired) / lengths))));
    }

    /** Switching hotbar slots cancels a charged bow before the normal release packet. */
    void reset() {
        obstructed = false;
        var player = client.player;
        if (drawing && player != null && client.interactionManager != null
                && player.isUsingItem() && (player.getActiveItem().isOf(Items.BOW) || player.getActiveItem().isOf(Items.CROSSBOW))) {
            player.getInventory().selectedSlot = (player.getInventory().selectedSlot + 1) % 9;
            // Vanilla synchronizes the selected slot before RELEASE_USE_ITEM.
            client.interactionManager.stopUsingItem(player);
        }
        drawing = false;
        loadingUntil = 0;
    }

    private boolean clearArc(Vec3d origin, Solution shot, Vec3d inherited, double speed) {
        Vec3d position = origin, velocity = shot.direction().multiply(speed).add(inherited);
        for (double t = 0; t < shot.flightTicks(); t++) {
            Vec3d next = position.add(velocity.multiply(Math.min(1, shot.flightTicks() - t)));
            var hit = client.world.raycast(new RaycastContext(position, next,
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, client.player));
            if (hit.getType() != HitResult.Type.MISS) return false;
            position = next;
            velocity = velocity.multiply(DRAG).add(0, -GRAVITY, 0);
        }
        return true;
    }

    /** Earliest intercept under vanilla's discrete drag and gravity, with linear target motion. */
    static Solution solve(Vec3d origin, Vec3d target, Vec3d targetVelocity, Vec3d inherited) {
        return solve(origin, target, targetVelocity, inherited, SPEED);
    }

    static Solution solve(Vec3d origin, Vec3d target, Vec3d targetVelocity, Vec3d inherited, double speed) {
        if (!finite(origin) || !finite(target) || !finite(targetVelocity) || !finite(inherited)
                || !Double.isFinite(speed) || speed <= 0 || origin.squaredDistanceTo(target) < 0.25) return null;
        Vec3d delta = target.subtract(origin);
        double low = 0.05;
        for (double high = 0.25; high <= 100; high += 0.25) {
            if (required(delta, targetVelocity, inherited, high).lengthSquared() <= speed * speed) {
                for (int i = 0; i < 35; i++) {
                    double middle = (low + high) / 2;
                    if (required(delta, targetVelocity, inherited, middle).lengthSquared() > speed * speed) low = middle;
                    else high = middle;
                }
                return new Solution(required(delta, targetVelocity, inherited, high).normalize(), high);
            }
            low = high;
        }
        return null;
    }

    private static Vec3d required(Vec3d delta, Vec3d targetVelocity, Vec3d inherited, double t) {
        int whole = (int) t;
        double fraction = t - whole;
        double factor = (1 - Math.pow(DRAG, whole)) / (1 - DRAG);
        double gravity = GRAVITY / (1 - DRAG) * (whole - factor + fraction * (1 - Math.pow(DRAG, whole)));
        factor += fraction * Math.pow(DRAG, whole);
        return delta.add(targetVelocity.multiply(t)).add(0, gravity, 0).multiply(1 / factor).subtract(inherited);
    }

    private static boolean finite(Vec3d value) {
        return value != null && Double.isFinite(value.x) && Double.isFinite(value.y) && Double.isFinite(value.z);
    }
}
