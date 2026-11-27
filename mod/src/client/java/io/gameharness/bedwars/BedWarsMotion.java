package io.gameharness.bedwars;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

final class BedWarsMotion {
    private static final double[] LEDGE_LOOKAHEAD = {0.55, 1.35};

    static boolean walk(MinecraftClient client, BlockPos floor, double tolerance) {
        var player = client.player;
        Vec3d delta = Vec3d.ofBottomCenter(floor.up()).subtract(player.getPos());
        double distance = delta.horizontalLength();
        if (distance <= tolerance && player.isOnGround() && Math.abs(delta.y) < .65) {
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
        if (length < 0.01) return false;
        for (double distance : LEDGE_LOOKAHEAD) {
            BlockPos ahead = BlockPos.ofFloored(player.getX() + dx * distance / length,
                player.getY() - 0.2, player.getZ() + dz * distance / length);
            if (!supports(client, ahead) && !supports(client, ahead.down())) return true;
        }
        return false;
    }

    static boolean brakingAtLedge(MinecraftClient client) {
        var player = client.player;
        if (!player.isOnGround()) return false;
        BlockPos under = floor(player);
        Vec3d velocity = player.getVelocity();
        return (!supports(client, under) && !supports(client, under.down())) || nearLedge(client, velocity.x, velocity.z);
    }

    static BlockPos floor(ClientPlayerEntity player) {
        return BlockPos.ofFloored(player.getX(), player.getY() - .2, player.getZ());
    }

    static boolean supports(MinecraftClient client, BlockPos pos) {
        return client.world.getBlockState(pos).isSideSolidFullSquare(client.world, pos, Direction.UP);
    }

    static boolean headroom(MinecraftClient client, BlockPos floor) {
        return client.world.getBlockState(floor.up()).getCollisionShape(client.world, floor.up()).isEmpty()
            && client.world.getBlockState(floor.up(2)).getCollisionShape(client.world, floor.up(2)).isEmpty();
    }

    static void move(MinecraftClient client, boolean forward, boolean back, boolean sneak) {
        var keys = client.options;
        keys.forwardKey.setPressed(forward);
        keys.backKey.setPressed(back);
        keys.sneakKey.setPressed(sneak);
    }

    static boolean lookAt(ClientPlayerEntity player, Vec3d point) {
        Vec3d delta = point.subtract(player.getEyePos());
        return turn(player, (float) Math.toDegrees(Math.atan2(-delta.x, delta.z)),
            (float) -Math.toDegrees(Math.atan2(delta.y, delta.horizontalLength())));
    }

    static boolean turn(ClientPlayerEntity player, float yaw, float pitch) {
        float yawError = MathHelper.wrapDegrees(yaw - player.getYaw());
        float pitchError = pitch - player.getPitch();
        player.setYaw(player.getYaw() + MathHelper.clamp(yawError, -15, 15));
        player.setPitch(player.getPitch() + MathHelper.clamp(pitchError, -10, 10));
        return Math.abs(yawError) < 15;
    }

    static BlockHitResult sight(MinecraftClient client, Vec3d end) {
        var player = client.player;
        return client.world.raycast(new RaycastContext(player.getEyePos(), end, RaycastContext.ShapeType.OUTLINE,
            RaycastContext.FluidHandling.NONE, player));
    }

    static BlockHitResult crosshair(MinecraftClient client) {
        var player = client.player;
        return sight(client, player.getEyePos().add(player.getRotationVec(1).multiply(player.getBlockInteractionRange())));
    }

    static boolean seen(MinecraftClient client, BlockPos floor) {
        BlockHitResult hit = sight(client, Vec3d.ofCenter(floor).add(0, .49, 0));
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(floor);
    }

    static List<BlockPos> pathTo(MinecraftClient client, Set<BlockPos> goals, int range) {
        BlockPos start = floor(client.player);
        if (goals.contains(start)) return List.of(start);
        var queue = new ArrayDeque<BlockPos>();
        var parents = new HashMap<BlockPos, BlockPos>();
        queue.add(start);
        parents.put(start, start);
        while (!queue.isEmpty()) {
            BlockPos current = queue.removeFirst();
            for (Direction direction : Direction.Type.HORIZONTAL) {
                BlockPos next = current.offset(direction);
                if (parents.containsKey(next) || next.getManhattanDistance(start) > range || !seen(client, next)
                    || !supports(client, next) || !headroom(client, next)) continue;
                parents.put(next, current);
                if (goals.contains(next)) {
                    var reverse = new ArrayDeque<BlockPos>();
                    for (BlockPos step = next; !step.equals(start); step = parents.get(step)) reverse.addFirst(step);
                    return List.copyOf(reverse);
                }
                queue.addLast(next);
            }
        }
        return List.of();
    }

    static boolean use(MinecraftClient client, BlockHitResult hit) {
        if (!client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit).isAccepted()) return false;
        client.player.swingHand(Hand.MAIN_HAND);
        return true;
    }
}
