package io.gameharness.survival;

import net.minecraft.client.MinecraftClient;
import net.minecraft.item.Items;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Leave an unsafe pillar only toward a witnessed landing, with a bucket for a damaging fall. */
final class TowerEscape {
    private final MinecraftClient client;
    private final Motor motor;
    private final DragonSight sight;
    private BlockPos landing;
    private int chosen;

    TowerEscape(MinecraftClient client, Motor motor, DragonSight sight) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
    }

    void reset() { landing = null; }
    boolean active() { return landing != null; }

    static boolean allowed(double drop, float health, boolean water, boolean knownSafe) {
        if (!knownSafe || !Double.isFinite(drop) || drop < -.5 || drop > 38) return false;
        return drop <= 2 || water || drop <= 3 && health > 6;
    }

    boolean leave(BlockPos base, int tick) {
        var player = client.player;
        if (player == null || client.world == null || base == null) return false;
        boolean water = motor.findHotbarItem(Items.WATER_BUCKET) >= 0;
        if (landing != null && (tick - chosen > 35 || !safe(landing)
                || !allowed(player.getY() - landing.getY(), player.getHealth(), water, true))) landing = null;
        if (landing == null && player.isOnGround()) {
            Vec3d here = player.getPos(), eye = player.getEyePos();
            Vec3d danger = sight.danger();
            Vec3d away = danger == null ? Vec3d.fromPolar(0, player.getYaw())
                    : DragonFight.retreatVector(here, danger, player.getYaw());
            double best = Double.NEGATIVE_INFINITY;
            for (int angle : new int[]{0, -45, 45, -90, 90, -135, 135, 180}) {
                Vec3d direction = away.rotateY((float) Math.toRadians(angle));
                for (double offset : new double[]{1.6, 2.5, 3.5}) {
                    Vec3d target = new Vec3d(here.x + direction.x * offset,
                            Math.max(base.getY() - 2, here.y - 38), here.z + direction.z * offset);
                    Vec3d ray = target.subtract(eye);
                    if (ray.lengthSquared() > 40 * 40 || ray.normalize().dotProduct(player.getRotationVec(1)) < .1) continue;
                    var hit = client.world.raycast(new RaycastContext(eye, target,
                            RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.ANY, player));
                    if (hit.getType() != HitResult.Type.BLOCK || hit.getSide() != Direction.UP) continue;
                    BlockPos feet = hit.getBlockPos().up();
                    double horizontal = ArenaSearch.horizontal(here, Vec3d.ofBottomCenter(feet));
                    double drop = here.y - feet.getY();
                    if (horizontal < 1 || horizontal > 3.8 || !allowed(drop, player.getHealth(), water, safe(feet))) continue;
                    double score = direction.dotProduct(away) * 2 - horizontal - Math.max(0, drop) * .05;
                    if (score > best) { best = score; landing = feet; }
                }
            }
            if (landing != null) chosen = tick;
            else {
                // This gaze gathers evidence for the next tick. It never authorizes a step.
                BlockPos feet = player.getBlockPos();
                if (Perception.isSolidSupport(client.world.getBlockState(feet.down()))) {
                    Vec3d peek = Vec3d.ofBottomCenter(feet).add(away.multiply(.24));
                    if (ArenaSearch.horizontal(here, peek) > .08)
                        motor.moveToward(peek, false, false, true, false);
                }
                motor.lookAtPoint(new Vec3d(here.x + away.x * 2.5,
                        Math.max(base.getY(), here.y - 30), here.z + away.z * 2.5), Motor.LookMode.COMBAT);
                return false;
            }
        }
        if (landing == null) return false;
        if (player.isOnGround() && Math.abs(player.getY() - landing.getY()) < .6
                && ArenaSearch.horizontal(player.getPos(), Vec3d.ofBottomCenter(landing)) < .75) return false;
        motor.moveToLanding(landing, false);
        if (water && player.getY() - landing.getY() > 2) motor.commitLaunch();
        return true;
    }

    private boolean safe(BlockPos feet) {
        var world = client.world;
        return world.isPosLoaded(feet) && Perception.isSolidSupport(world.getBlockState(feet.down()))
                && Perception.isPassable(world.getBlockState(feet))
                && Perception.isPassable(world.getBlockState(feet.up()))
                && !sight.unsafe(Vec3d.ofBottomCenter(feet));
    }
}
