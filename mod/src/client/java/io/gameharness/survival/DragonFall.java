package io.gameharness.survival;

import com.google.gson.JsonObject;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.RaycastContext;

/** Starts the shared fall controller early enough to turn after a dragon launch. */
final class DragonFall {
    private final MinecraftClient client;
    private final Motor motor;
    private final SafeDescent descent;
    private final DragonBow bow;
    private final Perception perception;
    private final DragonSight sight;
    private ClientPlayerEntity previousPlayer;
    private double takeoffY = Double.NaN, peakY;
    private boolean armed, touchedWater, usedBucket;
    private int waterSlot = -1, episodes, bucketUses, waterContacts, recoveries, protectedLandings;
    private int previousWaterSlot = -1, placedAt;
    private BlockPos waterSource;
    private final Reclaim reclaim = new Reclaim();
    private final Pathfinder pathfinder = new Pathfinder();
    private final RouteExecutor route;
    private int replan, lastReturn;
    private boolean revisited;
    private String status = "fall protection ready";

    DragonFall(MinecraftClient client, Motor motor, SafeDescent descent, DragonBow bow,
               Perception perception, DragonSight sight) {
        this.client = client;
        this.motor = motor;
        this.descent = descent;
        this.bow = bow;
        this.perception = perception;
        this.sight = sight;
        route = new RouteExecutor(client, motor, perception);
    }

    /** A click can miss or its inventory update can be delayed. Danger pauses local recovery. */
    static final class Reclaim {
        private int started = -1, attempts, safeTicks, settled, retryAt;
        void start(int tick) { started = tick; attempts = safeTicks = settled = 0; retryAt = tick; }
        void clear() { started = -1; }
        boolean pending() { return started >= 0; }
        boolean eligible(int tick, boolean filled, boolean settledNow, boolean danger, double distance) {
            if (!pending()) return false;
            if (filled || tick < started || tick - started > 600 || safeTicks >= 160 || distance > 16) {
                clear();
                return false;
            }
            if (!settledNow || danger) { settled = 0; return false; }
            safeTicks++;
            return ++settled >= 4;
        }
        boolean canScoop(int tick) { return pending() && tick >= retryAt; }
        void clicked(int tick) { attempts++; retryAt = tick + 8; }
        int attempts() { return attempts; }
    }

    /** Keep normal jumps and short, harmless drops outside emergency control. */
    static boolean prepare(boolean grounded, boolean wet, boolean riding, boolean slowFalling,
                           double verticalSpeed, double rise, float fallDistance, boolean armed) {
        if (grounded || wet || riding || slowFalling) return false;
        return armed || verticalSpeed > .65 || rise > 3.2 || fallDistance > 2.2 && verticalSpeed < -.35;
    }

    static float measuredDrop(double peakY, double currentY, float reported) {
        return (float) Math.max(reported, peakY - currentY);
    }

    static boolean brake(double vx, double vz) {
        // Avoid alternating key taps when almost aligned with the landing column.
        return vx * vx + vz * vz > .04 * .04;
    }

