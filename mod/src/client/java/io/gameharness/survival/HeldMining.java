package io.gameharness.survival;

import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.EntityPose;
import net.minecraft.item.ItemStack;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Capture the actual contact, including a deliberately selected mask, before deferring to vanilla. */
record HeldMining(int tick, ClientWorld world, ClientPlayerEntity player, BlockPos target, BlockState block,
                  Vec3d stance, EntityPose pose, boolean grounded, Support floor, int slot,
                  ItemStack hand, Purpose purpose, BooleanSupplier guard) {
    enum Purpose { ORDINARY, ROUTE, UNBURY, CONTAINED, HARVEST, PUT_OUT_FIRE }

    // A speculative stone cut can reveal ore after the path was priced.
    // Never let an unsuitable tool turn that discovery into an empty block.
    static boolean needsHarvest(BlockState state) {
        return state.isIn(BlockTags.DIAMOND_ORES) || state.isIn(BlockTags.EMERALD_ORES)
            || state.isIn(BlockTags.GOLD_ORES) || state.isIn(BlockTags.IRON_ORES)
            || state.isIn(BlockTags.REDSTONE_ORES) || state.isIn(BlockTags.COPPER_ORES)
            || state.isIn(BlockTags.LAPIS_ORES) || state.isIn(BlockTags.COAL_ORES)
            || state.isOf(Blocks.NETHER_QUARTZ_ORE) || state.isOf(Blocks.ANCIENT_DEBRIS)
            || state.isOf(Blocks.OBSIDIAN) || state.isOf(Blocks.CRYING_OBSIDIAN);
    }

    static boolean permits(BlockState state, ItemStack tool, Purpose purpose, BlockPos feet, BlockPos contact) {
        return !needsHarvest(state) || tool.isSuitableFor(state)
            || purpose == Purpose.UNBURY && (contact.equals(feet) || contact.equals(feet.up()));
    }

    record Support(BlockPos pos, BlockState state) {
        static Support under(ClientWorld world, ClientPlayerEntity player) {
            // On a lip the actual supporting block may be behind the player's center.
            BlockPos pos = player.supportingBlockPos.orElseGet(() -> player.getBlockPos().down());
            return new Support(pos.toImmutable(), world.getBlockState(pos));
        }
    }

    HeldMining {
        target = target.toImmutable();
        hand = hand.copy();
    }

    static HeldMining arm(int tick, ClientWorld world, ClientPlayerEntity player, BlockPos pos,
                          BlockState block, Purpose purpose, BooleanSupplier guard) {
        return new HeldMining(tick, world, player, pos, block, player.getPos(), player.getPose(),
            player.isOnGround(), Support.under(world, player),
            player.getInventory().selectedSlot, player.getMainHandStack(), purpose, guard);
    }

    boolean matches(int decision, Object visit, Object actor, BlockPos pos, BlockState state) {
        return tick == decision && world == visit && player == actor && target.equals(pos) && block == state;
    }

    boolean ready(HitResult crosshair, HitResult fresh, Vec3d eye, double reach,
                  Vec3d position, EntityPose currentPose, boolean onGround, Support support,
                  int selected, ItemStack tool) {
        return hits(crosshair, eye, reach) && hits(fresh, eye, reach)
            && stance.equals(position) && pose == currentPose && grounded == onGround && floor.equals(support)
            && slot == selected && ItemStack.areEqual(hand, tool)
            && permits(block, tool, purpose, BlockPos.ofFloored(position), target);
    }

    boolean safeCut(LavaBreach.Sight sight, boolean ultrawarm, boolean wet, boolean burning) {
        BlockPos feet = BlockPos.ofFloored(stance);
        if (purpose == Purpose.PUT_OUT_FIRE)
            return FireContact.flame(block) && sight.apply(target) == block && !target.equals(floor.pos());
        if (burning && (purpose != Purpose.UNBURY || !target.equals(feet) && !target.equals(feet.up()))) return false;
        return LavaBreach.threat(feet, sight, ultrawarm) == null
            && !LavaBreach.exposes(feet, target, floor.pos(), sight, purpose == Purpose.ROUTE && !wet,
                purpose == Purpose.CONTAINED);
    }

    private boolean hits(HitResult result, Vec3d eye, double reach) {
        return result instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
            && target.equals(hit.getBlockPos()) && eye.squaredDistanceTo(hit.getPos()) <= reach * reach;
    }

    /** One decision can feed at most one vanilla input sample. Even an invalid
     * sample spends the decision. A new tick must explicitly renew the hold. */
    static final class Binding {
        private HeldMining armed;
        private HeldMining consumed;
        private boolean owned;

        void beginTick(int tick) {
            owned = false;
            armed = null;
            if (consumed != null && consumed.tick != tick - 1) consumed = null;
        }

        void release() {
            owned = false;
            armed = consumed = null;
        }

        void request(HeldMining cut) {
            owned = true;
            armed = cut;
        }

        boolean owned() { return owned; }
        HeldMining armed() { return armed; }
        HeldMining consumed() { return consumed; }

        boolean consume(boolean pressed, Predicate<HeldMining> valid) {
            if (!owned) return pressed;
            HeldMining cut = armed;
            armed = consumed = null;
            if (!pressed || cut == null || !valid.test(cut) || !cut.guard.getAsBoolean()) return false;
            consumed = cut;
            return true;
        }

        boolean confirm(int tick, Object visit, Object actor, BlockPos pos, BlockState state) {
            if (consumed == null || !consumed.matches(tick, visit, actor, pos, state)) return false;
            consumed = null;
            return true;
        }
    }
}
