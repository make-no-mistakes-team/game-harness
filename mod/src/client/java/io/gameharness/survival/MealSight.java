package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.projectile.ProjectileUtil;
import net.minecraft.predicate.entity.EntityPredicates;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** A short look away from an interaction that would consume the use key. */
final class MealSight {
    record Aim(float yaw, float pitch) {}
    interface Probe { boolean clear(float yaw, float pitch); }

    enum Step { LOOK, WAIT, READY, RETRY }

    private static final int[] RADII = {4, 8, 14, 22, 32, 46, 64, 80};

    private Aim aim;
    private int lastTick, attempts;

    void reset() {
        aim = null;
        attempts = 0;
    }

    Aim aim() { return aim; }

    Step check(int tick, float yaw, float pitch, boolean screenOpen, boolean crosshairReady, Probe probe) {
        if (tick - lastTick != 1) reset();
        lastTick = tick;
        if (++attempts > 24) {
            reset();
            return Step.RETRY;
        }
        if (screenOpen) return Step.WAIT;
        if (probe.clear(yaw, pitch)) {
            // The camera may clear the face before vanilla refreshes its hit.
            // Hold that pose and require both observations before using food.
            if (!crosshairReady) return Step.WAIT;
            reset();
            return Step.READY;
        }
        if (aim == null || !probe.clear(aim.yaw(), aim.pitch())) aim = nearby(yaw, pitch, probe);
        return aim == null ? Step.RETRY : Step.LOOK;
    }

    static Aim nearby(float yaw, float pitch, Probe probe) {
        // Try the smallest movement first. Require room just inside the chosen
        // direction so settling short of a block edge cannot open its menu.
        float towardLevel = pitch > 0 ? -1 : 1;
        float previous = 0;
        for (int radius : RADII) {
            for (int i = 0; i < 8; i++) {
                double angle = i * Math.PI / 4;
                float u = (float) Math.sin(angle), v = towardLevel * (float) Math.cos(angle);
                float y = yaw + radius * u, p = pitch + radius * v;
                if (Math.abs(p) <= 89 && probe.clear(y, p) && probe.clear(y - 1.5f * u, p - 1.5f * v)) {
                    float low = previous, high = radius;
                    for (int j = 0; j < 3; j++) {
                        float mid = (low + high) / 2;
                        y = yaw + mid * u;
                        p = pitch + mid * v;
                        if (probe.clear(y, p) && probe.clear(y - 1.5f * u, p - 1.5f * v)) high = mid;
                        else low = mid;
                    }
                    return new Aim(yaw + high * u, pitch + high * v);
                }
            }
            previous = radius;
        }
        return null;
    }

    static boolean clearHit(HitResult hit, Function<BlockPos, BlockState> states) {
        if (hit == null) return false;
        if (hit.getType() == HitResult.Type.MISS) return true;
        if (!(hit instanceof BlockHitResult block)) return false;
        BlockState state = states.apply(block.getBlockPos());
        // Food can also plant, compost or trigger a block instead of starting a bite.
        return state != null && !state.hasBlockEntity() && !SurvivalReflexes.isInteractiveBlockForUse(state)
            && !state.isOf(Blocks.COMPOSTER) && !state.isOf(Blocks.FARMLAND) && !state.isOf(Blocks.CAKE)
            && !state.isOf(Blocks.NOTE_BLOCK) && !state.isOf(Blocks.RESPAWN_ANCHOR);
    }

    static boolean clear(ClientPlayerEntity player, ClientWorld world, float yaw, float pitch) {
        Vec3d eye = player.getEyePos();
        Vec3d direction = Vec3d.fromPolar(pitch, yaw);
        Vec3d end = eye.add(direction.multiply(player.getBlockInteractionRange()));
        BlockHitResult hit = world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE,
            RaycastContext.FluidHandling.NONE, player));
        if (!clearHit(hit, world::getBlockState)) return false;
        double reach = Math.min(player.getEntityInteractionRange(), eye.distanceTo(hit.getPos()));
        Vec3d ray = direction.multiply(reach);
        return ProjectileUtil.raycast(player, eye, eye.add(ray), player.getBoundingBox().stretch(ray).expand(1),
            EntityPredicates.CAN_HIT, reach * reach) == null;
    }
}
