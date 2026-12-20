package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class ClutchHandoffTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final SimpleInventory hotbar = new SimpleInventory(9);
    private final List<String> events = new ArrayList<>();
    private boolean drawing;
    private boolean menu;
    private int selected = 2;

    private boolean lastTick(boolean canClose) {
        hotbar.setStack(2, new ItemStack(Items.BOW));
        hotbar.setStack(6, new ItemStack(Items.WATER_BUCKET));
        if (!SurvivalReflexes.prepareClutch(() -> hotbar.getStack(6).isOf(Items.WATER_BUCKET),
            () -> {
                if (!drawing) return;
                selected = RangedSkill.cancellationSlot(hotbar, selected);
                assertNotEquals(2, selected);
                events.add("cancel draw");
                drawing = false;
            },
            () -> {
                if (!menu) return true;
                events.add("close");
                if (canClose) menu = false;
                return !menu;
            },
            () -> !drawing && !menu)) return false;
        selected = 6;
        events.add("use bucket");
        return true;
    }

    @Test void drawAndMenuAreReleasedBeforeTheLastPlacementWindow() {
        drawing = true;
        menu = true;
        assertTrue(lastTick(true));
        assertEquals(List.of("cancel draw", "close", "use bucket"), events);
    }

    @Test void anUnclosedMenuDefersTheBucketEvenOnTheLastTick() {
        menu = true;
        assertFalse(lastTick(false));
        assertEquals(List.of("close"), events);
    }

    @Test void changingWorldOrLosingWaterDuringCleanupInvalidatesTheAttempt() {
        boolean[] current = {true};
        assertFalse(SurvivalReflexes.prepareClutch(() -> current[0], () -> current[0] = false,
            () -> fail("do not close a replacement menu"), () -> fail("changed world")));
        current[0] = true;
        assertFalse(SurvivalReflexes.prepareClutch(() -> current[0], () -> {}, () -> {
            current[0] = false;
            return true;
        }, () -> fail("water moved while returning cursor items")));
        assertFalse(SurvivalReflexes.prepareClutch(() -> true, () -> {}, () -> true, () -> false),
            "a close request does not prove that the hand or menu is clear");
    }
}
