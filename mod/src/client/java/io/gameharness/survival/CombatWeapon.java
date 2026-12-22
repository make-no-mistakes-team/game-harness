package io.gameharness.survival;

import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.AxeItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.SwordItem;
import net.minecraft.util.math.Box;

/** The crosshair identifies the primary hit, not the victims of a sword
 * sweep. Resolve the weapon before checking cooldown or issuing a swing. */
final class CombatWeapon {
    static boolean sweepRisk(Box target, Box other, double squaredDistance) {
        return squaredDistance < 9 && target.expand(1, .25, 1).intersects(other);
    }

    static boolean bystander(ClientPlayerEntity player, LivingEntity target, Perception sight,
                             boolean singleTarget) {
        for (var other : sight.visibleLiving()) {
            if (other == target || !other.isAlive() || other.isSpectator()) continue;
            if (sweepRisk(target.getBoundingBox(), other.getBoundingBox(), player.squaredDistanceTo(other))
                    && (singleTarget || !sight.visibleHostiles().contains(other))) return true;
        }
        return false;
    }

    static int singleTargetSlot(Inventory inventory) {
        return challengeSlot(inventory, true, true);
    }

    /** A calm Enderman is optional. Do not start a fight with a pick or
     * a nearly broken axe simply because the sword cannot sweep safely. */
    static int challengeSlot(Inventory inventory, boolean bystander, boolean angry) {
        int slot = -1;
        double score = 1;
        for (int i = 0; i < Math.min(9, inventory.size()); i++) {
            var stack = inventory.getStack(i);
            if (bystander && stack.getItem() instanceof SwordItem) continue;
            double value = Motor.weaponScore(stack);
            if (!angry && (value < 7 || !durable(stack))) continue;
            if (value > score) {
                score = value;
                slot = i;
            }
        }
        return slot;
    }

    static boolean durable(ItemStack stack) {
        return stack.getMaxDamage() - stack.getDamage() >= (stack.getItem() instanceof AxeItem ? 14 : 10);
    }
}
