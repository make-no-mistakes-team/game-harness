package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.block.CaveVines;
import net.minecraft.block.CropBlock;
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

    @Test void moderateHungerAtADeepBankAllowsOneApproachBeforeABlindClimb() {
        var meals = new FoodRecovery();
        var feet = new BlockPos(-28, -50, 33);
        int cost = WaterSearch.ascentCost(feet.getY(), 0, true);
        assertTrue(meals.shouldSearch(100, 14, 17, 0, 0, false));
        assertTrue(meals.deferClimb(feet, 100, 14, 17, cost, false, true));
        assertFalse(meals.deferClimb(feet, 110, 14, 17, cost, true, true));
        assertFalse(meals.deferClimb(feet, 120, 10, 17, cost, false, true));
        assertFalse(meals.deferClimb(feet, 130, 14, 10, cost, false, true));
        assertFalse(meals.deferClimb(feet, 140, 14, 17, cost, false, false));
        assertFalse(meals.deferClimb(feet, 150, 14, 17, 60, false, true));
        assertTrue(meals.deferClimb(feet.south(9), 699, 14, 17, cost, false, true));
        assertFalse(meals.deferClimb(feet.west(10), 700, 14, 17, cost, false, true));
        meals.reset();
        assertTrue(meals.deferClimb(feet, 701, 14, 17, cost, false, true));
    }

    @Test void injuryFallsThroughRegenerationThresholdWithoutAnySightings() {
        var recovery = new FoodRecovery();
        assertFalse(recovery.shouldSearch(3984, 20, 19, 0, 0, false));
        assertTrue(recovery.shouldSearch(4550, 13, 18, 0, 0, false));
        assertTrue(recovery.shouldSearch(4601, 13, 17, 0, 0, false));
        assertFalse(recovery.shouldSearch(4601, 13, 17, 1, 0, false));
        assertTrue(SurvivalReflexes.needsFood(13, 17, false));
        assertTrue(recovery.shouldSearch(13480, 2, 6, 0, 0, false));
        assertTrue(recovery.shouldSearch(13480, 20, 12, 0, 0, false));
        assertFalse(recovery.shouldSearch(13480, 20, 17, 0, 0, false));
    }

    @Test void newWorkDoesNotExtendProtectionAndAFailedSearchYieldsUnlessThereIsFreshEvidence() {
        var recovery = new FoodRecovery();
        Task search = recovery.commit(order(TaskKind.GATHER_FOOD, "food"), 500);
        assertTrue(recovery.committed(search, 600));
        assertFalse(recovery.committed(order(TaskKind.MINE_ORE, "iron"), 600));
        assertFalse(recovery.committed(search, 1100));
        recovery.exhausted(1100);
        assertFalse(recovery.shouldSearch(1101, 2, 6, 0, 0, false));
        assertTrue(recovery.shouldSearch(1101, 2, 6, 0, 0, true));
        assertTrue(recovery.shouldSearch(1350, 2, 6, 0, 0, false));
        recovery.reset();
        assertTrue(recovery.shouldSearch(1, 2, 6, 0, 0, false));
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
        Task hunt = recovery.commit(order(TaskKind.GATHER_FOOD, "food"), 100);
        recovery.observe(hunt, 0, 0, 17);
        recovery.observe(hunt, 0, 6, 16);
        assertTrue(recovery.stocked(hunt));
        assertFalse(recovery.shouldSearch(800, 15, 6, recovery.ready(), recovery.raw(), true));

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

    @Test void oneCookedMealInReserveAfterEatingDoesNotTriggerAnotherFurnaceStop() {
        assertTrue(FoodRecovery.hasRecoveryMeal(20, 18, 1));
        assertFalse(FoodRecovery.hasRecoveryMeal(20, 18, 0));
        assertFalse(FoodRecovery.hasRecoveryMeal(17, 15, 1), "stock up before descending hurt");
        assertTrue(FoodRecovery.hasRecoveryMeal(17, 15, 3));
        assertTrue(FoodRecovery.hasRecoveryMeal(12, 9, 1), "eat first in an emergency");
        assertFalse(FoodRecovery.hasRecoveryMeal(12, 9, 0));
    }

    @Test void cookingMustHaveFuelLeftAfterMakingTheTable() {
        assertEquals(FoodRecovery.Preparation.FUEL, FoodRecovery.prepare(false, true, false, 0, 1, 1, true));
        assertEquals(FoodRecovery.Preparation.COOK, FoodRecovery.prepare(false, true, false, 0, 2, 3, true));
        assertEquals(FoodRecovery.Preparation.COOK, FoodRecovery.prepare(true, false, false, 0, 0, 1, false));
        assertEquals(FoodRecovery.Preparation.NONE, FoodRecovery.prepare(false, false, true, 0, 0, 1, true));
        assertEquals(FoodRecovery.Preparation.NONE, FoodRecovery.prepare(true, false, true, 0, 0, 0, false));
    }

    @Test void firstBiteComesBeforeAnIndependentSecondBatch() {
        Task food = new Task("food", TaskKind.GATHER_FOOD, "food", 6, null, true, "model");
        var recovery = new FoodRecovery();
        Task meal = recovery.commit(new Task("meal", TaskKind.SMELT, "raw_meat",
            FoodRecovery.firstBatch(2, true), null, true, "local"), 10);
        assertEquals(1, meal.count());
        assertEquals(2, FoodRecovery.firstBatch(2, false));
        assertFalse(recovery.canReuseMealFire(meal, 0));
        assertFalse(recovery.canReuseMealFire(order(TaskKind.SMELT, "raw_meat"), 1));
        var first = new FurnaceBatch.Output();
        first.countMeals(0);
        first.expect(1, 0);
        assertTrue(first.confirmMove(2, 1));
        assertTrue(recovery.canReuseMealFire(meal, first.collected()));
        assertEquals(0, first.remaining(1, 0), "eating the first serving does not undo its collection");
        assertEquals(0, FoodRecovery.secondBatch(food, List.of(food), 1, 1, true), "release the meal first");
        assertEquals(1, FoodRecovery.secondBatch(food, List.of(food), 1, 0, false));
        var second = new FurnaceBatch.Output();
        assertEquals(1, second.remaining(1, 0));
        assertEquals(5, FoodRecovery.secondBatch(food, List.of(food), 20, 0, false));
        assertEquals(1, FoodRecovery.secondBatch(food, List.of(food), 20, 0, true));
        assertEquals(0, FoodRecovery.secondBatch(null, List.of(), 1, 0, false));
        assertEquals(1, FoodRecovery.secondBatch(null, List.of(), 1, 0, true));

        Task leave = order(TaskKind.NAVIGATE, "camp");
        Task recipe = order(TaskKind.SMELT, "mutton");
        Task eat = order(TaskKind.USE_ITEM, "minecraft:mutton");
        assertEquals(0, FoodRecovery.secondBatch(leave, List.of(leave, food), 1, 0, true));
        assertEquals(0, FoodRecovery.secondBatch(food, List.of(food, recipe), 1, 0, true));
        assertEquals(0, FoodRecovery.secondBatch(food, List.of(food, eat), 1, 0, true));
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
        var first = GuiHands.queueFurnaceLoad(cold, 1, raw, input, coal, fuel, 1600, false, actions);
        assertEquals(new FurnaceBatch.Load(1, 1, 0), first);
        assertEquals(1, actions.stream().filter(a -> a.slot() == fuel).count());

        actions.clear();
        raw.setStack(new ItemStack(Items.MUTTON, 1));
        coal.setStack(new ItemStack(Items.COAL, 7));
        var hot = new FurnaceBatch(0, 0, 1280, 0, 0, 200);
        var second = GuiHands.queueFurnaceLoad(hot, 1, raw, input, coal, fuel, 1600, true, actions);
        assertEquals(new FurnaceBatch.Load(1, 0, 0), second);
        assertEquals(List.of(raw, input), actions.stream().map(GuiHands.GuiAction::slot).toList());

        actions.clear();
        var dying = new FurnaceBatch(0, 0, 190, 0, 0, 200);
        assertNull(GuiHands.queueFurnaceLoad(dying, 1, raw, input, coal, fuel, 1600, true, actions));
        assertNull(GuiHands.queueFurnaceLoad(cold, 1, raw, input, coal, fuel, 1600, true, actions));
        input.setStack(new ItemStack(Items.MUTTON));
        assertNull(GuiHands.queueFurnaceLoad(hot, 1, raw, input, coal, fuel, 1600, true, actions));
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