    boolean tick(int tick, boolean escaping) {
        var player = client.player;
        if (player != previousPlayer) {
            previousPlayer = player;
            armed = usedBucket = touchedWater = false;
            takeoffY = Double.NaN;
            waterSlot = -1;
            previousWaterSlot = -1;
            waterSource = null;
            route.clear();
            reclaim.clear();
        }
        if (player == null || client.world == null || !player.isAlive()
                || !World.END.equals(client.world.getRegistryKey())) return false;
        if (Double.isNaN(takeoffY)) takeoffY = peakY = player.getY();
        boolean wasArmed = armed;
        peakY = Math.max(peakY, player.getY());
        boolean recovering = descent.isReactiveClutchActive();
        int carriedWater = motor.findHotbarItem(Items.WATER_BUCKET);
        // Also observe a bucket placed by intentional tower descent, which owns its launch itself.
        if (previousWaterSlot >= 0 && player.getInventory().getStack(previousWaterSlot).isOf(Items.BUCKET)) {
            waterSlot = previousWaterSlot;
            usedBucket = touchedWater = false;
            placedAt = tick;
            waterSource = null;
            revisited = false;
            route.clear();
            reclaim.start(tick);
        }
        previousWaterSlot = carriedWater;
        observeBucket(player);
        rememberSource(player, tick);
        // Client fallDistance can remain zero after the dragon knocks us off a scaffold.
        float drop = measuredDrop(peakY, player.getY(), player.fallDistance);
        boolean prepare = carriedWater >= 0 && prepare(player.isOnGround(), player.isTouchingWater(),
                player.hasVehicle(), player.hasStatusEffect(StatusEffects.SLOW_FALLING),
                player.getVelocity().y, peakY - takeoffY, drop, armed);
        // A hit can knock us off the column while we are still inspecting the edge.
        // Let an intentional water ride keep the controls unless launched again.
        if (descent.isActivelyDescending() && prepare) {
            if (descent.ownsDescentMovement() && player.getVelocity().y <= .65) return false;
            descent.clearActive();
        }
        if (prepare && !armed) {
            armed = true;
            waterSlot = carriedWater;
            usedBucket = touchedWater = false;
            episodes++;
        }
        observeBucket(player);

        boolean settled = player.isOnGround() || player.isTouchingWater();
        boolean unsafe = escaping || sight.danger() != null || sight.unsafe(player.getPos())
                || player.hurtTime > 0 || player.getHealth() <= 8;
        if (recovering && settled && (unsafe || waterSource != null)) {
            // End the shared controller's short retry window while retaining the witnessed source here.
            descent.clearActive();
            descent.tickReactiveFallClutch(player, client.world, tick, 0);
            recovering = false;
        }

        if (prepare || recovering) {
            // Cancel bow by slot sync first. An active meal would otherwise reject bucket use.
            bow.reset();
            if (player.isUsingItem() && client.interactionManager != null) {
                if (player.getActiveItem().isOf(Items.BOW))
                    player.getInventory().selectedSlot = carriedWater >= 0 ? carriedWater
                            : (player.getInventory().selectedSlot + 1) % 9;
                client.interactionManager.stopUsingItem(player);
            }
            var velocity = player.getVelocity();
            if (prepare && brake(velocity.x, velocity.z))
                motor.moveRelativeToYaw(-velocity.x, -velocity.z, false, false);
            boolean ownsTick = descent.tickReactiveFallClutch(player, client.world, tick, drop);
            if (ownsTick) {
                status = descent.statusText();
                return true;
            }
            if (prepare) {
                // This only aims. The shared controller makes every ray/reach-checked water click.
                player.getInventory().selectedSlot = carriedWater;
                motor.lookAtAngles(player.getYaw(), 86.5f, Motor.LookMode.COMBAT);
                status = player.getVelocity().y > 0 ? "preparing water after knockback" : "watching the landing for a water clutch";
                return true;
            }
        }

        if (player.isOnGround() || player.isTouchingWater()) {
            if (wasArmed && usedBucket && touchedWater) protectedLandings++;
            armed = false;
            takeoffY = peakY = player.getY();
        } else if (player.hasVehicle() || player.hasStatusEffect(StatusEffects.SLOW_FALLING)) armed = false;
        if (reclaimWater(player, tick, unsafe)) return true;
        status = "fall protection ready";
        return false;
    }

    private void rememberSource(ClientPlayerEntity player, int tick) {
        if (!reclaim.pending() || waterSource != null || tick - placedAt > 80) return;
        double closest = 81;
        for (BlockPos candidate : perception.observedWater()) {
            var state = perception.getObserved(candidate);
            if (state == null || !state.getFluidState().isIn(FluidTags.WATER) || !state.getFluidState().isStill()
                    || !perception.witnessedSince(candidate, placedAt - 2)) continue;
            double distance = player.getPos().squaredDistanceTo(Vec3d.ofCenter(candidate));
            if (distance < closest) {
                closest = distance;
                waterSource = candidate.toImmutable();
            }
        }
    }

