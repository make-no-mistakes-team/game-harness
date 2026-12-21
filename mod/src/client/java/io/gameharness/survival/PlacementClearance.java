package io.gameharness.survival;

import java.util.function.BooleanSupplier;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** Clear only an observed, non-loadbearing occupant of the exact destination.
 * Never transfer permission to the block behind it or to the supporting tread. */
final class PlacementClearance {
    record Result(boolean blocked, String detail) {}

    /** A failed contact is local to the same target, witness and viewpoint. */
    record Barrier(BlockPos target, BlockState seen, BlockPos feet, String detail) {
        String obstacle(BlockPos now, BlockState observed) {
            if (observed != null && observed != seen) return null;
            if (now.getSquaredDistance(feet) > 4 && now.getSquaredDistance(target) <= 16) return null;
            return detail;
        }
    }

    private final PortalOpening search = new PortalOpening();
    private BlockPos target;
    private int started, checkingSince = -1;
    private boolean issued;
    private String checking;

    String obstacle() { return checking; }
    boolean workingAt(BlockPos p) { return p.equals(target); }

    void clear() {
        target = null;
        checking = null;
        checkingSince = -1;
        issued = false;
        search.reset();
    }

    static boolean removable(BlockState state) {
        if (state == null || state.isAir() || !state.getFluidState().isEmpty() || state.hasBlockEntity()
                || Perception.isHazardBlock(state) || Perception.isUnbreakable(state)
                || state.getBlock() instanceof FallingBlock || state.contains(Properties.DOUBLE_BLOCK_HALF)) return false;
        return (ShoreWaterfall.light(state) || state.isOf(Blocks.SOUL_TORCH) || state.isOf(Blocks.SOUL_WALL_TORCH)
                || state.isReplaceable() && state.getHardness(null, BlockPos.ORIGIN) == 0)
            && state.getCollisionShape(EmptyBlockView.INSTANCE, BlockPos.ORIGIN).isEmpty();
    }

    static boolean safe(BlockPos p, BlockState seen, BlockState live, BlockPos support,
                        BlockState above, boolean besideFluid) {
        return !p.equals(support) && seen == live && removable(live) && !besideFluid
            && above != null && above.getFluidState().isEmpty() && !(above.getBlock() instanceof FallingBlock);
    }

    static String describe(BlockPos p, BlockState observed) {
        String material = observed == null ? "unverified cell" : Registries.BLOCK.getId(observed.getBlock()).getPath();
        return material + " at " + p.toShortString();
    }

    /** A player leaning over a torch can overlap its XZ footprint without
     * placing weight on it. Keep the actual support and body volume intact. */
    static boolean outsideBody(BlockPos p, BlockPos floor, Box body) {
        return !p.equals(floor) && !body.intersects(new Box(p));
    }

    private static boolean ready(ClientPlayerEntity player, ClientWorld world, Perception sight,
                                 BlockPos p, BlockState expected) {
        var floor = player.supportingBlockPos.orElse(player.getBlockPos().down());
        return player.isOnGround() && !player.isTouchingWater() && !player.isInLava() && !player.isOnFire()
            && outsideBody(p, floor, player.getBoundingBox())
            && Perception.isSolidSupport(world.getBlockState(floor))
            && expected == sight.getObserved(p) && safe(p, expected, world.getBlockState(p), floor,
                world.getBlockState(p.up()), sight.isNearKnownFluidAboveOrSide(p.getX(), p.getY(), p.getZ()));
    }

    /** Null releases the placement back to the caller, which must re-acquire its own face. */
    Result tick(ClientPlayerEntity player, ClientWorld world, Perception sight, Motor motor, RouteExecutor route,
                BlockPos p, int tick, BooleanSupplier permitted) {
        if (!p.equals(target)) {
            clear();
            target = p;
            started = tick;
        }
        var state = world.getBlockState(p);
        var seen = sight.getObserved(p);
        if (state.isAir() && (!issued || search.cleared(tick, state == seen))) {
            clear();
            return null;
        }
        if (!issued && state.isReplaceable() && (!removable(state) || motor.findPlacementHit(p) != null)) {
            clear();
            return null;
        }
        String cell = describe(p, state == seen ? seen : null);
        checking = "placement clearance unconfirmed for " + cell;
        if (tick - started > 90) return new Result(true, "no confirmed clearance for " + cell);
        if (state != seen || state.isAir()) {
            if (checkingSince < 0) checkingSince = tick;
            if (tick - checkingSince > 20) return new Result(true, "no fresh contact with " + cell);
            var point = Vec3d.ofCenter(p);
            motor.lookAtPoint(point, Motor.LookMode.FINE);
            sight.inspectChannelPoint(point);
            return new Result(false, "checking clearance at " + p.toShortString());
        }
        checkingSince = -1;
        if (!removable(state)) return new Result(true, "placement blocked by " + cell);
        var feet = player.getBlockPos();
        var step = search.active();
        if (step == null) {
            var direct = new PortalOpening.Step(feet, p, true);
            if (search.available(direct) && motor.findAimPoint(p) != null && ready(player, world, sight, p, state)) {
                step = direct;
            } else {
                var probe = PortalCaster.observedProbe(sight);
                var walks = PortalWorksite.walks(probe, feet, 5);
                step = search.nonSupportingContact(probe, walks, p);
            }
            if (step == null) return new Result(true, "no safe removal angle for " + cell);
            search.begin(step, tick);
            route.clear();
        }
        if (!feet.equals(step.stand())) {
            if (!route.hasPlan() && player.isOnGround()) {
                var walks = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, 5);
                if (walks.containsKey(step.stand())) route.setPlan(PortalWorksite.path(walks, step.stand()));
                else search.walkFailed();
            }
            if (route.hasPlan()) {
                var result = route.tick(tick, false);
                if (result == RouteExecutor.Status.INVALIDATED || result == RouteExecutor.Status.STUCK) search.walkFailed();
                if (result != RouteExecutor.Status.RUNNING) route.clear();
            }
            return new Result(false, "seeking a dry angle for " + cell);
        }
        route.clear();
        motor.requestSneak();
        if (!player.isOnGround()) return new Result(false, "settling footing for " + cell);
        if (!permitted.getAsBoolean()) return new Result(true, "unsafe to clear " + cell);
        if (search.stalled(tick, motor.breakingProgress(p)) || motor.findAimPoint(p) == null
                || !ready(player, world, sight, p, state)) {
            search.finish(false);
            return new Result(false, "rechecking angle for " + cell);
        }
        if (player.isSneaking()) {
            issued = true;
            motor.minePassage(p, () -> p.equals(target) && permitted.getAsBoolean() && ready(player, world, sight, p, state));
        }
        return new Result(false, "clearing " + cell);
    }
}
