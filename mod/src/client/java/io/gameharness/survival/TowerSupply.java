package io.gameharness.survival;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Replace spent building blocks from a shallow, visible seam. Never dig under the player. */
final class TowerSupply {
    private final MinecraftClient client;
    private final Motor motor;
    private final DragonSight sight;
    private BlockPos cut, lastCut;
    private Direction heading;
    private int level, lastTick = -100, started, retryAt, before, missed;
    private boolean collecting;
    private int mined;

    int mined() { return mined; }

    TowerSupply(MinecraftClient client, Motor motor, DragonSight sight) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
    }

    static boolean material(ItemStack stack) {
        return stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.END_STONE);
    }

    static boolean support(BlockState block) {
        return block.isOf(Blocks.COBBLESTONE) || block.isOf(Blocks.END_STONE);
    }

    static int stock(PlayerInventory inventory) {
        return inventory.count(Items.COBBLESTONE) + inventory.count(Items.END_STONE);
    }

    static int hotbar(PlayerInventory inventory) {
        for (int i = 0; i < 9; i++) if (material(inventory.getStack(i))) return i;
        return -1;
    }

    static boolean needsStone(int blocks, boolean gathering) {
        return blocks < (gathering ? 40 : 20);
    }

    static boolean adjacent(BlockPos feet, BlockPos block, int layer) {
        return block.getY() == layer && feet.getY() >= layer && feet.getY() <= layer + 1
                && Math.abs(feet.getX() - block.getX()) + Math.abs(feet.getZ() - block.getZ()) == 1;
    }

    private boolean pause(int tick) {
        cut = null;
        retryAt = tick + 80;
        return false;
    }

    boolean gather(int tick) {
        var player = client.player;
        var world = client.world;
        boolean continuing = lastTick == tick - 1;
        int blocks = stock(player.getInventory());
        if (tick < retryAt || !needsStone(blocks, continuing) || player.getHealth() < 12
                || player.isUsingItem() || player.isTouchingWater() || sight.danger() != null
                || motor.findHotbarItem(Items.WATER_BUCKET) < 0
                || motor.findHotbarItem(Items.IRON_PICKAXE) < 0 && motor.findHotbarItem(Items.DIAMOND_PICKAXE) < 0)
            return false;
        BlockPos feet = player.getBlockPos();
        if (!continuing) {
            if (!player.isOnGround() || !world.getBlockState(feet.down()).isOf(Blocks.END_STONE)) return false;
            cut = null;
            started = tick;
            // After a short interruption resume the same layer rather than carving a staircase.
            level = lastCut != null && feet.getY() == lastCut.getY() && feet.getSquaredDistance(lastCut) <= 4
                    ? lastCut.getY() : feet.getY() - 1;
            heading = player.getHorizontalFacing();
            missed = 0;
        }
        lastTick = tick;
        if (cut == null) {
            if (!player.isOnGround()) return pause(tick);
            for (Direction side : new Direction[]{heading, heading.rotateYClockwise(), heading.rotateYCounterclockwise()}) {
                BlockPos candidate = feet.offset(side).withY(level);
                if (!adjacent(feet, candidate, level) || sight.unsafe(Vec3d.ofBottomCenter(candidate))) continue;
                Vec3d eye = player.getEyePos();
                Vec3d ray = Vec3d.ofCenter(candidate).subtract(eye);
                if (ray.normalize().dotProduct(player.getRotationVec(1)) < .15) continue;
                var hit = world.raycast(new RaycastContext(eye, eye.add(ray), RaycastContext.ShapeType.COLLIDER,
                        RaycastContext.FluidHandling.ANY, player));
                if (hit.getType() != HitResult.Type.BLOCK || !candidate.equals(hit.getBlockPos())
                        || !world.getBlockState(candidate).isOf(Blocks.END_STONE)
                        || !world.getBlockState(candidate.up()).isAir() || !world.getBlockState(candidate.up(2)).isAir())
                    continue;
                cut = candidate;
                heading = side;
                started = tick;
                before = blocks;
                collecting = false;
                break;
            }
            if (cut == null) {
                if (tick - started > 12) return pause(tick);
                // The player may have been looking high up at the crystal.
                motor.lookAtPoint(Vec3d.ofCenter(feet.offset(heading).withY(level)), Motor.LookMode.NORMAL);
                return true;
            }
        }
        Vec3d step = Vec3d.ofBottomCenter(cut);
        if (tick - started > 65 || sight.unsafe(step)) return pause(tick);
        if (!collecting && world.getBlockState(cut).isAir()) {
            if (motor.lastBrokenTick() < started || !cut.equals(motor.lastBrokenBlock())) return pause(tick);
            collecting = true;
            lastCut = cut;
            mined++;
        }
        if (!collecting) {
            if (!player.isOnGround() || !adjacent(feet, cut, level) || !world.getBlockState(cut).isOf(Blocks.END_STONE)
                    || player.getBoundingBox().intersects(new Box(cut))) return pause(tick);
            motor.mineBlock(cut, false, false);
        } else {
            if (!world.getBlockState(cut).isAir() || !Perception.isSolidSupport(world.getBlockState(cut.down()))
                    || !world.getBlockState(cut.up()).isAir()) return pause(tick);
            if (feet.equals(cut) && player.isOnGround() && ArenaSearch.horizontal(player.getPos(), step) < .32) {
                if (blocks > before) missed = 0;
                else if (++missed >= 3) return pause(tick);
                cut = null;
                started = tick;
            } else motor.moveToLanding(cut, false);
        }
        return true;
    }
}
