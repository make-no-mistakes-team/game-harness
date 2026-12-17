package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.CellProbe;
import java.util.Collection;
import java.util.List;
import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Item;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A floor patch needs a view of the outward face, not just proximity to the hole. */
record BlockRepair(BlockPos target, Pathfinder.Plan path) {
    static boolean place(ClientPlayerEntity player, Motor motor, Motor.PlacementHit hit, int slot) {
        // A newly requested sneak takes effect on the next input tick. Don't open the
        // table or furnace used as an anchor in the meantime.
        motor.requestSneak();
        if (!player.isSneaking()) {
            motor.lookAtPoint(hit.point(), Motor.LookMode.FINE);
            return false;
        }
        return motor.placeBlockAgainst(hit.support(), hit.face(), hit.point(), slot);
    }

    static boolean confirmed(Item expected, BlockState placed) {
        return !placed.isAir() && placed.getBlock().asItem() == expected;
    }

    static BlockRepair choose(CellProbe probe, BlockPos feet, Collection<BlockPos> targets) {
        var walks = PortalWorksite.walks(probe, feet, targets.size() == 1
            && targets.iterator().next().up().getSquaredDistance(feet) == 1 ? 0 : 10);
        BlockPos best = null, stand = null;
        int distance = Integer.MAX_VALUE;
        for (BlockPos p : targets) {
            if (!probe.isPassableAir(p) && !probe.isStillLava(p)) continue;
            boolean inspect = probe.unknown(p.up()) || probe.unknown(p.up(2));
            if (!inspect && (!probe.isPassableAir(p.up()) || !probe.isPassableAir(p.up(2)))) continue;
            for (Direction side : Direction.Type.HORIZONTAL) {
                BlockPos rim = p.offset(side).up();
                var walk = walks.get(rim);
                if (walk != null && (!inspect || walk.distance() > 0) && walk.distance() < distance) {
                    best = p;
                    stand = rim;
                    distance = walk.distance();
                }
            }
        }
        return best == null ? null : new BlockRepair(best, PortalWorksite.path(walks, stand));
    }

    Vec3d edge() {
        return RouteExecutor.bridgeEdgeTarget(path.bestNode(), target.up());
    }

    /** Called only when no live face is available. Never issue a walk onto the missing block. */
    static void approach(ClientPlayerEntity player, ClientWorld world, Motor motor, RouteExecutor route,
                         CellProbe probe, BlockPos target, int tick) {
        if (route.hasPlan()) {
            route.tick(tick, false);
            return;
        }
        motor.requestSneak();
        if (!player.isOnGround()) return;
        BlockPos feet = player.getBlockPos();
        // The player's center can cross into the missing column before the use ray settles.
        if (feet.equals(target.up())) {
            for (Direction side : Direction.Type.HORIZONTAL) {
                BlockPos anchor = target.offset(side);
                if (probe.isSolid(anchor) && RouteExecutor.supportsPlayer(player.getBoundingBox(), anchor)) {
                    feet = anchor.up();
                    break;
                }
            }
        }
        BlockRepair repair = choose(probe, feet, List.of(target));
        if (repair == null) {
            motor.lookAtPoint(Vec3d.ofCenter(target), Motor.LookMode.SCAN);
        } else if (!repair.path.isEmpty()) {
            route.setPlan(repair.path);
            route.tick(tick, false);
        } else if (Perception.isSolidSupport(world.getBlockState(feet.down()))
                && Pathfinder.dry(world.getBlockState(target.up())) && Pathfinder.dry(world.getBlockState(target.up(2)))
                && world.getBlockState(target).isReplaceable()) {
            Vec3d center = Vec3d.ofBottomCenter(feet);
            Vec3d edge = repair.edge();
            // Center across the face before leaning, so the outside corner cannot catch a foot.
            double lateral = edge.x == center.x ? player.getX() - center.x : player.getZ() - center.z;
            motor.moveToward(Math.abs(lateral) > .21 ? center : edge, false, false, true, false);
            motor.lookAtPoint(Vec3d.ofCenter(feet.down()).lerp(Vec3d.ofCenter(target), .49), Motor.LookMode.FINE);
        }
    }
}
