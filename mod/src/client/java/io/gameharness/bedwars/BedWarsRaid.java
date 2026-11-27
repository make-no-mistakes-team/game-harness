package io.gameharness.bedwars;

import static io.gameharness.bedwars.BedWarsMotion.*;

import java.util.ArrayDeque;
import java.util.HashSet;
import net.minecraft.block.BedBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** Walk and break a bed the player saw, using existing ground or bridges. */
final class BedWarsRaid implements BedWarsSkill {
    private final BlockPos bed;
    private final ArrayDeque<BlockPos> route = new ArrayDeque<>();
    private boolean planned, breaking;
    private int aimTicks;

    BedWarsRaid(BlockPos bed) { this.bed = bed; }

    @Override public Result tick(MinecraftClient client, long tick) {
        var player = client.player;
        if (breaking && !(client.world.getBlockState(bed).getBlock() instanceof BedBlock))
            return new Result(true, "bed_removed_from_view");
        if (!planned) {
            planned = true;
            var goals = new HashSet<BlockPos>();
            for (Direction direction : Direction.Type.HORIZONTAL) {
                goals.add(bed.down().offset(direction));
                goals.add(bed.down().offset(direction, 2));
            }
            route.addAll(pathTo(client, goals, 42));
            if (route.isEmpty()) return new Result(false, "no_observed_route_to_bed");
        }
        if (!route.isEmpty()) {
            BlockPos next = route.peekFirst();
            if (!supports(client, next) || !headroom(client, next)) return new Result(false, "bed_route_blocked");
            if (walk(client, next, .31)) route.removeFirst();
            return null;
        }
        move(client, false, false, brakingAtLedge(client));
        lookAt(player, BedWarsTargets.bedAim(bed));
        var hit = crosshair(client);
        if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(bed)
            && client.world.getBlockState(bed).getBlock() instanceof BedBlock) {
            breaking = true;
            if (client.interactionManager.updateBlockBreakingProgress(bed, hit.getSide()))
                player.swingHand(Hand.MAIN_HAND);
        } else if (++aimTicks > 24) return new Result(false, "bed_no_longer_reachable");
        return null;
    }
}
