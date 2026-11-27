package io.gameharness.bedwars;

import static io.gameharness.bedwars.BedWarsMotion.*;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Extends a bridge from the current footing in a model-selected direction. */
final class BedWarsBridge implements BedWarsSkill {
    private final Direction direction;
    private final int limit;
    private BlockPos start;
    private BlockPos landing;
    private BlockPos pending;
    private boolean alignedWithLane;
    private boolean crossedNarrowFooting;
    private long nextUse;
    private int placed;

    BedWarsBridge(Direction direction, int limit) {
        this.direction = direction;
        this.limit = limit;
    }

    @Override public Result tick(MinecraftClient client, long tick) {
        var player = client.player;
        if (start == null) {
            start = floor(player);
            if (!player.isOnGround() || !supports(client, start)) return new Result(false, "no_stable_footing");
        }
        if (player.getY() < start.getY() + .6) return new Result(false, "bridge_lost_footing");
        if (landing != null) return walk(client, landing, .32) ? new Result(true, "crossed_to_solid_ground") : null;
        if (!alignedWithLane) {
            alignedWithLane = walk(client, start, .12);
            return null;
        }
        Vec3d relative = player.getPos().subtract(Vec3d.ofBottomCenter(start));
        double advance = relative.x * direction.getOffsetX() + relative.z * direction.getOffsetZ();
        double lateral = Math.abs(relative.x * direction.getOffsetZ() - relative.z * direction.getOffsetX());
        if (lateral > .34) return new Result(false, "off_bridge_lane");
        if (pending != null && supports(client, pending)) {
            placed++;
            pending = null;
        }
        BlockPos anchor = start.offset(direction, (int) Math.floor(advance + .5));
        if (!supports(client, anchor)) anchor = anchor.offset(direction.getOpposite());
        if (!supports(client, anchor)) return new Result(false, "no_bridge_anchor");
        BlockPos next = anchor.offset(direction);
        if (!isShore(client, anchor)) crossedNarrowFooting = true;
        else if (crossedNarrowFooting) {
            landing = isShore(client, next) && headroom(client, next) ? next : anchor;
            return null;
        }
        if (!headroom(client, next)) return new Result(false, "bridge_path_blocked");

        // Look back and crouch toward the exposed side of the last supported cell.
        Vec3d eye = player.getEyePos();
        Vec3d face = Vec3d.ofCenter(anchor).offset(direction, .5).add(0, .27, 0);
        double gap = (eye.x - face.x) * direction.getOffsetX() + (eye.z - face.z) * direction.getOffsetZ();
        float pitch = (float) Math.toDegrees(Math.atan2(eye.y - face.y, Math.max(.04, gap)));
        float yaw = (float) Math.toDegrees(Math.atan2(direction.getOffsetX(), -direction.getOffsetZ()));
        boolean ready = turn(player, yaw, pitch);
        move(client, false, ready, true);
        if (supports(client, next)) return null;
        if (placed >= limit) return new Result(true, "bridge_block_limit_reached");
        int slot = woolSlot(player);
        if (slot < 0) return new Result(placed > 0, "out_of_wool");
        if (!ready || gap < .02 || !player.isOnGround() || tick < nextUse
            || !client.world.getBlockState(next).isAir()) return null;
        BlockHitResult hit = crosshair(client);
        if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(anchor) && hit.getSide() == direction) {
            player.getInventory().selectedSlot = slot;
            nextUse = tick + 5;
            if (use(client, hit)) pending = next;
        }
        return null;
    }

    private boolean isShore(MinecraftClient client, BlockPos ground) {
        if (!supports(client, ground)) return false;
        Direction side = direction.rotateYClockwise();
        return supports(client, ground.offset(side)) || supports(client, ground.offset(side.getOpposite()));
    }

    static int woolSlot(ClientPlayerEntity player) {
        for (int slot = 0; slot < 9; slot++) {
            if (player.getInventory().getStack(slot).isIn(ItemTags.WOOL)) return slot;
        }
        return -1;
    }
}
