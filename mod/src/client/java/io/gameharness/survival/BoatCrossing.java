package io.gameharness.survival;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Surface transport only. A boat drop and its recovery belong exclusively to SafeDescent. */
final class BoatCrossing {
    record Launch(BlockPos water, double bearing) {}
    private enum Phase { IDLE, AIM, BOARD, ROW, LEAVE, RECOVER }
    private Phase phase = Phase.IDLE;
    private Launch launch;
    private int since;
    private int retryAfter;
    private int boatId;
    private int boatsBefore;
    private Vec3d boatPos;
    private double bearing;
    private int stalled;
    private String status;

    boolean active() { return phase != Phase.IDLE; }
    boolean ready(int tick) { return !active() && tick >= retryAfter; }
    boolean aboard() { return phase == Phase.ROW; }
    String status() { return status; }
    double bearing() { return bearing; }

    static Launch launch(Vec3d pos, double bearing, boolean explicit, ShoreExit.Probe probe) {
        // Look first along the intended crossing, then on nearby flanks. A direct boat order
        // can also turn toward a river behind us. A single observed puddle isn't a crossing.
        for (int i = 0; i <= (explicit ? 16 : 4); i++) {
            double angle = bearing + (i % 2 == 0 ? 1 : -1) * ((i + 1) / 2) * Math.PI / 8;
            double dx = Math.cos(angle), dz = Math.sin(angle);
            for (int dy = 0; dy >= -2; dy--) {
                BlockPos water = BlockPos.ofFloored(pos.x + dx * 2.1, pos.y + dy, pos.z + dz * 2.1);
                if (probe.at(water) != ShoreExit.Cell.WATER || probe.at(water.up()) != ShoreExit.Cell.OPEN) continue;
                int waterHits = 0;
                for (int d = 4; d <= 16; d += 2) {
                    BlockPos p = BlockPos.ofFloored(pos.x + dx * d, water.getY(), pos.z + dz * d);
                    ShoreExit.Cell cell = probe.at(p);
                    if (cell == ShoreExit.Cell.SOLID) break;
                    if (cell == ShoreExit.Cell.WATER && ++waterHits >= (explicit ? 1 : 3)) return new Launch(water, angle);
                }
            }
        }
        return null;
    }

    static BlockPos landing(Vec3d pos, int y, double bearing, ShoreExit.Probe probe) {
        for (int d = 1; d <= 4; d++) {
            BlockPos p = BlockPos.ofFloored(pos.x + Math.cos(bearing) * d, y, pos.z + Math.sin(bearing) * d);
            if (probe.at(p) == ShoreExit.Cell.WATER) continue;
            if (ShoreExit.dry(p.up(), probe)) return p.up();
            if (ShoreExit.dry(p, probe)) return p;
            break;
        }
        return null;
    }

    void start(Launch plan, int boats, int tick) {
        launch = plan;
        bearing = plan.bearing();
        boatsBefore = boats;
        boatId = -1;
        phase = Phase.AIM;
        since = tick;
        stalled = 0;
    }

    private void stop(int tick) {
        phase = Phase.IDLE;
        retryAfter = tick + 200;
    }

