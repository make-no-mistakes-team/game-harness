package io.gameharness.bedwars;

import static io.gameharness.bedwars.BedWarsMotion.*;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Buys wool from landmarks discovered on this island. */
final class BedWarsSupplies implements BedWarsSkill {
    private BlockPos generator, shop;
    private final ArrayDeque<BlockPos> route = new ArrayDeque<>();
    private int scanTurns;
    private int initialWool = -1;
    private float originalYaw, originalPitch;
    private boolean bought;
    private long nextUse;

    @Override public Result tick(MinecraftClient client, long tick) {
        var player = client.player;
        if (initialWool < 0) {
            initialWool = wool(player);
            originalYaw = player.getYaw();
            originalPitch = player.getPitch();
        }
        bought |= wool(player) > initialWool;
        if (bought) {
            move(client, false, false, brakingAtLedge(client));
            boolean facing = turn(player, originalYaw, originalPitch);
            return facing && Math.abs(player.getPitch() - originalPitch) < 1 ? new Result(true, "bought_wool") : null;
        }
        boolean hasIron = player.getInventory().count(Items.IRON_INGOT) >= 4;
        if ((hasIron ? shop : generator) == null) {
            move(client, false, false, brakingAtLedge(client));
            if (tick % 3 == 0) scan(client);
            if (scanTurns++ >= 48) return new Result(false, hasIron ? "shop_not_seen" : "generator_not_seen");
            turn(player, player.getYaw() + 9, 38);
            return null;
        }
        scanTurns = 0;
        Set<BlockPos> stops = hasIron ? shopApproaches() : Set.of(generator);
        if (!route.isEmpty() && !stops.contains(route.peekLast())) route.clear();
        if (route.isEmpty()) {
            List<BlockPos> path = pathTo(client, stops);
            if (path.isEmpty()) return new Result(false, hasIron ? "no_walkable_shop_approach" : "no_walkable_generator_approach");
            route.addAll(path);
        }
        if (!walk(client, route.peekFirst(), .26)) return null;
        if (route.size() > 1) {
            route.removeFirst();
            return null;
        }
        if (!hasIron) return null;
        lookAt(player, Vec3d.ofCenter(shop));
        if (tick >= nextUse) {
            var hit = crosshair(client);
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(shop)) {
                use(client, hit);
                nextUse = tick + 12;
            }
        }
        return null;
    }

    private void scan(MinecraftClient client) {
        var player = client.player;
        Vec3d eye = player.getEyePos();
        for (int yaw = -42; yaw <= 42; yaw += 14) for (int pitch = 8; pitch <= 68; pitch += 6) {
            Vec3d ray = Vec3d.fromPolar(pitch, player.getYaw() + yaw);
            var hit = sight(client, eye.add(ray.multiply(9)));
            if (hit.getType() != HitResult.Type.BLOCK) continue;
            BlockPos pos = hit.getBlockPos();
            var block = client.world.getBlockState(pos);
            if (block.isOf(Blocks.IRON_BLOCK) && (generator == null || pos.getSquaredDistance(eye) < generator.getSquaredDistance(eye)))
                generator = pos;
            if (block.isOf(Blocks.GOLD_BLOCK) && (shop == null || pos.getSquaredDistance(eye) < shop.getSquaredDistance(eye)))
                shop = pos;
        }
    }

    private Set<BlockPos> shopApproaches() {
        BlockPos floor = shop.down();
        return Set.of(floor.north(), floor.south(), floor.east(), floor.west());
    }

    private static List<BlockPos> pathTo(MinecraftClient client, Set<BlockPos> goals) {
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
                if (parents.containsKey(next) || next.getManhattanDistance(start) > 12 || !seen(client, next)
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

    private static int wool(ClientPlayerEntity player) {
        int count = 0;
        for (int slot = 0; slot < 36; slot++) {
            var stack = player.getInventory().getStack(slot);
            if (stack.isIn(ItemTags.WOOL)) count += stack.getCount();
        }
        return count;
    }
}
