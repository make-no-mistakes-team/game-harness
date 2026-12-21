package io.gameharness.survival;

import java.util.Set;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DragonRecoveryTest {
    @BeforeAll static void bootstrapItems() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    private SimpleInventory kit() {
        var inv = new SimpleInventory(41);
        inv.setStack(0, new ItemStack(Items.IRON_SWORD));
        inv.setStack(1, new ItemStack(Items.IRON_PICKAXE));
        inv.setStack(2, new ItemStack(Items.WATER_BUCKET));
        inv.setStack(3, new ItemStack(Items.COOKED_BEEF, 16));
        inv.setStack(4, new ItemStack(Items.COBBLESTONE, 48));
        inv.setStack(5, new ItemStack(Items.BOW));
        inv.setStack(9, new ItemStack(Items.ARROW, 32));
        inv.setStack(36, new ItemStack(Items.IRON_BOOTS));
        inv.setStack(37, new ItemStack(Items.IRON_LEGGINGS));
        inv.setStack(38, new ItemStack(Items.IRON_CHESTPLATE));
        inv.setStack(39, new ItemStack(Items.IRON_HELMET));
        return inv;
    }

    @Test void recoveryRequiresTheKnownEquipmentAndUsableHotbar() {
        var original = kit();
        var expected = DragonRecovery.supplies(original);
        assertTrue(DragonRecovery.ready(original, expected));
        var partial = new SimpleInventory(41);
        partial.setStack(0, new ItemStack(Items.COBBLESTONE, 64));
        partial.setStack(1, new ItemStack(Items.ARROW, 64));
        assertFalse(DragonRecovery.ready(partial, expected));

        original.setStack(12, original.getStack(2));
        original.setStack(2, ItemStack.EMPTY);
        assertFalse(DragonRecovery.ready(original, expected), "A recovered water bucket must be usable from the hotbar");
        original.setStack(2, original.getStack(12));
        original.setStack(12, ItemStack.EMPTY);
        assertTrue(DragonRecovery.ready(original, expected));
    }

    @Test void armorInTheBackpackDoesNotFinishRecovery() {
        var recovered = kit();
        var expected = DragonRecovery.supplies(recovered);
        recovered.setStack(13, recovered.getStack(38));
        recovered.setStack(38, ItemStack.EMPTY);
        assertFalse(DragonRecovery.ready(recovered, expected));
        assertNotNull(ArmorKit.bestSwap(recovered));
        recovered.setStack(38, recovered.getStack(13));
        recovered.setStack(13, ItemStack.EMPTY);
        assertTrue(DragonRecovery.ready(recovered, expected));
    }

    @Test void aMeleeOnlyKitDoesNotInventARequirementForBowOrArrows() {
        var melee = kit();
        melee.setStack(5, ItemStack.EMPTY);
        melee.setStack(9, ItemStack.EMPTY);
        var expected = DragonRecovery.supplies(melee);
        assertFalse(expected.contains(DragonRecovery.Supply.RANGED));
        assertFalse(expected.contains(DragonRecovery.Supply.AMMO));
        assertTrue(DragonRecovery.ready(melee, expected));
        assertFalse(DragonRecovery.ready(melee, Set.of()));
    }

    @Test void fewerConsumablesCanStillSupportTheRecoveredFight() {
        var recovered = kit();
        var expected = DragonRecovery.supplies(recovered);
        recovered.setStack(3, new ItemStack(Items.COOKED_BEEF));
        recovered.setStack(4, new ItemStack(Items.COBBLESTONE, 4));
        recovered.setStack(9, new ItemStack(Items.ARROW));
        assertTrue(DragonRecovery.ready(recovered, expected));
        recovered.setStack(9, ItemStack.EMPTY);
        assertFalse(DragonRecovery.ready(recovered, expected));
    }

    @Test void theOriginalDropClockDoesNotResetWhenRecoveryIsInterrupted() {
        int firstDeath = 400;
        assertFalse(DragonRecovery.expired(firstDeath, firstDeath + 5900));
        assertTrue(DragonRecovery.expired(firstDeath, firstDeath + 6000));
        assertTrue(DragonRecovery.expired(firstDeath, firstDeath + 6200));
        assertTrue(DragonRecovery.expired(firstDeath, firstDeath - 1));
    }
}
