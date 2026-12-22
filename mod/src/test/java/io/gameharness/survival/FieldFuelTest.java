package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.Slot;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.FieldWork.When.IDLE;
import static io.gameharness.survival.TaskRunner.TaskKind.SMELT;
import static org.junit.jupiter.api.Assertions.*;

final class FieldFuelTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final PlayerInventory pack = new PlayerInventory(null);
    private final FieldWork fields = new FieldWork();

    @BeforeEach void setup() {
        pack.setStack(1, new ItemStack(Items.FURNACE));
        pack.setStack(2, new ItemStack(Items.OAK_PLANKS, 2));
        fields.accept("cook", false, List.of(new FieldWork.Rule(IDLE, SMELT, "raw_meat", 3)));
    }

    private static int burn(ItemStack stack) {
        if (stack.isOf(Items.COAL) || stack.isOf(Items.CHARCOAL)) return 1600;
        if (stack.isOf(Items.OAK_PLANKS) || stack.isOf(Items.BIRCH_PLANKS) || stack.isOf(Items.OAK_LOG)) return 300;
        return stack.isOf(Items.STICK) ? 100 : 0;
    }

    private void mixed() {
        pack.setStack(9, new ItemStack(Items.BEEF));
        pack.setStack(10, new ItemStack(Items.CHICKEN));
        pack.setStack(11, new ItemStack(Items.PORKCHOP));
    }

    private boolean supplied(String target, int count) {
        return TaskRunner.suppliedBatch(pack, target, count, Items.BEEF, FieldFuelTest::burn);
    }

    private boolean handoff() {
        return fields.waitingBatch(rule -> supplied(rule.target(), rule.count()));
    }

    private Task dispatch(int tick) {
        return fields.choose(true, true, BlockPos.ORIGIN, tick, task -> false,
            task -> supplied(task.target(), task.count()) ? task : null);
    }

    @Test void separateInputsDoNotSpendTheOptionOrTheSameHeatTwice() {
        mixed();
        assertEquals(3, GuiHands.reservedCooks(pack, FieldFuelTest::burn));
        assertFalse(handoff());
        assertNull(dispatch(21));
        assertTrue(fields.pending());
        pack.setStack(12, new ItemStack(Items.STICK, 2));
        assertTrue(handoff());
        assertTrue(handoff());
        pack.removeStack(12);
        assertNull(dispatch(22), "A previous price cannot pay this load");
        pack.setStack(12, new ItemStack(Items.STICK, 2));
        var selected = dispatch(23);
        assertEquals("cook-field-1", selected.id());
        assertEquals(SMELT, selected.kind());
        assertEquals(3, selected.count());
        assertFalse(handoff());
        assertNull(dispatch(24));
        assertEquals(2, pack.count(Items.STICK));
        assertEquals(2, pack.count(Items.OAK_PLANKS));
        assertEquals(1, pack.count(Items.PORKCHOP));
    }

    @Test void aSingleLargeRawStackCanTakeTheWholeTwoPlankLoad() {
        pack.setStack(9, new ItemStack(Items.BEEF, 3));
        assertTrue(handoff());
        pack.setStack(9, new ItemStack(Items.BEEF, 1));
        pack.setStack(0, new ItemStack(Items.BEEF, 2));
        assertFalse(handoff(), "Two input stacks require two transfers");
        pack.getStack(0).increment(1);
        assertTrue(handoff(), "The larger stack is loaded first even when it is on the belt");
        assertNotNull(dispatch(10));
    }

    @Test void projectedCostMatchesTheColdLoadClicksBeforeAndAfterSwitchingMeats() {
        mixed();
        var furnace = new SimpleInventory(3);
        var input = new Slot(furnace, 0, 0, 0);
        var fuel = new Slot(furnace, 1, 0, 0);
        var planks = new Slot(pack, 2, 0, 0);
        var cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        for (int i : List.of(9, 11)) {
            var raw = new Slot(pack, i, 0, 0);
            var actions = new ArrayDeque<GuiHands.GuiAction>();
            var load = GuiHands.queueFurnaceLoad(cold, 3, raw, input, planks, fuel, 300, GuiHands.UNLIMITED, actions);
            assertEquals(new FurnaceBatch.Load(1, 1, 0), load);
            assertEquals(1, actions.stream().filter(a -> a.slot() == fuel).count());
            planks.getStack().decrement(load.fuel());
            pack.setStack(i, new ItemStack(TaskRunner.cookedOf(raw.getStack().getItem())));
        }
        assertNull(GuiHands.queueFurnaceLoad(cold, 1, new Slot(pack, 10, 0, 0), input, null, fuel,
            0, GuiHands.UNLIMITED, new ArrayDeque<>()));
        assertNull(dispatch(90));
        assertTrue(fields.pending());
    }

    @Test void useTheLargestFuelStackWithinARankAndKeepAnUnfundedRuleForLater() {
        pack.setStack(9, new ItemStack(Items.BEEF, 3));
        pack.setStack(11, new ItemStack(Items.BIRCH_PLANKS));
        pack.setStack(13, new ItemStack(Items.PORKCHOP));
        assertTrue(supplied("raw_meat", 4), "Two oak planks cook all three beef, leaving the birch for pork");
        pack.setStack(9, new ItemStack(Items.BEEF));
        pack.setStack(10, new ItemStack(Items.CHICKEN));
        pack.removeStack(11);
        var meal = new FieldWork.Rule(IDLE, SMELT, "raw_meat", 3);
        var iron = new FieldWork.Rule(IDLE, SMELT, "raw_iron", 3);
        fields.accept("orders", true, List.of(meal, iron));
        pack.setStack(15, new ItemStack(Items.RAW_IRON, 3));
        var selected = fields.choose(true, true, BlockPos.ORIGIN, 10, t -> false,
            t -> funded(t.target(), t.target().equals("raw_meat") ? Items.BEEF : Items.RAW_IRON, t.count()) ? t : null);
        assertEquals("orders-field-2", selected.id());
        pack.removeStack(2);
        assertNull(dispatch(11));
        assertTrue(fields.pending());
        pack.setStack(2, new ItemStack(Items.OAK_PLANKS, 3));
        assertEquals("orders-field-1", dispatch(12).id());
        assertFalse(fields.pending());
    }

    @Test void splitFuelCannotBorrowPartialCooksOrUseOffhandMaterials() {
        pack.setStack(9, new ItemStack(Items.BEEF, 3));
        pack.setStack(2, new ItemStack(Items.OAK_PLANKS));
        pack.setStack(3, new ItemStack(Items.BIRCH_PLANKS));
        pack.setStack(40, new ItemStack(Items.COAL));
        assertFalse(handoff());
        pack.setStack(4, new ItemStack(Items.STICK));
        pack.setStack(5, new ItemStack(Items.STICK));
        assertFalse(handoff());
        pack.getStack(4).increment(1);
        assertTrue(handoff());
        pack.removeStack(1);
        assertFalse(handoff(), "A loose fuel supply is not a packed furnace");
    }

    @Test void theFoodOrderAndTheHighestRankedFuelDetermineWhichColdLoadsWillFit() {
        pack.setStack(2, new ItemStack(Items.OAK_PLANKS));
        pack.setStack(3, new ItemStack(Items.COAL));
        pack.setStack(9, new ItemStack(Items.PORKCHOP, 3));
        pack.setStack(10, new ItemStack(Items.BEEF));
        assertFalse(supplied("raw_meat", 4), "Beef takes the coal before the larger pork load");
        pack.setStack(9, new ItemStack(Items.BEEF, 3));
        pack.setStack(10, new ItemStack(Items.PORKCHOP));
        assertTrue(supplied("raw_meat", 4));
    }

    @Test void confirmedMealsReduceTheNeedAndACombustibleLogCanBeCutForFuel() {
        mixed();
        pack.setStack(13, new ItemStack(Items.COOKED_RABBIT));
        assertTrue(handoff());
        assertFalse(supplied("raw_meat", 1));
        pack.removeStack(13);
        pack.setStack(2, new ItemStack(Items.WARPED_STEM));
        assertFalse(handoff());
        pack.setStack(2, new ItemStack(Items.OAK_LOG));
        assertTrue(handoff());
        assertEquals(1, pack.count(Items.OAK_LOG));
        assertEquals(0, pack.count(Items.OAK_PLANKS));
        pack.setStack(9, new ItemStack(Items.BEEF, 6));
        assertTrue(supplied("raw_meat", 6));
        assertFalse(supplied("raw_meat", 7), "The converted log cannot be burned a second time");
    }

    @Test void aNonfoodPermissionCountsOnlyItsOwnInputsAndConfirmedOutput() {
        mixed();
        pack.setStack(14, new ItemStack(Items.RAW_IRON, 3));
        pack.setStack(15, new ItemStack(Items.IRON_INGOT, 1));
        assertTrue(funded("raw_iron", Items.RAW_IRON, 4));
        assertFalse(funded("raw_iron", Items.RAW_IRON, 5));
        assertFalse(funded("raw_copper", Items.RAW_COPPER, 1));
        pack.setStack(14, new ItemStack(Items.SAND, 3));
        assertTrue(funded("sand", Items.SAND, 3));
        pack.setStack(14, new ItemStack(Items.SAND, 2));
        pack.setStack(15, new ItemStack(Items.SAND, 1));
        assertFalse(funded("sand", Items.SAND, 3));
    }

    @Test void interruptedIdleLoadCannotReUseFuelSpentOnAMeal() {
        pack.setStack(2, new ItemStack(Items.COAL));
        pack.setStack(9, new ItemStack(Items.RAW_IRON, 8));
        var job = new Task("granted", SMELT, "raw_iron", 8, null, true, "field");
        assertTrue(funded(job.target(), Items.RAW_IRON, job.count()));
        pack.removeStack(1); // The furnace is now placed.
        assertTrue(TaskRunner.fundedFirstLoad(job, Items.RAW_IRON, 8, pack, FieldFuelTest::burn));
        pack.removeStack(2); // One emergency meal consumed the coal.
        var fire = new FurnaceBatch(0, 0, 1380, 0, 0, 200);
        assertEquals(6, fire.plan(8, 8, 0, 0).input());
        assertFalse(TaskRunner.fundedFirstLoad(job, Items.RAW_IRON, 8, pack, FieldFuelTest::burn));
        var direct = new Task("direct", SMELT, "raw_iron", 8, null, true, "model");
        assertTrue(TaskRunner.fundedFirstLoad(direct, Items.RAW_IRON, 8, pack, FieldFuelTest::burn));
        pack.setStack(2, new ItemStack(Items.CHARCOAL));
        assertTrue(TaskRunner.fundedFirstLoad(job, Items.RAW_IRON, 8, pack, FieldFuelTest::burn));
        assertEquals(8, pack.count(Items.RAW_IRON));
    }

    private boolean funded(String target, Item input, int requested) {
        return TaskRunner.suppliedBatch(pack, target, requested, input, FieldFuelTest::burn);
    }
}
