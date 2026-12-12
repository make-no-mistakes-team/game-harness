package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** A straight sprint jump over one empty square, not a way to cross an unmeasured drop. */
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
