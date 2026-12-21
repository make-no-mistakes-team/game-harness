package io.gameharness.survival;

import java.util.ArrayDeque;
import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.BlockItem;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

/** A return path after handing something over on a high ledge. Never cut the ledge itself. */
final class PursuitColumn {
    private record Tread(BlockPos pos, BlockState placed) {}
    private final ArrayDeque<Tread> steps = new ArrayDeque<>();
    private int since;
    private boolean returning, followingDown;

    /** Only an actual placement with a matching hotbar debit can become a return step. */
    RouteExecutor.Status advance(ClientPlayerEntity player, ClientWorld world, Motor motor,
                                 RouteExecutor route, int tick) {
        int slot = route.isMidPillar() ? motor.findHotbarScaffold() : -1;
        if (slot < 0 || player.isOnGround()) return route.tick(tick, true);
        var before = player.getInventory().getStack(slot);
        int stock = before.getCount();
        var item = before.getItem();
        BlockPos at = player.getBlockPos().down();
        boolean clear = world.getBlockState(at).isReplaceable();
        var result = route.tick(tick, false);
        var placed = world.getBlockState(at);
        if (clear && item instanceof BlockItem block && placed.isOf(block.getBlock())
                && player.getInventory().getStack(slot).getCount() == stock - 1) {
            if (!steps.isEmpty() && !steps.peek().pos().up().equals(at)) steps.clear();
            steps.push(new Tread(at, placed));
        }
        return result;
    }

    static boolean below(int top, int base, double targetY) {
        return top - base >= 2 && targetY <= base + 1;
    }

    /** Follow the player back down the approach while their last sighting is still useful. */
    boolean followDown(ChatPlan plan, ClientPlayerEntity player, ClientWorld world, Perception sight,
                       Pathfinder paths, RouteExecutor route, Motor motor, int tick) {
        if (steps.isEmpty()) return false;
        if (!followingDown) {
            if (plan.lastSeen == null || tick - plan.seenTick > PursuitClimb.SIGHT_TICKS
                    || !player.isOnGround() || route.isMidPillar()
                    || !below(steps.peek().pos().getY() + 1, steps.getLast().pos().getY(), plan.lastSeen.y)) return false;
            route.clear();
            start(tick);
            followingDown = true;
        }
        if (plan.lastSeen != null && plan.lastSeen.y <= steps.getLast().pos().getY() + 1
                && tick(player, world, sight, paths, route, motor, tick)) return true;
        followingDown = false;
        steps.clear();
        route.clear();
        return false;
    }

    boolean start(int tick) {
        if (steps.isEmpty()) return false;
        since = tick;
        returning = false;
        return true;
    }

    static boolean removable(BlockPos owned, BlockState placed, BlockPos feet, BlockState floor,
                             BlockState below, boolean shared) {
        return !shared && owned.equals(feet.down()) && placed.equals(floor)
                && Motor.isScaffoldItem(floor.getBlock().asItem()) && Perception.isSolidSupport(below)
                && !Pathfinder.protectedBlock(below);
    }

    private boolean safe(ClientPlayerEntity player, ClientWorld world, Perception sight, Tread step) {
        var pos = step.pos();
        return player.isOnGround() && !player.isTouchingWater()
                && !sight.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())
                && !sight.isNearKnownFluidAboveOrSide(pos.getX(), pos.getY(), pos.getZ())
                && removable(pos, step.placed(), player.getBlockPos(), world.getBlockState(pos),
                    world.getBlockState(pos.down()), !world.getOtherEntities(player,
                        new Box(pos.up()).expand(.31, .5, .31), e -> e instanceof net.minecraft.entity.LivingEntity).isEmpty());
    }

    boolean tick(ClientPlayerEntity player, ClientWorld world, Perception sight, Pathfinder paths,
                 RouteExecutor route, Motor motor, int tick) {
        if (tick - since > 80 || player.getHealth() <= 6 || !sight.visibleHostiles().isEmpty()
                || player.isTouchingWater() || player.hasVehicle()) return false;
        if (!player.isOnGround()) return true;
        Tread top = steps.peek();
        if (top.pos().equals(motor.lastBrokenBlock()) && motor.lastBrokenTick() >= since
                && world.getBlockState(top.pos()).isAir()) {
            steps.pop();
            since = tick;
            if (steps.isEmpty()) return false;
            top = steps.peek();
        }
        var target = top.pos().up();
        if (!target.equals(player.getBlockPos())) {
            if (returning || target.getSquaredDistance(player.getBlockPos()) > 49) return false;
            if (!route.hasPlan()) {
                var path = paths.search(sight, player, player.getBlockPos(), Pathfinder.Goal.near(target, .5),
                        TeammatePursuit.walking(player.getHealth()));
                if (!path.complete() || path.isEmpty()) return false;
                route.setPlan(path);
            }
            return route.tick(tick, false) == RouteExecutor.Status.RUNNING;
        }
        if (!returning) {
            route.clear();
            returning = true;
            since = tick;
        }
        if (!safe(player, world, sight, top)) return false;
        Vec3d center = Vec3d.ofBottomCenter(target);
        if (player.getPos().squaredDistanceTo(center) > .14 * .14) {
            motor.moveToward(center, false, false, true, false);
        } else {
            var step = top;
            motor.minePassage(top.pos(), () -> safe(player, world, sight, step));
        }
        return true;
    }
}
