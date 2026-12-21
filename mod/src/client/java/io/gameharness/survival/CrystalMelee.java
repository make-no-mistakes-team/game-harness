package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.item.Items;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Close crystal removal from a covered stance, using normal placement and attack controls. */
final class CrystalMelee {
    private final MinecraftClient client;
    private final Motor motor;
    private final DragonSight sight;
    private BlockPos cover, cutting;
    private int coverStarted, attacked = -1;
    private boolean failed;

    CrystalMelee(MinecraftClient client, Motor motor, DragonSight sight) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
    }

    void reset() { cover = cutting = null; coverStarted = 0; attacked = -1; failed = false; }
    boolean failed() { return failed; }

    static boolean withinReach(Vec3d eye, Box crystal) { return Motor.distanceToBox(eye, crystal) <= 3.12; }

    String tick(EndCrystalEntity crystal, int tick) {
        var player = client.player;
        if (attacked >= 0) return "checking the crystal after a covered strike";
        if (cutting != null) {
            if (client.world.getBlockState(cutting).isOf(Blocks.IRON_BARS)) {
                motor.requestSneak();
                motor.mineBlock(cutting, false, false);
                return "opening the visible bars in front of the crystal";
            }
            cutting = null;
        }
        if (crystal == null || !sight.crystals().contains(crystal)) return "looking for the crystal above cover";
        if (!player.isOnGround())
            return "waiting for a supported stance within crystal reach";
        motor.requestSneak();
        double reach = Motor.distanceToBox(player.getEyePos(), crystal.getBoundingBox());
        if (reach > 2.85 && reach <= 3.4) {
            Vec3d step = player.getPos().add(ArenaSearch.bearing(player.getPos(), crystal.getPos()).multiply(.18));
            BlockPos floor = BlockPos.ofFloored(step).down();
            if (Perception.isSolidSupport(client.world.getBlockState(floor))) {
                motor.moveToward(step, false, false, true, false);
                motor.lookAtPoint(sight.crystalAim(crystal), Motor.LookMode.FINE);
                return "edging into crystal reach while keeping cover";
            }
        }
        if (!withinReach(player.getEyePos(), crystal.getBoundingBox()))
            return "waiting for a supported stance within crystal reach";
        Vec3d source = crystal.getPos();
        Vec3d aim = Motor.entityAimPoint(crystal);
        var aimHit = client.world.raycast(new RaycastContext(player.getEyePos(), aim,
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, player));
        if (aimHit.getType() == HitResult.Type.BLOCK && client.world.getBlockState(aimHit.getBlockPos()).isOf(Blocks.IRON_BARS)
                && player.getEyePos().squaredDistanceTo(aimHit.getPos()) <= 4.3 * 4.3) {
            cutting = aimHit.getBlockPos().toImmutable();
            motor.mineBlock(cutting, false, false);
            return "opening the visible bars in front of the crystal";
        }
        double exposure = exposure(player.getBoundingBox().expand(.03), p -> clear(p, source));
        boolean support = protectedFooting(source);
        if (safeBlast(player.getHealth(), player.getPos().distanceTo(source), exposure, support)) {
            // Only already visible nearby players affect this immediate blast decision.
            for (var other : client.world.getPlayers()) {
                if (other == player || other.isSpectator() || other.squaredDistanceTo(source) > 144
                        || player.getRotationVec(1).dotProduct(other.getPos().subtract(player.getEyePos()).normalize()) < .15
                        || !player.canSee(other)) continue;
                double otherExposure = exposure(other.getBoundingBox().expand(.03), p -> clear(p, source));
                if (damageBound(other.getPos().distanceTo(source), otherExposure) > 4)
                    return "waiting for a nearby teammate to clear the crystal blast";
            }
            motor.selectBestWeapon();
            if (motor.attackEntity(crystal, .9f, false)) {
                sight.crystalAttacked(crystal.getId());
                attacked = tick;
                return "striking the crystal from behind cover";
            }
            return "aiming over blast cover at the crystal";
        }
        if (!support) {
            failed = true;
            return "crystal blast would remove the footing";
        }
        if (cover != null && !client.world.getBlockState(cover).isReplaceable()) cover = null;
        if (cover != null && tick - coverStarted > 30) {
            failed = true;
            return "could not place cover for the crystal blast";
        }
        int slot = motor.findHotbarItem(Items.COBBLESTONE);
        if (slot < 0) slot = motor.findHotbarScaffold();
        if (slot < 0) {
            failed = true;
            return "blocks needed for crystal blast cover";
        }
        if (cover == null) {
            for (BlockPos candidate : coverCells(player.getBlockPos(), source)) {
                if (!client.world.getBlockState(candidate).isReplaceable()
                        || new Box(candidate).intersects(player.getBoundingBox())
                        || new Box(candidate).intersects(crystal.getBoundingBox())
                        || player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(candidate)) > 4.2 * 4.2) continue;
                boolean supported = false;
                for (Direction side : Direction.values()) {
                    BlockPos neighbor = candidate.offset(side);
                    if (Perception.isSolidSupport(client.world.getBlockState(neighbor))) { supported = true; break; }
                }
                if (!supported) continue;
                cover = candidate;
                coverStarted = tick;
                break;
            }
        }
        if (cover == null) {
            failed = true;
            return "no reachable cover makes this crystal strike safe";
        }
        motor.placeBlockAt(cover, slot);
        return "placing cover between the body and crystal";
    }

    private boolean clear(Vec3d from, Vec3d source) {
        return client.world.raycast(new RaycastContext(from, source, RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE, client.player)).getType() == HitResult.Type.MISS;
    }

    private boolean protectedFooting(Vec3d source) {
        BlockPos floor = client.player.getBlockPos().down();
        var state = client.world.getBlockState(floor);
        if (state.isOf(Blocks.OBSIDIAN) || state.isOf(Blocks.BEDROCK)) return true;
        Vec3d point = Vec3d.ofBottomCenter(floor.up()).add(0, .03, 0);
        var hit = client.world.raycast(new RaycastContext(point, source, RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE, client.player));
        if (hit.getType() != HitResult.Type.BLOCK) return false;
        var shield = client.world.getBlockState(hit.getBlockPos());
        return shield.isOf(Blocks.OBSIDIAN) || shield.isOf(Blocks.BEDROCK);
    }

    static List<BlockPos> coverCells(BlockPos feet, Vec3d source) {
        Direction forward = TowerAccess.facing(Vec3d.ofCenter(feet), source);
        Direction side = forward.rotateYClockwise();
        List<BlockPos> result = new ArrayList<>();
        // A low wall at two blocks leaves room for an upward ray to the crystal's upper half.
        for (int height : new int[]{0, 1}) for (int across : new int[]{0, -1, 1}) {
            result.add(feet.offset(forward, 2).offset(side, across).up(height));
        }
        return result;
    }

    /** Vanilla 1.21.4 body sample lattice, evaluated only against this nearby witnessed crystal. */
    static double exposure(Box body, Predicate<Vec3d> clearRay) {
        double dx = 1 / ((body.maxX - body.minX) * 2 + 1);
        double dy = 1 / ((body.maxY - body.minY) * 2 + 1);
        double dz = 1 / ((body.maxZ - body.minZ) * 2 + 1);
        double ox = (1 - Math.floor(1 / dx) * dx) / 2;
        double oz = (1 - Math.floor(1 / dz) * dz) / 2;
        int clear = 0, total = 0;
        for (double x = 0; x <= 1; x += dx) for (double y = 0; y <= 1; y += dy) for (double z = 0; z <= 1; z += dz) {
            if (clearRay.test(new Vec3d(body.minX + x * (body.maxX - body.minX) + ox,
                    body.minY + y * (body.maxY - body.minY), body.minZ + z * (body.maxZ - body.minZ) + oz))) clear++;
            total++;
        }
        return (double) clear / total;
    }

    /** Power-six crystal blast at hard difficulty, without credit for armor or effects. */
    static double damageBound(double distance, double exposure) {
        double impact = Math.max(0, 1 - distance / 12) * exposure;
        return ((impact * impact + impact) * 42 + 1) * 1.5;
    }

    static boolean safeBlast(float health, double distance, double exposure, boolean solidFooting) {
        return solidFooting && Double.isFinite(exposure) && exposure >= 0 && exposure <= .12
                && health >= 12 && damageBound(distance, exposure) <= Math.min(6, health - 8);
    }
}