    private boolean reclaimWater(ClientPlayerEntity player, int tick, boolean unsafe) {
        if (descent.ownsDescentMovement()) return false;
        if (!reclaim.pending()) {
            // A fight or a current can carry us away. Permit one more scoop if the actual
            // source comes back into view within reach, never another blind trip to it.
            if (unsafe || revisited || waterSource == null || motor.findHotbarItem(Items.BUCKET) < 0
                    || motor.findHotbarItem(Items.WATER_BUCKET) >= 0) return false;
            Vec3d eye = player.getEyePos(), aim = Vec3d.ofCenter(waterSource);
            if (eye.distanceTo(aim) > player.getBlockInteractionRange() - .2
                    || player.getRotationVec(1).dotProduct(aim.subtract(eye).normalize()) < .15) return false;
            var hit = client.world.raycast(new RaycastContext(eye, aim, RaycastContext.ShapeType.COLLIDER,
                    RaycastContext.FluidHandling.SOURCE_ONLY, player));
            if (hit.getType() != HitResult.Type.BLOCK || !waterSource.equals(hit.getBlockPos())) return false;
            var state = client.world.getBlockState(waterSource);
            if (!state.getFluidState().isIn(FluidTags.WATER) || !state.getFluidState().isStill()) return false;
            perception.recordObserved(waterSource, state, false);
            revisited = true;
            reclaim.start(tick);
        }
        if (waterSource == null) {
            // A source which has never been observed cannot become a navigation destination.
            if (tick - placedAt > 80) reclaim.clear();
            return false;
        }
        Vec3d source = Vec3d.ofCenter(waterSource);
        boolean water = motor.findHotbarItem(Items.WATER_BUCKET) >= 0;
        if (!reclaim.eligible(tick, water, player.isOnGround() || player.isTouchingWater(),
                unsafe || sight.unsafe(source), player.getPos().distanceTo(source))) return false;
        int empty = motor.findHotbarItem(Items.BUCKET);
        if (empty < 0 || player.getAir() < 80 || player.hasVehicle()) return false;
        var known = perception.getObserved(waterSource);
        if (known == null || !known.getFluidState().isIn(FluidTags.WATER) || !known.getFluidState().isStill()) {
            reclaim.clear();
            return false;
        }
        if (descent.isActivelyDescending()) return false;
        if (player.isUsingItem() || client.currentScreen != null) return false;
        if (player.getEyePos().distanceTo(source) < player.getBlockInteractionRange() - .2) {
            route.clear();
            bow.reset();
            player.getInventory().selectedSlot = empty;
            motor.lookAtPoint(source, Motor.LookMode.FINE);
            if (reclaim.canScoop(tick) && motor.useBucket(empty, waterSource)) reclaim.clicked(tick);
            status = "refilling the bucket from the witnessed landing water";
            return true;
        }
        // A current can leave the player several terraces below the source. Use the same
        // observed, non-building approach as drop recovery and recheck it after combat.
        if (lastReturn != tick - 1) route.clear();
        lastReturn = tick;
        if (!route.hasPlan() && tick >= replan) {
            var plan = pathfinder.search(perception, player, player.getBlockPos(),
                    Pathfinder.Goal.near(waterSource, 2), HarvestPickup.WALK);
            if (DragonRecovery.safeApproach(plan, sight.hazards())) route.setPlan(plan);
            replan = tick + 12;
        }
        if (route.hasPlan() && !DragonRecovery.safeApproach(route.currentPlan(), sight.hazards())) route.clear();
        if (route.hasPlan()) {
            bow.reset();
            if (route.tick(tick, false) != RouteExecutor.Status.RUNNING) route.clear();
            status = "returning uphill to the landing water";
            return true;
        }
        if (BreathAvoidance.blocked(player.getPos(), source, sight.hazards())) return false;
        Vec3d delta = source.subtract(player.getPos());
        if (Math.abs(delta.y) > 2 || delta.horizontalLengthSquared() < .01) return false;
        Vec3d direction = new Vec3d(delta.x, 0, delta.z).normalize();
        BlockPos next = BlockPos.ofFloored(player.getPos().add(direction.multiply(.7)));
        var world = client.world;
        if (!Perception.isSolidSupport(world.getBlockState(next.down()))
                || !Perception.isPassable(world.getBlockState(next))
                || !Perception.isPassable(world.getBlockState(next.up()))
                || sight.unsafe(Vec3d.ofBottomCenter(next))) return false;
        bow.reset();
        motor.lookAtPoint(source, Motor.LookMode.NORMAL);
        motor.moveRelativeToYaw(direction.x, direction.z, false, false);
        status = "returning a few steps to reclaim landing water";
        return true;
    }

    private void observeBucket(ClientPlayerEntity player) {
        if (waterSlot < 0) return;
        var stack = player.getInventory().getStack(waterSlot);
        if (!usedBucket && stack.isOf(Items.BUCKET)) {
            usedBucket = true;
            bucketUses++;
        }
        if (usedBucket && !touchedWater && player.isTouchingWater()) {
            touchedWater = true;
            waterContacts++;
        }
        if (usedBucket && touchedWater && stack.isOf(Items.WATER_BUCKET)) {
            recoveries++;
            waterSlot = -1;
            waterSource = null;
            reclaim.clear();
        }
    }

    String status() { return status; }

    void describe(JsonObject out) {
        out.addProperty("fallProtectionActive", armed || descent.isReactiveClutchActive());
        out.addProperty("fallProtectionStatus", status);
        out.addProperty("fallProtectionEpisodes", episodes);
        out.addProperty("fallWaterBucketUses", bucketUses);
        out.addProperty("fallWaterContacts", waterContacts);
        out.addProperty("fallWaterRecovered", recoveries);
        out.addProperty("fallProtectedLandings", protectedLandings);
        out.addProperty("landingWaterPending", reclaim.pending());
        out.addProperty("landingWaterScoopAttempts", reclaim.attempts());
    }
}
