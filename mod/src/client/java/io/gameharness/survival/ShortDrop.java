package io.gameharness.survival;

import java.util.Set;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import static io.gameharness.survival.SafeDescent.RunStatus;

/** Inspect a lip from supported footing, then walk off only toward a verified landing. */
final class ShortDrop {
    private final Motor motor;
    private final Perception sight;
    private final ProgressMonitor monitor;
    private final BlockPos origin;
    private final Direction first;
    private final int started;
    private final Set<BlockPos> rejected;
    private LedgeExit.Drop target;
    private int alignedSince, launched, settled;
    private boolean airborne;

    ShortDrop(Motor motor, Perception sight, ProgressMonitor monitor,
              BlockPos origin, Direction first, Set<BlockPos> rejected, int tick) {
        this.motor = motor;
        this.sight = sight;
        this.monitor = monitor;
        this.origin = origin;
        this.first = first;
        this.rejected = Set.copyOf(rejected);
        started = tick;
    }

    BlockPos origin() { return origin; }
    LedgeExit.Drop target() { return target; }

    String status() {
        if (target == null) return "inspecting footing below the ledge";
        return airborne ? "settling on the lower tread" : "lining up a short descent from the ledge";
    }

    static BlockPos support(ClientPlayerEntity player, Perception sight) {
        return LedgeExit.support(player.getBlockPos(), player.getBoundingBox(),
            p -> LedgeExit.cell(sight.getObserved(p)));
    }

    // Read a live state only to veto a changed step. Unseen cells stay unknown.
    static BlockState checked(BlockPos p, Function<BlockPos, BlockState> seen,
                              Function<BlockPos, BlockState> live) {
        BlockState observed = seen.apply(p);
        return observed != null && observed.equals(live.apply(p)) ? observed : null;
    }

    static Function<BlockPos, BlockState> corridor(Perception sight, ClientWorld world) {
        return p -> {
            if (sight.isNearKnownLava(p.getX(), p.getY(), p.getZ())) return null;
            return checked(p, sight::getObserved, world::getBlockState);
        };
    }

    static boolean exposed(ClientPlayerEntity player, Perception sight, int tick) {
        return player.isOnFire() || player.isTouchingWater() || player.isInLava() || player.hasVehicle()
            || !player.getStatusEffects().isEmpty() || tick - sight.lastHurtTick() < 100
            || sight.isCombatFlowActive() || sight.hasIncomingArrow() || !sight.activeThreats(player).isEmpty();
    }

    RunStatus tick(ClientPlayerEntity player, ClientWorld world, LedgeExit.Risk risk, int tick) {
        int elapsed = tick - started;
        if (elapsed > 150 || launched > 0 && tick - launched > 28) return refuse("ledge_exit_timeout");
        if (!player.isOnGround()) {
            if (launched == 0) return refuse("displaced_from_ledge");
            airborne = true;
            Vec3d pos = player.getPos(), v = player.getVelocity();
            BlockPos pad = target.landing();
            double x = pad.getX() + .5 - pos.x - 4 * v.x;
            double z = pad.getZ() + .5 - pos.z - 4 * v.z;
            if (x * x + z * z > .025) motor.moveRelativeToYaw(x, z, false, false);
            return RunStatus.RUNNING;
        }
        var seen = corridor(sight, world);
        if (airborne) {
            BlockPos pad = target.landing();
            BlockPos feet = player.getBlockPos();
            if (!(feet.equals(pad) || feet.equals(pad.offset(target.side())))
                    || LedgeExit.cell(seen.apply(feet.down())) != LedgeExit.Cell.GROUND
                    || player.isTouchingWater() || player.isOnFire()) return refuse("missed_ledge_landing");
            motor.requestSneak();
            return ++settled >= 2 ? RunStatus.COMPLETED : RunStatus.RUNNING;
        }
        if (!risk.allows(4) || !origin.equals(support(player, sight)) || !LedgeExit.stranded(origin, seen, monitor::visitedDuringStall)
                || Math.abs(player.getY() - origin.getY()) > .01) return refuse("ledge_exit_conditions_changed");

        LedgeExit.Drop candidate = LedgeExit.drop(origin, risk, seen, rejected, monitor::visitedDuringStall);
        if (target != null && !target.equals(candidate)) return refuse("ledge_exit_changed_before_takeoff");
        if (candidate != null && target == null) {
            target = candidate;
            alignedSince = tick;
        }
        Direction side = first;
        if (target == null) {
            side = inspectSide(origin, first, elapsed, p -> LedgeExit.cell(seen.apply(p)));
            if (side == null) return refuse("no_witnessed_short_drop_with_dry_runout");
        } else {
            if (tick - alignedSince > 40) return refuse("cannot_align_on_ledge");
            side = target.side();
        }
        float yaw = (float) Math.toDegrees(Math.atan2(-side.getOffsetX(), side.getOffsetZ()));
        motor.lookAtAngles(yaw, 74, Motor.LookMode.NORMAL);
        BlockPos column = origin.offset(side);
        if (target == null) {
            sight.inspectChannelPoint(Vec3d.ofCenter(column.down(6)));
            // The body can overlap the next column before its center crosses the seam.
            // Look at the space under a possible overhang as well as both floors.
            BlockPos beyond = column.offset(side);
            sight.inspectChannelPoint(Vec3d.ofCenter(beyond.down(2)));
            sight.inspectChannelPoint(Vec3d.ofCenter(beyond.down(4)));
            sight.inspectChannelPoint(Vec3d.ofCenter(beyond.down(6)));
        }
        Vec3d lip = Vec3d.ofBottomCenter(origin).add(side.getOffsetX() * .63, 0, side.getOffsetZ() * .63);
        if (target != null && (launched > 0 || ready(player.getPos(), player.getVelocity(), lip,
                MathHelper.wrapDegrees(player.getYaw() - yaw), player.isSprinting()))) {
            if (launched == 0) launched = tick;
            // Keep the normal footing guard and its in-flight braking. No jump or sprint.
            motor.moveToLanding(target.landing(), false);
        } else {
            motor.moveToward(lip, false, false, true, false);
        }
        return RunStatus.RUNNING;
    }

    static Direction inspectSide(BlockPos origin, Direction first, int elapsed, LedgeExit.Probe probe) {
        int remaining = elapsed / 25;
        Direction side = first;
        for (int i = 0; i < 4; i++, side = side.rotateYClockwise()) {
            if (LedgeExit.openLip(origin.offset(side), probe) && remaining-- == 0) return side;
        }
        return null;
    }

    static boolean ready(Vec3d pos, Vec3d velocity, Vec3d lip, float yawError, boolean sprinting) {
        return !sprinting && Math.abs(yawError) <= 6 && pos.squaredDistanceTo(lip) < .012
            && velocity.horizontalLengthSquared() < .0016 && velocity.y <= 0;
    }

    RunStatus refuse(String reason) {
        monitor.escapeRefused(reason);
        motor.requestSneak();
        return RunStatus.REFUSED;
    }
}
