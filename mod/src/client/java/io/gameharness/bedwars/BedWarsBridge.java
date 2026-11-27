package io.gameharness.bedwars;

import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Executes a model-chosen crossing of the public arena's straight center lane. */
final class BedWarsBridge {
    private static final double[] LEDGE_LOOKAHEAD = {0.55, 1.35};
    private enum Phase { BASE, GENERATOR, SHOP, RETURN, ANCHOR, CROSS, LAND }
    private final BlockPos base;
    private final BlockPos generator;
    private final BlockPos shop;
    private final Direction inward;
    private Phase phase = Phase.BASE;
    private long nextUse;

    BedWarsBridge(int team) {
        base = BedWarsArena.base(team);
        generator = BedWarsArena.generator(team);
        shop = BedWarsArena.shop(team);
        inward = Direction.fromHorizontalQuarterTurns(team);
    }

    /** Null means work is still in progress. */
    String tick(MinecraftClient client, long tick) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || client.interactionManager == null) return "bridge_unavailable";
        int centerEdge = BedWarsArena.BASE_DISTANCE - BedWarsArena.ISLAND_RADIUS;
        var relative = player.getPos().subtract(Vec3d.ofBottomCenter(base));
        double progress = relative.x * inward.getOffsetX() + relative.z * inward.getOffsetZ();
        double lateral = Math.abs(relative.x * inward.getOffsetZ() - relative.z * inward.getOffsetX());
        if (player.getY() < BedWarsArena.FLOOR + 0.5) return "bridge_lost_footing";
        if (phase == Phase.BASE && player.isOnGround()
            && Math.abs(progress - BedWarsArena.BASE_DISTANCE) < BedWarsArena.ISLAND_RADIUS + .45
            && lateral < BedWarsArena.ISLAND_RADIUS + .45) return "center_reached";
        if (phase == Phase.CROSS && player.isOnGround() && progress >= centerEdge + .15 && lateral < .5)
            phase = Phase.LAND;
        if (phase == Phase.LAND)
            return walk(client, base.offset(inward, centerEdge + 2), .35) ? "center_reached" : null;
        if (phase == Phase.BASE && progress > BedWarsArena.ISLAND_RADIUS + 0.5 && lateral < 0.35)
            phase = Phase.CROSS;
        if (phase != Phase.CROSS && (Math.abs(relative.x) > 4.7 || Math.abs(relative.z) > 4.7))
            return "return_to_base_or_lane";

        if (phase == Phase.BASE && walk(client, base, 0.3)) {
            phase = woolSlot(player) >= 0 ? Phase.ANCHOR : Phase.GENERATOR;
        } else if (phase == Phase.GENERATOR && walk(client, generator.down(), 0.32)) {
            if (player.getInventory().count(Items.IRON_INGOT) >= 4) phase = Phase.SHOP;
        } else if (phase == Phase.SHOP && walk(client, shop.west().down(), 0.28)) {
            if (woolSlot(player) >= 0) phase = Phase.RETURN;
            else if (tick >= nextUse && world.getBlockState(shop).isOf(Blocks.GOLD_BLOCK)) {
                nextUse = tick + 15;
                lookAt(player, Vec3d.ofCenter(shop));
                BlockHitResult hit = raycast(client);
                if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(shop))
                    use(client, hit);
            }
        } else if (phase == Phase.RETURN && walk(client, base, 0.3)) {
            phase = Phase.ANCHOR;
        } else if (phase == Phase.ANCHOR && walk(client, base.offset(inward, BedWarsArena.ISLAND_RADIUS), 0.13)) {
            phase = Phase.CROSS;
        } else if (phase == Phase.CROSS) {
            return cross(client, player, progress, lateral, tick);
        }
        return null;
    }

    private String cross(MinecraftClient client, ClientPlayerEntity player, double progress, double lateral, long tick) {
        if (lateral > 0.34) return "off_bridge_lane";
        int column = (int) Math.floor(progress + 0.5);
        BlockPos anchor = base.offset(inward, column);
        if (!supports(client, anchor)) anchor = anchor.offset(inward.getOpposite());
        if (!supports(client, anchor)) return "no_bridge_anchor";
        BlockPos next = anchor.offset(inward);
        if (!client.world.getBlockState(next.up()).isAir() || !client.world.getBlockState(next.up(2)).isAir())
            return "bridge_path_blocked";

        // Back toward the next cell while crouched. Only the real exposed side of
        // the last supported cell can receive an ordinary block interaction.
        Vec3d eye = player.getEyePos();
        Vec3d face = Vec3d.ofCenter(anchor).offset(inward, 0.5).add(0, 0.27, 0);
        double forwardDistance = (eye.x - face.x) * inward.getOffsetX() + (eye.z - face.z) * inward.getOffsetZ();
        float pitch = (float) Math.toDegrees(Math.atan2(eye.y - face.y, Math.max(0.04, forwardDistance)));
        float outwardYaw = (float) Math.toDegrees(Math.atan2(inward.getOffsetX(), -inward.getOffsetZ()));
        boolean aligned = turn(player, outwardYaw, pitch);
        move(client, false, aligned, true);
        if (supports(client, next)) return null;
        int slot = woolSlot(player);
        if (slot < 0) return "out_of_wool";
        if (!aligned || forwardDistance < 0.02 || !player.isOnGround() || tick < nextUse
            || !client.world.getBlockState(next).isAir()) return null;
        BlockHitResult hit = raycast(client);
        if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(anchor) && hit.getSide() == inward) {
            player.getInventory().selectedSlot = slot;
            nextUse = tick + 5;
            use(client, hit);
        }
        return null;
    }

    private static int woolSlot(ClientPlayerEntity player) {
        for (int slot = 0; slot < 9; slot++) {
            if (player.getInventory().getStack(slot).isIn(ItemTags.WOOL)) return slot;
        }
        return -1;
    }

    private static boolean walk(MinecraftClient client, BlockPos floor, double tolerance) {
        var player = client.player;
        Vec3d target = Vec3d.ofBottomCenter(floor.up());
        Vec3d delta = target.subtract(player.getPos());
        double distance = delta.horizontalLength();
        if (distance <= tolerance && player.isOnGround()) {
            move(client, false, false, true);
            return true;
        }
        float yaw = (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
        boolean aligned = turn(player, yaw, 12);
        move(client, aligned, false, distance < 1.1 || nearLedge(client, delta.x, delta.z));
        return false;
    }

    static boolean nearLedge(MinecraftClient client, double dx, double dz) {
        var player = client.player;
        double length = Math.hypot(dx, dz);
        if (length < 0.01 || player.getY() < BedWarsArena.FLOOR + 0.65) return false;
        for (double distance : LEDGE_LOOKAHEAD) {
            BlockPos ahead = BlockPos.ofFloored(player.getX() + dx * distance / length,
                player.getY() - 0.2, player.getZ() + dz * distance / length);
            if (!supports(client, ahead) && !supports(client, ahead.down())) return true;
        }
        return false;
    }

    static boolean brakingAtLedge(MinecraftClient client) {
        var player = client.player;
        if (!player.isOnGround() || player.getY() < BedWarsArena.FLOOR + 0.65) return false;
        BlockPos underCenter = BlockPos.ofFloored(player.getX(), player.getY() - .2, player.getZ());
        Vec3d velocity = player.getVelocity();
        return (!supports(client, underCenter) && !supports(client, underCenter.down()))
            || nearLedge(client, velocity.x, velocity.z);
    }

    private static boolean supports(MinecraftClient client, BlockPos pos) {
        return client.world.getBlockState(pos).isSideSolidFullSquare(client.world, pos, Direction.UP);
    }

    private static void move(MinecraftClient client, boolean forward, boolean back, boolean sneak) {
        var keys = client.options;
        keys.forwardKey.setPressed(forward);
        keys.backKey.setPressed(back);
        keys.sneakKey.setPressed(sneak);
    }

    private static void lookAt(ClientPlayerEntity player, Vec3d point) {
        Vec3d delta = point.subtract(player.getEyePos());
        turn(player, (float) Math.toDegrees(Math.atan2(-delta.x, delta.z)),
            (float) -Math.toDegrees(Math.atan2(delta.y, delta.horizontalLength())));
    }

    private static boolean turn(ClientPlayerEntity player, float yaw, float pitch) {
        float yawError = MathHelper.wrapDegrees(yaw - player.getYaw());
        float pitchError = pitch - player.getPitch();
        player.setYaw(player.getYaw() + MathHelper.clamp(yawError, -15, 15));
        player.setPitch(player.getPitch() + MathHelper.clamp(pitchError, -10, 10));
        return Math.abs(yawError) < 15;
    }

    private static BlockHitResult raycast(MinecraftClient client) {
        var player = client.player;
        Vec3d eye = player.getEyePos();
        Vec3d end = eye.add(player.getRotationVec(1).multiply(player.getBlockInteractionRange()));
        return client.world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE,
            RaycastContext.FluidHandling.NONE, player));
    }

    private static void use(MinecraftClient client, BlockHitResult hit) {
        if (client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit).isAccepted())
            client.player.swingHand(Hand.MAIN_HAND);
    }
}
