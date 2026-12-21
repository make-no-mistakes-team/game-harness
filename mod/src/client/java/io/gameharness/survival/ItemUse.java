package io.gameharness.survival;

import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;

/** Pre-click evidence for a single accepted use. The last item may be gone by the next tick. */
record ItemUse(Item item, int count, int damage, int food, Item exchangedFor, int exchangeCount,
               BlockPos cell, int tick) {
    boolean confirmed(int carried, int currentDamage, int hunger, int received) {
        if (food >= 0) return carried < count && hunger > food;
        if (exchangedFor != null) return carried < count && received > exchangeCount;
        return carried < count || currentDamage > damage;
    }

    static boolean canEat(ItemStack stack, float health, int hunger, boolean canCook, boolean hasSafeFood) {
        return canEat(stack, health, hunger, canCook, hasSafeFood, false);
    }

    static boolean canEat(ItemStack stack, float health, int hunger, boolean canCook, boolean hasSafeFood,
                          boolean hungerEffect) {
        if (hunger >= 20) return false;
        if (stack.isOf(Items.ROTTEN_FLESH)) {
            if (hasSafeFood || hunger >= 18) return false;
            if (hunger <= 4) return true;
            if (canCook) return false;
            // Four food points can restore regeneration even under Hunger.
            // Avoid refreshing it for a marginal top-up, but let a critically
            // injured player take consecutive bites to reach 18.
            return health <= 7 || health < 12 && (!hungerEffect || hunger + 4 >= 18)
                || hunger <= 5 && !hungerEffect;
        }
        // At the sprint threshold take a safe raw bite if cooking has stalled. Chicken and
        // rotten flesh can inflict Hunger and still require a genuine emergency.
        boolean raw = !hasSafeFood && (SurvivalReflexes.shouldAllowEmergencyRawFood(health, hunger, canCook)
            || (hunger <= 6 || health < 12 && hunger < 18) && !canCook && !risky(stack));
        return Motor.foodScore(stack, raw) > 0;
    }

    static boolean risky(ItemStack stack) {
        return stack.isOf(Items.CHICKEN) || stack.isOf(Items.ROTTEN_FLESH);
    }

    static boolean validBucketTarget(Item item, BlockState observed) {
        if (observed == null) return false;
        if (item == Items.BUCKET) {
            return (observed.isOf(Blocks.WATER) || observed.isOf(Blocks.LAVA)) && observed.getFluidState().isStill();
        }
        // Pour against a rim or into open space, not into a stream or a source.
        return observed.getFluidState().isEmpty();
    }
}