    void tick(MinecraftClient client, Motor motor, Perception sight, ShoreExit.Probe probe, int tick) {
        ClientPlayerEntity player = client.player;
        int age = tick - since;
        if (phase == Phase.AIM || phase == Phase.BOARD) {
            status = phase == Phase.AIM ? "aiming at open water" : "boarding the launched boat";
            if (player.getVehicle() instanceof AbstractBoatEntity boat && boat.getId() == boatId) {
                phase = Phase.ROW;
                since = tick;
                boatPos = boat.getPos();
                return;
            }
            if (age > 55 || player.hasVehicle()) {
                stop(tick);
                return;
            }
            if (player.isTouchingWater()) motor.requestJump();
            Vec3d surface = Vec3d.ofBottomCenter(launch.water()).add(0, 0.88, 0);
            if (phase == Phase.AIM) {
                motor.lookAtPoint(surface, Motor.LookMode.FINE);
                int slot = motor.findHotbarBoat();
                if (slot < 0 || client.interactionManager == null) return;
                player.getInventory().selectedSlot = slot;
                Vec3d eye = player.getEyePos();
                var hit = client.world.raycast(new RaycastContext(eye, eye.add(player.getRotationVec(1).multiply(4.5)),
                    RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.ANY, player));
                if (hit.getType() == HitResult.Type.BLOCK && hit.getSide() == Direction.UP
                        && launch.water().equals(hit.getBlockPos()) && probe.at(launch.water()) == ShoreExit.Cell.WATER
                        && hit.getPos().squaredDistanceTo(surface) < 0.15 && !(client.crosshairTarget instanceof EntityHitResult)
                        && age % 4 == 0 && client.interactionManager.interactItem(player, Hand.MAIN_HAND).isAccepted()) {
                    player.swingHand(Hand.MAIN_HAND);
                    // Wait for the entity. Don't spend another stack on a delayed server response.
                    phase = Phase.BOARD;
                    since = tick;
                }
            } else {
                motor.lookAtPoint(surface.add(0, 0.22, 0), Motor.LookMode.FINE);
                if (client.crosshairTarget instanceof EntityHitResult hit && hit.getEntity() instanceof AbstractBoatEntity boat
                        && !boat.hasPassengers() && boat.squaredDistanceTo(surface) < 2.25
                        && (boatId == -1 || boatId == boat.getId()) && client.interactionManager != null) {
                    boatId = boat.getId();
                    if (age % 4 == 0 && client.interactionManager.interactEntity(player, boat, Hand.MAIN_HAND).isAccepted()) {
                        player.swingHand(Hand.MAIN_HAND);
                    }
                }
            }
            return;
        }
        if (player.getVehicle() instanceof AbstractBoatEntity boat && boat.getId() == boatId) {
            Vec3d pos = boat.getPos();
            BlockPos bank = landing(pos, launch.water().getY(), bearing, probe);
            if (Math.hypot(pos.x - boatPos.x, pos.z - boatPos.z) >= 1.5) {
                boatPos = pos;
                stalled = 0;
            } else stalled++;
            if (phase == Phase.LEAVE || age > 520 || stalled > 80 || bank != null
                    && Math.hypot(bank.getX() + 0.5 - pos.x, bank.getZ() + 0.5 - pos.z) <= 2.2) {
                status = "dismounting the boat";
                phase = Phase.LEAVE;
                boatPos = boat.getBoundingBox().getCenter();
                motor.requestSneak();
                return;
            }
            // Steer with the hull, not the camera. If a headland catches the bow, take a wet flank.
            if (stalled == 30 || stalled == 55) {
                for (int side : new int[] { -1, 1 }) {
                    double flank = bearing + side * Math.PI / 3;
                    BlockPos p = BlockPos.ofFloored(pos.x + 2 * Math.cos(flank), launch.water().getY(),
                        pos.z + 2 * Math.sin(flank));
                    if (probe.at(p) == ShoreExit.Cell.WATER && probe.at(p.up()) == ShoreExit.Cell.OPEN) {
                        bearing = flank;
                        break;
                    }
                }
            }
            status = "rowing across open water";
            float delta = MathHelper.wrapDegrees((float) Math.toDegrees(bearing) - 90 - boat.getYaw());
            BlockPos bow = BlockPos.ofFloored(pos.x + Math.cos(bearing), launch.water().getY(), pos.z + Math.sin(bearing));
            boolean open = probe.at(bow) == ShoreExit.Cell.WATER && probe.at(bow.up()) == ShoreExit.Cell.OPEN;
            motor.steerBoat((open || bank != null) && Math.abs(delta) < 38, false, delta < -8, delta > 8);
            motor.lookAtPoint(pos.add(6 * Math.cos(bearing), open ? 0 : -1, 6 * Math.sin(bearing)), Motor.LookMode.NORMAL);
            return;
        }
        if (phase != Phase.RECOVER) {
            phase = Phase.RECOVER;
            since = tick;
            age = 0;
        }
        if (age > 65 || player.hasVehicle() || SafeDescent.countBoats(player) >= boatsBefore
                || player.isSubmergedInWater() || player.squaredDistanceTo(boatPos) > 16) {
            stop(tick);
            return;
        }
        if (player.isTouchingWater()) motor.requestJump();
        status = "recovering the crossing boat";
        for (var item : sight.visibleDrops()) {
            if (!item.isAlive() || !SafeDescent.isBoatStack(item.getStack()) || item.squaredDistanceTo(boatPos) > 6) continue;
            BlockPos to = item.getBlockPos();
            if (ShoreExit.dry(to, probe) || probe.at(to) == ShoreExit.Cell.WATER || probe.at(to.down()) == ShoreExit.Cell.WATER) {
                motor.moveToward(item.getPos(), false, player.isTouchingWater(), false, true);
            }
            return;
        }
        if (client.crosshairTarget instanceof EntityHitResult hit && hit.getEntity() instanceof AbstractBoatEntity boat
                && boat.getId() == boatId && !boat.hasPassengers()) {
            motor.selectBestWeapon();
            motor.attackEntity(boat, 0.85f, false);
        } else motor.lookAtPoint(boatPos, Motor.LookMode.FINE);
    }
}
