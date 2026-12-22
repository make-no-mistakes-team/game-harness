package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.GuiHands.RecipeId;
import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class ServingTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final PlayerInventory pack = new PlayerInventory(null);
    private final FoodRecovery recovery = new FoodRecovery();
    private final FurnaceBatch cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);

    private GuiHands.Allowance reserve(Task work) {
        return (item, held) -> SupplyReserve.free(item, held, null, List.of(work), pack);
    }

    private FurnaceBatch.Load load(int fuel, GuiHands.Allowance available) {
        var furnace = new SimpleInventory(3);
        return GuiHands.queueFurnaceLoad(cold, 1, new Slot(pack, 0, 0, 0), new Slot(furnace, 0, 0, 0),
            new Slot(pack, 3, 0, 0), new Slot(furnace, 1, 0, 0), fuel, available, new ArrayDeque<>());
    }

    @Test void theLastLogStillFundsTheTableForABucketDuringAMealStop() {
        pack.setStack(0, new ItemStack(Items.BEEF));
        pack.setStack(1, new ItemStack(Items.FURNACE));
        pack.setStack(2, new ItemStack(Items.IRON_INGOT, 3));
        pack.setStack(3, new ItemStack(Items.OAK_LOG));
        var reserve = reserve(new Task("bucket", CRAFT, "bucket", 1, null, true, "model"));
        var first = CraftCapacity.plan(pack, new PlayerScreenHandler(pack, false, null), RecipeId.BUCKET, 1, false);
        assertEquals(RecipeId.PLANKS, first.recipe());
        int heat = GuiHands.singleLoadFuel(pack, reserve, stack -> 300);
        assertFalse(recovery.meal.canStart(FoodRecovery.needed(20, 12), 0, 1, true, heat));
        assertNull(load(300, reserve));
        pack.setStack(4, new ItemStack(Items.CRAFTING_TABLE));
        assertEquals(new FurnaceBatch.Load(1, 1, 0), load(300, reserve));
        pack.removeStack(4);
        assertNull(load(300, reserve), "the table can disappear after the preview");
        pack.setStack(4, new ItemStack(Items.OAK_PLANKS, 4));
        assertEquals(new FurnaceBatch.Load(1, 1, 0), load(300, reserve));
    }

    @Test void stickBatchesAndATableShareThePlankBudget() {
        var reserve = reserve(new Task("pick", CRAFT, "iron_pickaxe", 1, null, true, "model"));
        assertEquals(0, reserve.free(Items.OAK_LOG, 2), "six planks require two logs");
        assertEquals(1, reserve.free(Items.OAK_LOG, 3));
        assertEquals(0, reserve.free(Items.OAK_PLANKS, 6));
        pack.setStack(4, new ItemStack(Items.STICK, 2));
        assertEquals(1, reserve.free(Items.OAK_LOG, 2));
        assertEquals(1, reserve.free(Items.OAK_PLANKS, 5));
        pack.setStack(5, new ItemStack(Items.CRAFTING_TABLE));
        assertEquals(2, reserve.free(Items.OAK_LOG, 2));
    }

    private void beginServing() {
        pack.setStack(0, new ItemStack(Items.BEEF));
        pack.setStack(1, new ItemStack(Items.FURNACE));
        pack.setStack(3, new ItemStack(Items.COAL));
        assertTrue(recovery.meal.canStart(FoodRecovery.needed(20, 6), 0, 1, true, 8));
        assertEquals(-1, SurvivalReflexes.recoveryFoodSlot(pack, 20, 6, recovery.canCookSoon(10)));
        recovery.meal.start();
        recovery.commit(new Task("meal", SMELT, "raw_meat", 1, null, true, "local"), 10);
        assertFalse(recovery.meal.canStart(true, 0, 1, true, 8), "no second serving");
    }

    @Test void theFirstBiteRetainsItsInputFromTheSecondTickThroughFirstLoad() {
        beginServing();
        for (int tick : new int[]{11, 25, 55}) {
            assertEquals(-1, SurvivalReflexes.recoveryFoodSlot(pack, 20, 6, recovery.canCookSoon(tick)),
                "lost the input at tick " + tick);
        }
        var batch = load(1600, GuiHands.UNLIMITED);
        assertEquals(new FurnaceBatch.Load(1, 1, 0), batch);
        var hot = new FurnaceBatch(1, 0, 1595, 0, 5, 200);
        assertTrue(hot.confirmsLoad(batch, 1, 0));
        recovery.expectMeal(55 + hot.nextCheckTicks());
        assertTrue(recovery.canCookSoon(238));
        recovery.endCooking();
        assertFalse(recovery.canCookSoon(239));
    }

    @Test void aBlockedStoveReleasesTheRawServing() {
        beginServing();
        assertEquals(0, SurvivalReflexes.recoveryFoodSlot(pack, 20, 4, recovery.canCookSoon(11)));
        recovery.preparationFailed(23);
        assertEquals(0, SurvivalReflexes.recoveryFoodSlot(pack, 20, 6, recovery.canCookSoon(24)));
        assertFalse(recovery.meal.canStart(true, 0, 1, true, 8));
    }

    @Test void aRevokedServingReleasesTheRawInputWithoutRenewingTheBudget() {
        beginServing();
        recovery.releasePreparation();
        assertEquals(0, SurvivalReflexes.recoveryFoodSlot(pack, 20, 6, recovery.canCookSoon(11)));
        assertFalse(recovery.meal.canStart(true, 0, 1, true, 8));
    }

    @Test void anUnconfirmedLoadCannotWithholdFoodIndefinitely() {
        beginServing();
        assertFalse(recovery.canCookSoon(230));
    }

    @Test void campBranchUsesTheTransferredCount() {
        var request = new Task("camp", CAMP, "smelt", 4, null, true, "model");
        var done = new Task("leave", NAVIGATE, "ridge", 2, BlockPos.ORIGIN, true, "field");
        var shortfall = new Task("reload", NAVIGATE, "cache", 2, BlockPos.ORIGIN.east(8), true, "field");
        var options = List.of(new EndBranches.Rule("camp", "success", done),
            new EndBranches.Rule("camp", "partial", shortfall));
        for (int raw : new int[]{1, 4}) {
            var branches = new EndBranches();
            var queue = new ArrayDeque<Task>();
            var ledger = new OrderLedger();
            var change = ledger.admit(null, false, queue, List.of(request), false, null, 0, 10,
                ignored -> false, ignored -> {});
            assertTrue(change.admission().accepted());
            branches.revise(options, false, null, queue, 10);
            var job = queue.removeFirst();
            int loaded = cold.plan(request.count(), raw, 1, 1600).input();
            var result = Camp.loadResult(job.count(), loaded);
            var receipt = ledger.finish(job, queue, result.outcome(), "camp furnace", 20,
                ignored -> false, ignored -> {});
            branches.finish(job, receipt, queue);
            assertEquals(raw == 4 ? done : shortfall, branches.take(21, ignored -> ""));
        }
        assertEquals("failed", Camp.loadResult(4, 0).outcome());
    }
}
