package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.block.CaveVines;
import net.minecraft.block.CropBlock;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.Slot;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class FoodRecoveryTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static Task order(TaskKind kind, String target) {
        return new Task("order", kind, target, 1, null, true, "model");
    }

    @Test void aReserveLimitsBlindTripsButNotAnExposedHerdOrARealShortage() {
        assertTrue(FoodRecovery.deferSearch(3, 13, 3400, false));
        assertTrue(FoodRecovery.deferSearch(7, 20, 0, false));
        assertFalse(FoodRecovery.deferSearch(7, 20, 0, true));
        assertFalse(FoodRecovery.deferSearch(3, 13, 0, false));
        assertFalse(FoodRecovery.deferSearch(1, 13, 3400, false));
        assertFalse(FoodRecovery.deferSearch(0, 6, 3400, false));
    }

    @Test void aToolReserveDoesNotPayForTheLogsNeededByLaterOrders() {
        var wood = new Task("logs", TaskKind.GATHER_WOOD, "logs", 12, null, true, "model");
        assertFalse(TaskRunner.haveWood(wood, 1, 2));
        assertFalse(TaskRunner.haveWood(wood, 11, 4));
        assertTrue(TaskRunner.haveWood(wood, 12, 0));
        var local = new Task("reserve", TaskKind.GATHER_WOOD, "logs", 2, null, true, "local");
        assertTrue(TaskRunner.haveWood(local, 1, 4));
    }

    @Test void foodReceiptsSeparateTheCatchFromCarriedAndEatenFood() {
        var recovery = new FoodRecovery();
        Task food = order(TaskKind.GATHER_FOOD, "food");
        recovery.observe(food, 1, 0, 12);
        recovery.observe(food, 1, 2, 12);
        recovery.meal.observe(50, Items.COOKED_BEEF, item -> 1, 12, true, true);
        recovery.meal.observe(51, null, item -> 0, 20, false, true);
        recovery.observe(food, 0, 2, 20);
        String report = recovery.report(food, "search ended");
        assertTrue(report.contains("2 raw"));
        assertTrue(report.contains("ate 1"));
        assertFalse(report.contains("gained 1 ready"));
        recovery.observe(food, 0, 2, 20);
        assertEquals("new search", recovery.report(food, "new search"));
        // A pickup and consumption during a reflex can leave no net inventory delta.
        recovery.observe(food, 0, 0, 6);
        recovery.observe(food, 0, 0, 12);
        assertTrue(recovery.report(food, "search ended").contains("hunger restored +6"));
    }

    @Test void missingMealsNeverAuthorizeANewHuntOrAnotherFire() {
        var meal = new FoodRecovery.Meal();
        assertFalse(meal.canStart(false, 0, 2, true, 8));
        assertFalse(meal.canStart(true, 0, 2, true, 0));
        assertFalse(meal.canStart(true, 0, 2, false, 8));
        assertTrue(meal.canStart(true, 0, 2, true, 8));
        meal.start();
        meal.observe(1, null, i -> 2, 6, true, true);
        assertFalse(meal.canStart(true, 0, 2, true, 8));
        assertTrue(meal.describe(0, 2, true, false).get("needsProcurement").getAsBoolean());
        meal.observe(2, null, i -> 2, 20, false, true);
        assertTrue(meal.canStart(true, 0, 2, true, 8));
        var field = new Task("a", TaskKind.GATHER_FOOD, "food", 4, null, true, "field");
        assertTrue(FoodRecovery.canHunt(field, false));
        assertFalse(FoodRecovery.canHunt(field, true));
        assertFalse(FoodRecovery.canHunt(order(TaskKind.NAVIGATE, "water"), false));
        assertFalse(FoodRecovery.canHunt(new Task("b", TaskKind.GATHER_FOOD, "food", 4, null, true, "local"), false));
    }

    @Test void aCookedOrMissingServingIsNotEvidenceThatItWasEaten() {
        var meal = new FoodRecovery.Meal();
        var beef = Items.COOKED_BEEF;
        meal.observe(5, beef, i -> 2, 6, true, true);
        meal.observe(6, null, i -> 1, 6, true, true);
        assertEquals(0, meal.describe(1, 0, true, false).get("served").getAsInt());
        meal.observe(7, null, i -> 1, 14, false, true);
        meal.observe(8, null, i -> 1, 14, false, true);
        var receipt = meal.describe(1, 0, false, false);
        assertEquals(1, receipt.get("served").getAsInt());
        assertEquals(7, receipt.get("lastServedAt").getAsInt());
        assertEquals(8, receipt.get("restored").getAsInt());
        assertEquals("cooked_beef", receipt.get("item").getAsString());
        meal.observe(9, beef, i -> 1, 14, false, true);
        meal.observe(10, null, i -> 0, 20, false, false);
        meal.observe(11, null, i -> 0, 20, false, true);
        assertEquals(1, meal.describe(0, 0, false, false).get("served").getAsInt());
    }

    @Test void injuryFallsThroughRegenerationThresholdWithoutAnySightings() {
        var recovery = new FoodRecovery();
        assertFalse(FoodRecovery.needed(20, 19));
        assertTrue(FoodRecovery.needed(13, 18));
        assertTrue(FoodRecovery.needed(13, 17));
        assertFalse(recovery.meal.describe(1, 0, true, false).get("needsProcurement").getAsBoolean());
        assertTrue(SurvivalReflexes.needsFood(13, 17, false));
        assertTrue(FoodRecovery.needed(2, 6));
        assertTrue(FoodRecovery.needed(20, 12));
        assertFalse(FoodRecovery.needed(20, 17));
    }

    @Test void escapeAndMealPlansAreNotMistakenForUnrelatedChores() {
        var food = order(TaskKind.GATHER_FOOD, "food");
        assertTrue(FoodRecovery.alternative(order(TaskKind.NAVIGATE, "surface cave entrance"), food));
        assertTrue(FoodRecovery.alternative(order(TaskKind.GATHER_WOOD, "logs"), order(TaskKind.CRAFT, "jungle_boat")));
        assertTrue(FoodRecovery.alternative(order(TaskKind.HUNT_ENTITY, "minecraft:salmon"), null));
        assertTrue(FoodRecovery.alternative(order(TaskKind.SMELT, "cooked_cod"), null));
        assertTrue(FoodRecovery.alternative(order(TaskKind.CAMP, "resupply"), null));
        assertFalse(FoodRecovery.alternative(order(TaskKind.HUNT_ENTITY, "skeleton"), null));
        assertFalse(FoodRecovery.alternative(order(TaskKind.MINE_ORE, "iron"), food));
        assertFalse(FoodRecovery.alternative(order(TaskKind.FILL_WATER, "water"), food));
    }

    @Test void theCatchEndsAnUrgentSearchAndLeavesTheCookingRouteAlone() {
        var recovery = new FoodRecovery();
        Task hunt = order(TaskKind.GATHER_FOOD, "food");
        recovery.observe(hunt, 0, 0, 17);
        recovery.observe(hunt, 0, 6, 16);
        assertTrue(recovery.stocked(hunt));
        assertFalse(recovery.meal.describe(recovery.ready(), recovery.raw(), true, true)
            .get("needsProcurement").getAsBoolean());

        Task cook = order(TaskKind.SMELT, "cooked_mutton");
        Task furnace = order(TaskKind.CRAFT, "furnace");
        Task table = order(TaskKind.PLACE_BLOCK, "minecraft:crafting_table");
        assertTrue(FoodRecovery.preparing(order(TaskKind.GATHER_WOOD, "logs"), java.util.List.of()));
        assertTrue(FoodRecovery.preparing(order(TaskKind.CRAFT, "wooden_pickaxe"), java.util.List.of()));
        assertTrue(FoodRecovery.preparing(order(TaskKind.MINE_STONE, "stone"), java.util.List.of()));
        assertTrue(FoodRecovery.preparing(table, java.util.List.of()));
        assertTrue(FoodRecovery.preparing(order(TaskKind.NAVIGATE, "dry ground"), java.util.List.of(furnace)));
        assertTrue(FoodRecovery.preparing(order(TaskKind.GATHER_BLOCK, "dirt"),
            java.util.List.of(order(TaskKind.NAVIGATE, "open bank"), table, furnace, cook)));
        assertFalse(FoodRecovery.preparing(order(TaskKind.MINE_ORE, "iron"), java.util.List.of()));
    }

    @Test void anUnpaidCookingAttemptYieldsAndDoesNotImmediatelyReinstallItself() {
        var recovery = new FoodRecovery();
        Task prep = recovery.commit(order(TaskKind.SMELT, "raw_meat"), 100);
        assertFalse(recovery.committed(prep, 160));
        assertFalse(recovery.canPrepare(160));
        assertTrue(recovery.canPrepare(350));
        recovery.preparationFailed(360);
        assertFalse(recovery.canPrepare(400));
        assertTrue(recovery.preparationBlocked(400));
        assertTrue(recovery.canPrepare(600));
        recovery.preparationFailed(700);
        recovery.reset();
        assertTrue(recovery.canPrepare(701));
    }

    @Test void aSingleEmergencyLoadCannotConsumeFuelOrInputOwedToAnotherOrder() {
        var fire = new Task("a", TaskKind.SMELT, "iron_ingot", 3, null, true, "model");
        var held = new Task("b", TaskKind.USE_ITEM, "mutton", 1, null, true, "model");
        var pack = new PlayerInventory(null);
        assertEquals(0, SupplyReserve.free(Items.COAL, 1, fire, List.of(held), pack));
        assertEquals(1, SupplyReserve.free(Items.COAL, 2, held, List.of(fire), pack));
        assertEquals(0, SupplyReserve.free(Items.MUTTON, 1, fire, List.of(held), pack));
        assertEquals(1, SupplyReserve.free(Items.MUTTON, 2, held, List.of(fire), pack));
        pack.setStack(0, new ItemStack(Items.STICK, 2));
        pack.setStack(1, new ItemStack(Items.STICK, 2));
        assertEquals(0, GuiHands.singleLoadFuel(pack, (item, count) -> count - 3, stack -> 100),
            "one spare stick is still one stick when it can come from either stack");
        assertEquals(1, GuiHands.singleLoadFuel(pack, (item, count) -> count - 2, stack -> 100));
    }

    @Test void onlyTheFirstMuttonNeedsACoalClickAndAColdReopenCannotChargeAnother() {
        var slots = new SimpleInventory(4);
        var input = new Slot(slots, 0, 0, 0);
        var fuel = new Slot(slots, 1, 0, 0);
        var raw = new Slot(slots, 2, 0, 0);
        var coal = new Slot(slots, 3, 0, 0);
        var actions = new ArrayDeque<GuiHands.GuiAction>();
        raw.setStack(new ItemStack(Items.MUTTON, 2));
        coal.setStack(new ItemStack(Items.COAL, 8));
        var cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        var first = GuiHands.queueFurnaceLoad(cold, 1, raw, input, coal, fuel, 1600, GuiHands.UNLIMITED, actions);
        assertEquals(new FurnaceBatch.Load(1, 1, 0), first);
        assertEquals(1, actions.stream().filter(a -> a.slot() == fuel).count());

        actions.clear();
        raw.setStack(new ItemStack(Items.MUTTON, 1));
        coal.setStack(new ItemStack(Items.COAL, 7));
        GuiHands.Allowance reserve = (item, count) -> item == Items.COAL ? 0 : count;
        var hot = new FurnaceBatch(0, 0, 1280, 0, 0, 200);
        var second = GuiHands.queueFurnaceLoad(hot, 1, raw, input, coal, fuel, 1600, reserve, actions);
        assertEquals(new FurnaceBatch.Load(1, 0, 0), second);
        assertEquals(List.of(raw, input), actions.stream().map(GuiHands.GuiAction::slot).toList());

        actions.clear();
        var dying = new FurnaceBatch(0, 0, 190, 0, 0, 200);
        assertNull(GuiHands.queueFurnaceLoad(dying, 1, raw, input, coal, fuel, 1600, reserve, actions));
        assertNull(GuiHands.queueFurnaceLoad(cold, 1, raw, input, coal, fuel, 1600, reserve, actions));
        assertTrue(actions.isEmpty());
    }

    @Test void harvestOnlyObservedRipeProduceAndForgetSpentPlants() {
        var sight = new Perception(null, false);
        var p = new BlockPos(4, 63, 1);
        for (var b : new net.minecraft.block.Block[]{Blocks.CARROTS, Blocks.POTATOES, Blocks.BEETROOTS}) {
            var crop = (CropBlock) b;
            sight.recordObserved(p, crop.getDefaultState(), false);
            assertFalse(sight.observedForage().contains(p));
            sight.recordObserved(p, crop.withAge(crop.getMaxAge()), false);
            assertTrue(sight.observedForage().contains(p));
        }
        sight.recordObserved(p, Blocks.CAVE_VINES_PLANT.getDefaultState().with(CaveVines.BERRIES, true), false);
        assertTrue(sight.observedForage().contains(p));
        assertFalse(sight.observedBerries().contains(p));
        sight.recordObserved(p, Blocks.CAVE_VINES_PLANT.getDefaultState(), false);
        assertFalse(sight.observedForage().contains(p));
        sight.recordObserved(p, Blocks.MELON.getDefaultState(), false);
        assertTrue(sight.observedForage().contains(p));
        sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
        assertTrue(sight.observedForage().isEmpty());
    }

    @Test void closingOnADistantAppleCannotConsumeThePickupBudgetOrFollowItForever() {
        var recovery = new FoodRecovery();
        for (int tick = 0; tick < 80; tick++) assertTrue(recovery.pursueDrop(42, tick));
        assertFalse(recovery.pursueDrop(42, 150));
        assertTrue(recovery.pursueDrop(62, 150));
    }

    @Test void nearbyFloatingCatchNeedsAnOpenSurfaceWithoutClippingACliffCorner() {
        var drop = new BlockPos(1, 62, 1);
        var feet = drop.north().west().up();
        ShoreExit.Probe open = p -> p.equals(feet.down()) ? ShoreExit.Cell.SOLID
            : p.getY() == 62 ? ShoreExit.Cell.WATER : ShoreExit.Cell.OPEN;
        var from = Vec3d.ofBottomCenter(feet);
        var item = Vec3d.ofCenter(drop);
        assertTrue(FoodRecovery.floatingReach(from, item, drop, open));
        assertFalse(FoodRecovery.floatingReach(from, item, drop, p -> p.equals(drop.up()) ? ShoreExit.Cell.BLOCKED : open.at(p)));
        assertFalse(FoodRecovery.floatingReach(from, item, drop, p -> p.equals(drop.north().up()) ? ShoreExit.Cell.SOLID : open.at(p)));
        assertFalse(FoodRecovery.floatingReach(from, item.add(4, 0, 0), drop.east(4), open));
    }
}
