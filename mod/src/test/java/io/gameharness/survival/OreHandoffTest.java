package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class OreHandoffTest {
    private static final BlockPos SITE = BlockPos.ORIGIN;
    private static final Task SEARCH = new Task("cave", EXPLORE_CAVE, "iron", 58, null, true, "model");
    private static final Task TRIP = new Task("vein", MINE_ORE, "iron", 2, SITE, true, "field");
    private static final Task COOK = new Task("cook", SMELT, "iron_ingot", 2, null, true, "model");
    private final MiningFace face = new MiningFace();
    private final OreRecovery drops = new OreRecovery();
    private final SimpleInventory pack = new SimpleInventory(41);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void cut(BlockPos at, int tick) {
        assertTrue(face.request(at, IRON, at, IRON, tick - 20, 0));
        drops.beginCut(IRON, pack);
        assertTrue(face.confirm(at, tick));
        drops.confirm(face.vein(), at, tick);
    }

    private void receive(int count, int tick) {
        pack.setStack(0, new ItemStack(Items.RAW_IRON, count));
        drops.reconcile(pack, Vec3d.ofBottomCenter(SITE), tick);
    }

    private boolean handoff(Task work, Task next) {
        return TaskRunner.yieldVein(face, work, next, false, pack.count(Items.RAW_IRON), drops.pending(IRON));
    }

    @Test void furnacePermissionsPriceUsableLoadsAndPlanksInsteadOfPoolingLeftoverHeat() {
        java.util.function.ToIntFunction<ItemStack> heat = s -> s.isOf(Items.STICK) ? 100 :
            s.isOf(Items.BIRCH_PLANKS) || s.isOf(Items.BIRCH_LOG) ? 300 : 0;
        pack.setStack(0, new ItemStack(Items.BIRCH_PLANKS, 1));
        pack.setStack(1, new ItemStack(Items.STICK, 1));
        assertEquals(1, GuiHands.reservedCooks(pack, heat));
        pack.setStack(1, new ItemStack(Items.STICK, 2));
        assertEquals(2, GuiHands.reservedCooks(pack, heat));
        pack.setStack(0, new ItemStack(Items.BIRCH_PLANKS, 2));
        assertEquals(4, GuiHands.reservedCooks(pack, heat));
        pack.setStack(0, new ItemStack(Items.BIRCH_LOG, 4));
        pack.setStack(40, new ItemStack(Items.BIRCH_PLANKS, 4));
        pack.setStack(4, new ItemStack(Items.WARPED_STEM, 4));
        assertEquals(25, GuiHands.reservedCooks(pack, heat));
        assertTrue(FurnaceBatch.supplied(8, 0, 8, GuiHands.reservedCooks(pack, heat), true));
    }

    @Test void offhandMaterialsCannotFundAnIdleLoad() {
        pack.setStack(40, new ItemStack(Items.FURNACE));
        assertEquals(0, GuiHands.furnaceStock(pack, Items.FURNACE));
        pack.setStack(40, new ItemStack(Items.RAW_IRON, 4));
        pack.setStack(6, new ItemStack(Items.RAW_IRON, 3));
        pack.setStack(35, new ItemStack(Items.RAW_IRON, 1));
        assertEquals(4, GuiHands.furnaceStock(pack, Items.RAW_IRON));
    }

    @Test void aimingAtTheFirstBlockDoesNotAuthorizeACutAfterRetirement() {
        var sticks = new Task("sticks", CRAFT, "stick", 4, null, true, "model");
        var ledger = new OrderLedger();
        var queue = new ArrayDeque<Task>();
        var receipts = new ArrayList<TaskReceipt>();
        var mine = new Task("mine", MINE_ORE, "iron", 2, SITE, true, "model");
        ledger.admit(null, false, queue, List.of(mine), true, null, 0, 5, t -> false, receipts::add);
        assertSame(mine, queue.removeFirst());
        assertTrue(face.request(SITE, IRON, SITE, IRON, 20, 0));
        assertNull(face.vein());
        assertFalse(handoff(mine, null));
        var replace = ledger.admit(mine, false, queue, List.of(sticks), true, null, 19, 22,
            t -> false, receipts::add);
        assertTrue(replace.replacing());
        assertTrue(TaskRunner.yieldVein(face, mine, sticks, true, 0, 0));
        ledger.finish(mine, queue, "replaced", "released", 23, t -> false, receipts::add);
        face.endTask();
        assertTrue(handoff(null, queue.getFirst()));
        assertTrue(face.releaseForHandoff(0));
        assertNull(face.target());
        assertFalse(face.confirm(SITE, 51));
        assertSame(sticks, queue.removeFirst());
    }

    @Test void aRealFirstSwingCanSettleAndCollectButCannotStartAnotherStrike() {
        assertTrue(face.request(SITE, IRON, SITE, IRON, 20, 0));
        drops.beginCut(IRON, pack);
        assertTrue(face.request(SITE, IRON, SITE, IRON, 35, .15f));
        assertTrue(TaskRunner.yieldVein(face, TRIP, COOK, true, 0, 0));
        assertFalse(face.releaseForHandoff(.15f));
        face.endTask();
        assertTrue(face.confirm(SITE, 51));
        drops.confirm(IRON, SITE, 51);
        assertTrue(handoff(null, COOK));
        assertTrue(face.releaseForHandoff(0));
        assertTrue(drops.pursue(SITE.south(), 1, 53));
        receive(1, 61);
        assertNull(drops.first());
        assertNull(face.target());
    }

    @Test void theSecondBreakCallsForPickupBeforeAThirdSwingButOnlyStockPaysTheSearch() {
        var fields = new FieldWork();
        fields.interrupted(SEARCH, TRIP);
        cut(SITE, 30);
        assertFalse(handoff(TRIP, SEARCH));
        cut(SITE.north(), 60);
        assertTrue(handoff(TRIP, SEARCH));
        assertNull(drops.outcome(IRON, 0, 0, 2, 61));
        assertTrue(drops.pursue(SITE.up(), 2, 62));
        receive(1, 63);
        assertTrue(handoff(TRIP, SEARCH));
        assertTrue(drops.pursue(null, 2, 64));
        assertNull(drops.outcome(IRON, 0, 1, 2, 64));
        assertFalse(fields.filledSearch(SEARCH));
        receive(2, 66);
        var outcome = drops.outcome(IRON, 0, 2, 2, 66);
        assertEquals("completed", outcome);
        face.fulfilled(IRON);
        fields.finish(TRIP, outcome);
        face.endTask();
        assertTrue(handoff(null, SEARCH));
        assertTrue(handoff(SEARCH, null));
        assertTrue(fields.filledSearch(SEARCH));
        assertFalse(fields.filledSearch(SEARCH));
        assertFalse(handoff(null, null));
        assertTrue(TaskRunner.shouldFinishExposedOreVein(face.vein(), 2, false, 4));
    }

    @Test void aLostSwingAndOldAdjustmentCannotRestartAfterDroppingOneLevelToCollect() {
        cut(SITE, 30);
        cut(SITE.north(), 60);
        cut(SITE.south(), 90);
        var side = SITE.east();
        face.approach(SITE.west());
        assertTrue(face.request(side, IRON, side, IRON, 96, 0));
        assertTrue(face.request(side, IRON, side, IRON, 97, .02f));
        receive(3, 99);
        face.fulfilled(IRON);
        face.endTask();
        assertTrue(face.working(100));
        assertTrue(handoff(null, COOK));
        assertTrue(face.releaseForHandoff(0));
        assertNull(face.target());
        assertNull(face.approach());
        assertTrue(face.paidFace(IRON, side));
        assertFalse(face.paidFace(DIAMOND, side));
        assertFalse(face.paidFace(IRON, side.east()));
        assertTrue(face.connected(SITE.east().down()));
        var more = new Task("more", GATHER_BLOCK, "deepslate_iron_ore", 5, SITE, true, "model");
        assertTrue(handoff(null, more));
        assertFalse(handoff(more, COOK));
        assertEquals(side, face.remainingOre(IRON, SITE, SITE.down(), List.of(side), p -> true));
        face.expire(201);
        assertFalse(face.paidQuota());
    }

    @Test void anActualCutInProgressAndItsLateDropSurviveReplacement() {
        cut(SITE, 30);
        receive(1, 36);
        var high = SITE.up();
        face.request(high, IRON, high, IRON, 40, 0);
        drops.beginCut(IRON, pack);
        assertTrue(TaskRunner.yieldVein(face, TRIP, COOK, true, 1, 0));
        assertFalse(face.releaseForHandoff(.7f));
        assertEquals(high, face.target());
        face.endTask();
        assertTrue(face.confirm(high, 61));
        drops.confirm(IRON, high, 61);
        assertTrue(handoff(null, COOK));
        assertTrue(face.releaseForHandoff(0));
        assertTrue(drops.observe(Items.RAW_IRON, 3, Vec3d.ofCenter(high), 63));
        assertTrue(drops.pursue(SITE, 2, 64));
        assertNull(drops.outcome(IRON, 0, 1, 2, 64));
        receive(2, 66);
        assertNull(drops.first());
        assertEquals("completed", drops.outcome(IRON, 0, 2, 2, 66));
    }

    @Test void aStaleRepeatIsAlreadyPaidWhileTheFundedFollowUpCanRun() {
        var ledger = new OrderLedger();
        var queue = new ArrayDeque<Task>();
        var receipts = new ArrayList<TaskReceipt>();
        cut(SITE, 30);
        cut(SITE.down(), 60);
        receive(2, 70);
        face.fulfilled(IRON);
        ledger.finish(TRIP, queue, "completed", "stock", 70, t -> false, receipts::add);
        var repeat = new Task("again", MINE_ORE, "iron", 2, SITE, true, "model");
        var admission = ledger.admit(null, false, queue, List.of(repeat, COOK), false, null, 50, 80,
            task -> task == repeat && pack.count(Items.RAW_IRON) >= task.count(), receipts::add).admission();
        assertTrue(admission.accepted());
        assertEquals("satisfied", admission.dispositions().getFirst().status());
        assertEquals(List.of(COOK), List.copyOf(queue));
        assertTrue(handoff(null, queue.getFirst()));
        assertTrue(handoff(null, new Task("go", NAVIGATE, "camp", 2, SITE.up(8), true, "model")));
        assertFalse(handoff(null, new Task("look", EXPLORE, "inspect", 0, null, true, "local")));
        assertFalse(handoff(COOK, null), "the existing paid furnace chore window owns this decision");
    }

    @Test void aPaidSeamDoesNotBlockAnotherUsefulDepositOrCompeteWithAnExplicitOne() {
        cut(SITE, 30);
        receive(1, 39);
        face.fulfilled(IRON);
        var onward = new Task("go", NAVIGATE, "camp", 2, SITE.up(8), true, "model");
        var diamond = new Task("other", MINE_ORE, "diamond", 1, SITE.up(), true, "model");
        assertTrue(handoff(onward, null));
        assertFalse(handoff(diamond, COOK));
        face.request(SITE.up(), DIAMOND, SITE.up(), DIAMOND, 42, 0);
        assertFalse(handoff(onward, null));
        assertTrue(face.confirm(SITE.up(), 65));
        assertFalse(face.paidQuota());
        assertEquals(DIAMOND, face.vein());
    }

    @Test void anExhaustedVerticalApproachDoesNotSatisfyTheQuota() {
        cut(SITE.up(5), 30);
        cut(SITE.up(6), 60);
        assertTrue(handoff(TRIP, COOK));
        for (int tick = 61; tick < 600 && drops.first() != null; tick++) {
            drops.pursue(tick % 2 == 0 ? SITE : null, 2, tick);
        }
        assertNull(drops.first());
        assertFalse(handoff(TRIP, COOK));
        assertFalse(face.paidQuota());
        assertEquals("failed", drops.outcome(IRON, 0, 0, 2, 610));
    }
}
