package io.gameharness.survival;

import com.google.gson.JsonObject;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.EnchantmentEffectComponentTypes;
import net.minecraft.component.type.AttributeModifiersComponent;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ArmorItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.equipment.ArmorMaterial;
import net.minecraft.item.equipment.ArmorMaterials;
import net.minecraft.item.equipment.EquipmentType;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.world.World;

/** Chooses upgrades from the player's own gear; only GuiHands moves stacks. */
final class ArmorKit {
    private record Piece(EquipmentType type, int cost) {
        EquipmentSlot slot() { return type.getEquipmentSlot(); }
        int index() { return slot().getOffsetEntitySlotId(PlayerInventory.MAIN_SIZE); }
    }

    // Cheapest first for equal gains and for the next attainable smelting target.
    private static final Piece[] PIECES = {
        new Piece(EquipmentType.BOOTS, 4), new Piece(EquipmentType.HELMET, 5),
        new Piece(EquipmentType.LEGGINGS, 7), new Piece(EquipmentType.CHESTPLATE, 8)
    };

    record Swap(int sourceIndex, int armorIndex) {}
    enum Purpose { UPGRADE, NETHER_UPGRADE, BARTER }
    record Plan(String nextCraft, String nextIron, int ironReserve, int ironTarget, int ironNeeded) {}

    private ArmorKit() {}

    static boolean wearing(Inventory inv, Item item) {
        if (!(item instanceof ArmorItem)) return false;
        EquipmentSlot slot = wearableSlot(item.getDefaultStack());
        return slot != null && inv.getStack(slot.getOffsetEntitySlotId(PlayerInventory.MAIN_SIZE)).isOf(item);
    }

    static boolean tryEquip(ClientPlayerEntity player, GuiHands gui) {
        if (player.isCreative() || player.isSpectator() || player.hurtTime > 0 || player.hasVehicle()
                || player.isOnFire() || player.isInLava() || player.currentScreenHandler != player.playerScreenHandler
                || !player.playerScreenHandler.getCursorStack().isEmpty()) return false;
        Swap swap = bestSwap(player);
        return swap != null && gui.startEquipArmor(swap.sourceIndex(), swap.armorIndex());
    }

    static Swap bestSwap(Inventory inv) {
        return bestSwap(inv, Purpose.UPGRADE);
    }

    static Swap bestSwap(ClientPlayerEntity player) {
        return bestSwap(player.getInventory(), player.getWorld().getRegistryKey() == World.NETHER
            ? Purpose.NETHER_UPGRADE : Purpose.UPGRADE);
    }

