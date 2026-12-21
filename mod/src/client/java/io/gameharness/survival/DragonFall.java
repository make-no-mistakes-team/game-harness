package io.gameharness.survival;

import com.google.gson.JsonObject;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.item.Items;
import net.minecraft.world.World;

/** Starts the shared fall controller early enough to turn after a dragon launch. */
final class DragonFall {
    private final MinecraftClient client;
    private final Motor motor;
    private final SafeDescent descent;
    private final DragonBow bow;
    private ClientPlayerEntity previousPlayer;
    private double takeoffY = Double.NaN, peakY;
    private boolean armed, touchedWater, usedBucket;
    private int waterSlot = -1, episodes, bucketUses, waterContacts, recoveries, protectedLandings;
    private String status = "fall protection ready";

    DragonFall(MinecraftClient client, Motor motor, SafeDescent descent, DragonBow bow) {
        this.client = client;
        this.motor = motor;
        this.descent = descent;
        this.bow = bow;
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

    boolean tick(int tick) {
        var player = client.player;
        if (player != previousPlayer) {
            previousPlayer = player;
            armed = usedBucket = touchedWater = false;
            takeoffY = Double.NaN;
            waterSlot = -1;
        }
        if (player == null || client.world == null || !player.isAlive()
                || !World.END.equals(client.world.getRegistryKey())) return false;
        if (Double.isNaN(takeoffY)) takeoffY = peakY = player.getY();
        boolean wasArmed = armed;
        peakY = Math.max(peakY, player.getY());
        boolean recovering = descent.isReactiveClutchActive();
        int carriedWater = motor.findHotbarItem(Items.WATER_BUCKET);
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
        status = "fall protection ready";
        return false;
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
    }
}
