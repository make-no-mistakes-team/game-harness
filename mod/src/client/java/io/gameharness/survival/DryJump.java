package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** Takeoff and landing checks for dry sprint jumps. */
final class DryJump {
    private DryJump() {}

    static boolean safe(Function<BlockPos, BlockState> seen, BlockPos from, BlockPos to) {
        int dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ(), rise = to.getY() - from.getY();
        if (dx * dx + dz * dz != 4 || rise < 0 || rise > 1) return false;
        BlockPos gap = from.add(dx / 2, 0, dz / 2);
        BlockPos runout = to.add(dx / 2, 0, dz / 2);
        // Missing the takeoff must mean a one-block step down, never a fall, swim, or clutch.
        if (!clear(seen.apply(gap.down())) || !tread(seen.apply(gap.down(2)))
                || !tread(seen.apply(from.down())) || !tread(seen.apply(to.down()))
                || !tread(seen.apply(runout.down()))) return false;
        // The apex puts the player's head slightly above y+3, even on a level jump.
        for (int dy = 0; dy <= 3; dy++) {
            if (!clear(seen.apply(from.up(dy))) || !clear(seen.apply(gap.up(dy)))) return false;
            if (dy >= rise && !clear(seen.apply(to.up(dy - rise)))) return false;
        }
        return clear(seen.apply(runout)) && clear(seen.apply(runout.up())) && clear(seen.apply(runout.up(2)));
    }

    private static boolean clear(BlockState state) {
        return Perception.isPassable(state) && state.getFluidState().isEmpty();
    }

    private static boolean tread(BlockState state) {
        return Perception.isSolidSupport(state) && state.isFullCube(EmptyBlockView.INSTANCE, BlockPos.ORIGIN)
            && !state.isOf(Blocks.HONEY_BLOCK) && !state.isOf(Blocks.SLIME_BLOCK)
            && !state.isOf(Blocks.ICE) && !state.isOf(Blocks.BLUE_ICE) && !state.isOf(Blocks.PACKED_ICE);
    }

    // At sprint speed the first two ticks can carry the leading shoulder
    // into the riser before the boots clear it. Start on the preceding
    // block when the lip and a broad, level runout are already in view.
    // The local check only vetoes a jump. It adds nothing to the map.
    static boolean runningRise(Vec3d pos, Vec3d velocity, double dx, double dz, double viewX, double viewZ,
                               Function<BlockPos, BlockState> seen, Function<BlockPos, BlockState> live) {
        double along = velocity.x * dx + velocity.z * dz;
        // Vanilla flat sprint reaches ~0.28 b/tick; capping at 0.20 blocked normal running rises.
        if (along < .09 || along > .35 || Math.abs(velocity.x * dz - velocity.z * dx) > .06
                || dx * viewX + dz * viewZ < .85 || Math.abs(pos.y - Math.rint(pos.y)) > .05) return false;
        // The extra impulse goes where the player faces. Recheck the
        // corridor on that bearing, including motion carried into takeoff.
        double vx = velocity.x + .127 * dx + .20 * viewX;
        double vz = velocity.z + .127 * dz + .20 * viewZ;
        double speed = Math.hypot(vx, vz);
        double x = vx / speed, z = vz / speed;
        var lip = BlockPos.ofFloored(pos.x + x * 1.85, pos.y, pos.z + z * 1.85);
        if (!tread(seen.apply(lip)) || !tread(live.apply(lip))) return false;
        // A shallow step, not a gap jump. Check the footing under the
        // actual path and both sides of the landing through the next stride.
        for (int i = 0; i <= 10; i++) {
            double d = i * .38;
            var center = BlockPos.ofFloored(pos.x + d * x, pos.y, pos.z + d * z);
            boolean up = tread(seen.apply(center));
            if (i <= 3 && up || i >= 5 && !up) return false;
            var floor = up ? center : center.down();
            if (!tread(seen.apply(floor)) || !tread(live.apply(floor))) return false;
            for (int side = -1; side <= 1; side++) {
                var p = BlockPos.ofFloored(pos.x + d * x - side * .38 * z, pos.y, pos.z + d * z + side * .38 * x);
                var base = live.apply(p);
                if (!clear(base) && (i <= 3 || !tread(base))) return false;
                if (!clear(live.apply(p.up())) || !clear(live.apply(p.up(2))) || !clear(live.apply(p.up(3)))) return false;
                if (side != 0 && i >= 6) {
                    var shoulder = center.add(Math.abs(z) > Math.abs(x) ? side : 0, 0,
                        Math.abs(z) > Math.abs(x) ? 0 : side);
                    if (!tread(live.apply(shoulder)) || !clear(live.apply(shoulder.up()))
                            || !clear(live.apply(shoulder.up(2)))) return false;
                }
            }
        }
        return true;
    }

    enum Takeoff { CENTER, TURN, RUN, JUMP }

    static Takeoff takeoff(double along, double side, double yawError, double forwardSpeed,
                           double lateralSpeed, boolean sprinting) {
        if (Math.abs(side) > .15 || along > .45) return Takeoff.CENTER;
        if (Math.abs(yawError) > 6 || Math.abs(lateralSpeed) > .035) return Takeoff.TURN;
        if (sprinting && forwardSpeed >= .05 && along >= -.04) return Takeoff.JUMP;
        return along > .2 ? Takeoff.CENTER : Takeoff.RUN;
    }

    /** Keep the run-up centered. Don't simply hold forward off the rim while the camera turns. */
    static boolean steer(ClientPlayerEntity player, Motor motor, Pathfinder.Step step) {
        BlockPos from = step.from(), to = step.to();
        int dx = (to.getX() - from.getX()) / 2, dz = (to.getZ() - from.getZ()) / 2;
        double x = player.getX() - from.getX() - .5, z = player.getZ() - from.getZ() - .5;
        double along = x * dx + z * dz, side = x * dz - z * dx;
        Vec3d landing = Vec3d.ofBottomCenter(to);
        if (player.isTouchingWater() || player.getY() < from.getY() - .1) return false;
        if (!player.isOnGround()) {
            // Release early: sprint-jump momentum carries well past a two-block target.
            Vec3d v = player.getVelocity();
            double projected = along + 4 * (v.x * dx + v.z * dz);
            if (projected < 2) motor.moveToward(landing, false, false, false, false);
            else if (projected > 2.65) motor.moveRelativeToYaw(-dx, -dz, false, false);
            return true;
        }
        if (along > .65 || player.getHungerManager().getFoodLevel() <= 6 || !motor.hasJumpHeadroom(player)) return false;
        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        motor.lookAtAngles(yaw, 7, Motor.LookMode.NORMAL);
        Vec3d v = player.getVelocity();
        Takeoff action = takeoff(along, side, MathHelper.wrapDegrees(yaw - player.getYaw()),
            v.x * dx + v.z * dz, v.x * dz - v.z * dx, player.isSprinting());
        switch (action) {
            case CENTER -> motor.moveToward(Vec3d.ofBottomCenter(from), false, false, true, false);
            case TURN -> motor.requestSneak();
            case RUN, JUMP -> {
                motor.moveToward(landing, true, action == Takeoff.JUMP, false, false);
                motor.commitLaunch();
            }
        }
        return true;
    }
}