    // Ordinary upgrades in the Nether must leave at least one piece of
    // protection in place. Only a barter order authorizes a downgrade.
    static Swap bestSwap(Inventory inv, Purpose purpose) {
        boolean barter = purpose == Purpose.BARTER;
        int protection = 0;
        if (purpose != Purpose.UPGRADE) {
            for (Piece piece : PIECES) {
                if (inv.getStack(piece.index()).isIn(ItemTags.PIGLIN_SAFE_ARMOR)) protection++;
            }
        }
        if (barter && protection > 0) return null;
        Swap best = null;
        double bestGain = Double.NEGATIVE_INFINITY, bestLife = 0;
        for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) {
            ItemStack candidate = inv.getStack(i);
            EquipmentSlot slot = wearableSlot(candidate);
            if (slot == null) continue;
            int dest = slot.getOffsetEntitySlotId(PlayerInventory.MAIN_SIZE);
            ItemStack worn = inv.getStack(dest);
            if ((barter || protection == 1 && worn.isIn(ItemTags.PIGLIN_SAFE_ARMOR))
                    && !candidate.isIn(ItemTags.PIGLIN_SAFE_ARMOR)) continue;
            double gain = rating(candidate, slot) - wornRating(worn, slot);
            double life = remaining(candidate);
            if (!Double.isFinite(gain) || !barter && (gain < 0 || !worn.isEmpty() && life <= 0.1)) continue;
            // No shuffling two equivalent pieces unless the worn one is about to break.
            if (!barter && gain == 0 && (remaining(worn) > 0.1 || life < 0.5)) continue;
            if (gain > bestGain || (gain == bestGain && life > bestLife)) {
                best = new Swap(i, dest);
                bestGain = gain;
                bestLife = life;
            }
        }
        return best;
    }

    private static double remaining(ItemStack stack) {
        return stack.isDamageable() ? 1.0 - (double) stack.getDamage() / stack.getMaxDamage() : 1;
    }

    private static EquipmentSlot wearableSlot(ItemStack stack) {
        if (!(stack.getItem() instanceof ArmorItem) || stack.getCount() != 1) return null;
        var equipment = stack.get(DataComponentTypes.EQUIPPABLE);
        if (equipment == null || equipment.slot().getType() != EquipmentSlot.Type.HUMANOID_ARMOR
                || !equipment.allows(EntityType.PLAYER)
                || EnchantmentHelper.hasAnyEnchantmentsWith(stack, EnchantmentEffectComponentTypes.PREVENT_ARMOR_CHANGE)) {
            return null;
        }
        return equipment.slot();
    }

    private static double wornRating(ItemStack worn, EquipmentSlot slot) {
        if (worn.isEmpty()) return 0;
        // Never displace special equipment (elytra, pumpkins) or try to remove bound armor.
        return wearableSlot(worn) == slot ? rating(worn, slot) : Double.POSITIVE_INFINITY;
    }

    /** Local preference, not the damage formula. Protection counts; toughness breaks close ties. */
    private static double rating(ItemStack stack, EquipmentSlot slot) {
        double score = 0;
        var attributes = stack.getOrDefault(DataComponentTypes.ATTRIBUTE_MODIFIERS, AttributeModifiersComponent.DEFAULT);
        for (var entry : attributes.modifiers()) {
            if (!entry.slot().matches(slot)) continue;
            double value = entry.modifier().value();
            if (entry.attribute().equals(EntityAttributes.ARMOR)) score += value;
            else if (entry.attribute().equals(EntityAttributes.ARMOR_TOUGHNESS)) score += value * 0.1;
            else if (entry.attribute().equals(EntityAttributes.KNOCKBACK_RESISTANCE)) score += value;
        }
        if (stack.hasEnchantments()) {
            var enchantments = stack.getEnchantments();
            for (var enchantment : enchantments.getEnchantments()) {
                if (enchantment.matchesKey(Enchantments.PROTECTION)) score += enchantments.getLevel(enchantment);
            }
        }
        return score;
    }

    static Plan plan(Inventory inv) {
        double[] covered = new double[PIECES.length];
        for (Piece piece : PIECES) {
            covered[piece.slot().getEntitySlotId()] = wornRating(inv.getStack(piece.index()), piece.slot());
        }
        int ingots = 0, raw = 0, leather = 0;
        boolean pick = false, bucket = false, shield = false, igniter = false;
        for (int i = 0; i <= PlayerInventory.OFF_HAND_SLOT; i++) {
            if (i >= PlayerInventory.MAIN_SIZE && i != PlayerInventory.OFF_HAND_SLOT) continue;
            ItemStack stack = inv.getStack(i);
            if (stack.isEmpty()) continue;
            pick |= stack.isOf(Items.IRON_PICKAXE) || stack.isOf(Items.DIAMOND_PICKAXE) || stack.isOf(Items.NETHERITE_PICKAXE);
            bucket |= stack.isOf(Items.BUCKET) || stack.isOf(Items.WATER_BUCKET) || stack.isOf(Items.LAVA_BUCKET);
            shield |= stack.isOf(Items.SHIELD);
            igniter |= stack.isOf(Items.FLINT_AND_STEEL);
            // Offhand gear counts as owned, but cannot supply a crafting-grid click.
            if (i == PlayerInventory.OFF_HAND_SLOT) continue;
            if (stack.isOf(Items.IRON_INGOT)) ingots += stack.getCount();
            else if (stack.isOf(Items.RAW_IRON)) raw += stack.getCount();
            else if (stack.isOf(Items.LEATHER)) leather += stack.getCount();
            else {
                EquipmentSlot slot = wearableSlot(stack);
                if (slot == null) continue;
                int index = slot.getEntitySlotId();
                covered[index] = Math.max(covered[index], rating(stack, slot));
            }
        }
        int reserve = (pick ? 0 : 3) + (bucket ? 0 : 3) + (shield ? 0 : 1) + (igniter ? 0 : 1);
        int available = ingots - reserve;
        Piece now = upgrade(covered, ArmorMaterials.IRON, available);
        Piece smelt = raw > 0 ? upgrade(covered, ArmorMaterials.IRON, available + raw) : now;
        Piece next = smelt;
        if (next == null) {
            for (Piece piece : PIECES) {
                if (gain(covered, ArmorMaterials.IRON, piece) > 0) {
                    next = piece;
                    break;
                }
            }
        }
        int target = next == null ? 0 : reserve + next.cost();
        String craft = now == null ? null : "iron_" + now.type().getName();
        if (now == null && smelt == null && leather >= 4) {
            Piece hide = upgrade(covered, ArmorMaterials.LEATHER, leather);
            if (hide != null) craft = "leather_" + hide.type().getName();
        }
        return new Plan(craft, next == null ? null : "iron_" + next.type().getName(),
            reserve, target, Math.max(0, target - ingots));
    }

    private static double gain(double[] covered, ArmorMaterial material, Piece piece) {
        return material.defense().get(piece.type()) - covered[piece.slot().getEntitySlotId()];
    }

    private static Piece upgrade(double[] covered, ArmorMaterial material, int budget) {
        Piece best = null;
        double bestGain = 0;
        for (Piece piece : PIECES) {
            if (piece.cost() > budget) break;
            double gain = gain(covered, material, piece);
            if (gain > bestGain) {
                best = piece;
                bestGain = gain;
            }
        }
        return best;
    }

    static JsonObject describe(ClientPlayerEntity player) {
        var inv = player.getInventory();
        Plan plan = plan(inv);
        JsonObject armor = new JsonObject();
        JsonObject worn = new JsonObject();
        for (Piece piece : PIECES) {
            ItemStack item = inv.getStack(piece.index());
            worn.addProperty(piece.slot().getName(), item.isEmpty() ? null : Registries.ITEM.getId(item.getItem()).getPath());
        }
        armor.add("worn", worn);
        armor.addProperty("protection", player.getArmor());
        Swap swap = bestSwap(player);
        String upgrade = swap != null ? Registries.ITEM.getId(inv.getStack(swap.sourceIndex()).getItem()).getPath()
            : plan.nextCraft() != null ? plan.nextCraft() : plan.nextIron();
        armor.addProperty("nextUpgrade", upgrade);
        armor.addProperty("nextCraft", plan.nextCraft());
        armor.addProperty("ironReserve", plan.ironReserve());
        armor.addProperty("ironTarget", plan.ironTarget());
        armor.addProperty("ironNeeded", plan.ironNeeded());
        return armor;
    }
}
