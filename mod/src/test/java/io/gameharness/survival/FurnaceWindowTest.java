package io.gameharness.survival;

import static io.gameharness.survival.FurnaceWindow.Action.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class FurnaceWindowTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static final BlockPos SITE = BlockPos.ORIGIN;
    private static final Task IRON = new Task("fire", SMELT, "iron_ingot", 4, null, true, "model");
    private static final Task BOOTS = new Task("boots", CRAFT, "iron_boots", 1, null, true, "model", IRON.id());
    private static final Task EYES = new Task("search", EYE, "search:12", 6, null, true, "model");
    private static final Task FOOD = new Task("food", SMELT, "raw_meat", 11, null, true, "model");
    private final FurnaceWindow window = new FurnaceWindow();
    private final WorkstationRecovery furnace = new WorkstationRecovery(SITE, Items.FURNACE, 0);
    private final Perception sight = new Perception(null, false);
    private final PlayerInventory pack = new PlayerInventory(null);

    private static int burn(ItemStack stack) { return stack.isOf(Items.COAL) ? 1600 : 0; }

    private boolean supplied(boolean placed) {
        return TaskRunner.suppliedBatch(pack, FOOD.target(), FOOD.count(), Items.MUTTON,
            FurnaceWindowTest::burn, placed);
    }

    private void kitchen() {
        pack.setStack(0, new ItemStack(Items.COOKED_PORKCHOP, 2));
        pack.setStack(1, new ItemStack(Items.COOKED_MUTTON, 4));
        pack.setStack(10, new ItemStack(Items.MUTTON, 3));
        pack.setStack(11, new ItemStack(Items.CHICKEN, 2));
        pack.setStack(12, new ItemStack(Items.COAL, 2));
    }

    @Test void confirmedCookingCanPrepareTheNextToolsWithoutSpendingOrCompletingTheOrder() {
        var hot = new FurnaceBatch(3, 0, 1440, 0, 5, 200);
        var queue = new ArrayDeque<>(List.of(BOOTS, EYES));
        pack.setStack(13, new ItemStack(Items.CRAFTING_TABLE));
        pack.setStack(14, new ItemStack(Items.ENDER_EYE, 22));
        pack.setStack(15, new ItemStack(Items.IRON_INGOT));
        assertNull(window.stage(queue, pack, new FurnaceBatch(3, 0, 1440, 0, 0, 200).nextCheckTicks(), false));
        assertEquals(Items.CRAFTING_TABLE, window.stage(queue, pack, hot.nextCheckTicks(), false));
        pack.setStack(0, pack.removeStack(13));
        assertEquals(Items.ENDER_EYE, window.stage(queue, pack, 545, false));
        assertNull(window.stage(queue, pack, 510, false), "a failed swap cannot repeat forever");
        assertEquals(22, pack.count(Items.ENDER_EYE));
        assertEquals(1, pack.count(Items.IRON_INGOT));
        assertEquals(List.of(BOOTS, EYES), List.copyOf(queue));
        assertNull(FurnaceWindow.hold(queue, furnace, t -> true, true), "idle meat cannot jump ahead of travel");
        assertEquals(0, TaskRunner.furnaceLoad(hot, FurnaceBatch.Action.CHECK_LATER, true, 3, 3, 64));
    }

    @Test void adjacentFundedCookingSurvivesOneCraftAndASeparateTablePickup() {
        kitchen();
        var queue = new ArrayDeque<>(List.of(BOOTS, FOOD));
        assertFalse(supplied(false));
        assertTrue(supplied(true));
        var hold = FurnaceWindow.hold(queue, furnace, t -> supplied(true), false);
        assertNotNull(hold);
        assertFalse(hold.due(null, queue.getFirst()), "allow craft dispatch before restoring the pickup");
        assertSame(BOOTS, queue.removeFirst());
        assertFalse(hold.due(BOOTS, queue.getFirst()));
        var table = new WorkstationRecovery(SITE.east(), Items.CRAFTING_TABLE, 0);
        assertEquals(WorkstationRecovery.Step.COLLECT, table.next(Blocks.AIR.getDefaultState(), pack, false, 0));
        assertTrue(furnace.fresh());
        assertTrue(hold.due(null, queue.getFirst()));
        assertSame(furnace, hold.furnace());
        assertTrue(TaskRunner.reuseFurnace(queue.peekFirst(), furnace.site, 5, 6));
        var hot = new FurnaceBatch(0, 0, 820, 0, 0, 200);
        assertEquals(FurnaceBatch.Action.LOAD, hot.action(false));
        assertEquals(0, hot.plan(3, 3, 2, 1600).fuel());
        assertEquals(FurnaceBatch.Action.OCCUPIED, new FurnaceBatch(0, 1, 820, 0, 0, 200).action(false));
        assertEquals(0, TaskRunner.furnaceLoad(hot, hot.action(false), true, 5, 3, 64));
        assertNull(FurnaceWindow.hold(new ArrayDeque<>(List.of(BOOTS, FOOD)), furnace,
            t -> false, true), "an unrelated idle grant cannot fund a queued order");
        var away = new Task("remote", SMELT, "raw_meat", 11, SITE.east(8), true, "model");
        assertNull(FurnaceWindow.hold(new ArrayDeque<>(List.of(BOOTS, away)), furnace, t -> true, true));
    }

    @Test void anIdleBatchRechecksSplitFuelAfterTheCraftWithoutTakingAnEarlierPermission() {
        kitchen();
        var fields = new FieldWork();
        var batch = new FieldWork.Rule(FieldWork.When.IDLE, SMELT, "raw_meat", 11);
        fields.accept("later", false, List.of(batch));
        var conditions = new FieldWork.Conditions(true, task -> false,
            task -> supplied(true) ? task : null, task -> "");
        assertNotNull(FurnaceWindow.hold(new ArrayDeque<>(List.of(BOOTS)), furnace, t -> false,
            fields.waitingBatch(r -> supplied(true))));
        pack.getStack(12).decrement(1);
        assertNull(fields.chooseBatch(SITE, 100, conditions));
        assertTrue(fields.pending());
        pack.getStack(12).increment(1);
        assertEquals(SMELT, fields.chooseBatch(SITE, 101, conditions).kind());
        assertFalse(fields.pending());
        assertNull(fields.chooseBatch(SITE, 102, conditions));
        fields.accept("revised", true, List.of(new FieldWork.Rule(FieldWork.When.IDLE, EXPLORE, "surface", 40), batch));
        assertNull(fields.chooseBatch(SITE, 110, conditions));
        assertEquals(EXPLORE, fields.choose(true, SITE, 111, conditions).kind());
        fields.accept("stop", true, List.of());
        assertNull(fields.chooseBatch(SITE, 112, conditions));
    }

    @Test void noSecondSwapCanDisplaceTheTableOrPrepareAnUnaffordableThrow() {
        var queue = new ArrayDeque<>(List.of(BOOTS, EYES));
        for (int i = 0; i < 9; i++) pack.setStack(i, new ItemStack(Items.STONE_PICKAXE));
        pack.setStack(0, new ItemStack(Items.CRAFTING_TABLE));
        pack.setStack(12, new ItemStack(Items.ENDER_EYE, 13));
        assertNull(window.stage(queue, pack, 240, false));
        pack.removeStack(1);
        pack.getStack(12).decrement(1);
        assertNull(window.stage(queue, pack, 240, false));
        assertNull(FurnaceWindow.journey(queue, pack));
        pack.getStack(12).increment(1);
        assertSame(EYES, FurnaceWindow.journey(queue, pack));
        assertNull(window.stage(queue, pack, 28, false));
    }

    @Test void aReplacedCraftOrPreviousBreakCannotLeaveTheFurnaceOnHold() {
        var queue = new ArrayDeque<>(List.of(BOOTS, FOOD));
        var hold = FurnaceWindow.hold(queue, furnace, t -> true, false);
        assertNotNull(hold);
        assertTrue(hold.due(null, EYES));
        assertTrue(hold.due(null, null));
        assertFalse(hold.due(new Task("meal", SMELT, "mutton", 1, null, true, "local"), EYES));
        pack.setStack(1, new ItemStack(Items.IRON_PICKAXE));
        assertEquals(WorkstationRecovery.Step.STRIKE, furnace.next(Blocks.FURNACE.getDefaultState(), pack, true, 0));
        assertNull(FurnaceWindow.hold(queue, furnace, t -> true, false));
    }

    private FastSites ground(BlockPos from) { return new FastSites(sight, from, p -> true); }

    private FastWork.Option prepareWalk() {
        for (int i = 0; i <= 8; i++) {
            var p = SITE.east(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        var work = ground(SITE).view(new FastSites.Needs(false, false, false, false, false),
            100, new Vec3d(1, 0, 0), o -> o.stand().getX() >= 4);
        assertNotNull(work);
        assertTrue(window.mayLook(EYES, 100, 450));
        window.start(EYES, work, SITE, 100);
        return work;
    }

    @Test void anObservedRouteReturnsOnTheFirstVerifiedNewTerrainWithoutCreditingAThrow() {
        var work = prepareWalk();
        var feet = SITE;
        int tick = 100;
        while (!feet.equals(work.stand())) {
            var next = window.advance(EYES, ground(feet), feet, tick, 550 - tick, false);
            assertEquals(STEP, next.action());
            assertEquals(1, feet.getManhattanDistance(next.target()));
            feet = next.target();
            tick += 5;
        }
        assertEquals(LOOK, window.advance(EYES, ground(feet), feet, tick++, 420, true).action());
        for (var p : work.survey().unseen()) sight.recordObserved(p.down(), Blocks.DIRT.getDefaultState(), false);
        while (!feet.equals(SITE)) {
            var back = window.advance(EYES, ground(feet), feet, tick, 550 - tick, false);
            assertEquals(BACK, back.action());
            feet = back.target();
            tick += 5;
        }
        assertEquals(RELEASE, window.advance(EYES, ground(feet), feet, tick++, 300, true).action());
        assertFalse(window.mayLook(EYES, tick, 280));
        assertFalse(window.mayLook(new Task("revision", EXPLORE, "surface", 24, null, true, "model"), tick, 280));
    }

    @Test void lossOfTimeAuthorityOrFootingStopsTheOutboundWalk() {
        assertFalse(window.mayLook(EYES, 0, 60));
        prepareWalk();
        var feet = SITE.east();
        assertEquals(BACK, window.advance(null, ground(feet), feet, 105, 350, false).action());
        sight.recordObserved(SITE, Blocks.LAVA.getDefaultState(), false);
        assertEquals(RELEASE, window.advance(null, ground(feet), feet, 106, 349, false).action());
        assertFalse(window.out());
        prepareWalkAgain();
        assertEquals(BACK, window.advance(EYES, ground(feet), feet, 110, 75, false).action());
        assertEquals(RELEASE, window.advance(EYES, ground(feet), feet, 350, 50, false).action());
    }

    private void prepareWalkAgain() {
        sight.recordObserved(SITE, Blocks.AIR.getDefaultState(), false);
        var work = ground(SITE).view(new FastSites.Needs(false, false, false, false, false),
            100, new Vec3d(1, 0, 0), o -> o.stand().getX() >= 4);
        window.start(EYES, work, SITE, 100);
    }
}
