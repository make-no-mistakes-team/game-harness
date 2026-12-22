package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.*;
import static io.gameharness.survival.OreRecovery.QuarryAction.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class QuarryHandoffTest {
    private final OreRecovery drops = new OreRecovery();
    private final SimpleInventory pack = new SimpleInventory(41);
    private final BlockPos feet = BlockPos.ORIGIN;
    private final BlockPos rim = feet.north().west().down();
    private final Vec3d here = Vec3d.ofBottomCenter(feet);
    private final Task work = new Task("stock", MINE_STONE, "stone", 12, null, true, "model");

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void cut(MiningFace.Kind kind, BlockPos cell, int tick) {
        drops.armQuarry(kind, cell, pack, tick - 1);
        assertTrue(drops.confirmQuarry(kind, cell, tick));
        drops.reconcile(pack, here, tick);
    }

    @Test void firstLateCobblePaysTheCutWithoutRetiringEitherDependentTool() {
        var orders = new OrderLedger();
        var queue = new ArrayDeque<Task>();
        var receipts = new ArrayList<TaskRunner.TaskReceipt>();
        var pick = new Task("pick", CRAFT, "stone_pickaxe", 1, null, true, "model", work.id());
        var axe = new Task("axe", CRAFT, "stone_axe", 1, null, true, "model", pick.id());
        var change = orders.admit(null, false, queue, List.of(work, pick, axe), false, null,
            1, 2, t -> false, receipts::add);
        assertTrue(change.admission().accepted());
        var owner = queue.removeFirst();
        cut(STONE, rim, 10);
        assertTrue(drops.observe(Items.COBBLESTONE, 8, Vec3d.ofCenter(rim), 15));
        for (int tick = 15; tick < 22; tick++) {
            assertEquals(WAIT, drops.unsafeLanding(tick));
            assertFalse(drops.batchStone(0, 12));
            assertTrue(drops.committed(tick));
        }
        pack.setStack(0, new ItemStack(Items.COBBLESTONE));
        drops.reconcile(pack, here, 22);
        assertNull(drops.first());
        assertTrue(drops.missedNearby(rim.up(), 22));
        assertTrue(TaskRunner.mayCutStone(owner, owner, false, pack.count(Items.COBBLESTONE), 12));
        assertTrue(receipts.isEmpty());
        assertEquals(List.of(pick, axe), List.copyOf(queue));
        for (int count = 2; count <= 12; count++) {
            cut(STONE, feet.east(count % 2 + 1), count * 30);
            pack.setStack(0, new ItemStack(Items.COBBLESTONE, count));
            drops.reconcile(pack, here, count * 30 + 12);
            assertNull(drops.first());
        }
        assertFalse(TaskRunner.mayCutStone(owner, owner, false, 12, 12));
        orders.finish(owner, queue, "completed", "carrying 12", 380, t -> false, receipts::add);
        assertEquals(List.of(pick, axe), List.copyOf(queue));
    }

    @Test void seekAnotherDryWallWithoutRepayingAnUnsafeCutOrResettingTheAttempt() {
        cut(STONE, rim, 100);
        assertEquals(RESELECT, drops.unsafeLanding(115));
        assertFalse(drops.wantsPickup());
        assertFalse(drops.committed(115));
        assertTrue(drops.changingWall());
        assertFalse(drops.pursue(feet, 0, 116));
        assertTrue(drops.missedNearby(rim, 116));
        assertFalse(drops.missedNearby(feet.east(), 116));
        assertEquals(RESELECT, drops.unsafeLanding(130));
        assertFalse(drops.retryExpired(140, false));
        assertTrue(drops.retryExpired(141, false));
        assertFalse(drops.retryExpired(150, true));
        assertTrue(drops.retryExpired(236, true));
        assertFalse(TaskRunner.mayCutStone(work, work, true, 0, 12));
        var replacement = new Task("next", MINE_STONE, "stone", 12, null, true, "model");
        assertFalse(TaskRunner.mayCutStone(work, replacement, false, 0, 12));
    }

    @Test void aDelayedGainWhileAimingAtTheAlternativeSettlesOnlyTheMatchingClaim() {
        cut(STONE, rim, 10);
        assertEquals(RESELECT, drops.unsafeLanding(30));
        pack.setStack(1, new ItemStack(Items.COBBLED_DEEPSLATE));
        drops.reconcile(pack, here, 32);
        assertTrue(drops.changingWall());
        pack.setStack(0, new ItemStack(Items.COBBLESTONE));
        drops.reconcile(pack, here, 35);
        assertFalse(drops.changingWall());
        assertNull(drops.first());
        assertFalse(drops.blockedQuarry());
    }

    @Test void aSecondUnpaidCutCannotStartAThirdAttempt() {
        cut(STONE, rim, 10);
        assertEquals(RESELECT, drops.unsafeLanding(25));
        cut(DEEPSLATE, feet.east(), 50);
        assertTrue(drops.wantsPickup());
        assertEquals(0, drops.pending(STONE));
        assertEquals(1, drops.pending(DEEPSLATE));
        assertFalse(drops.batchStone(0, 12));
        assertEquals(WAIT, drops.unsafeLanding(55));
        assertEquals(STOP, drops.unsafeLanding(65));
        assertTrue(drops.blockedQuarry());
        assertNull(drops.sideCut(feet, p -> true));
        assertEquals(STOP, drops.unsafeLanding(700));
        pack.setStack(0, new ItemStack(Items.COBBLED_DEEPSLATE));
        drops.reconcile(pack, here, 701);
        assertNull(drops.first());
    }

    @Test void aDropOneCellOffTheFaceCanMeetLavaEvenWhenTheCutItselfIsClear() {
        var sight = new Perception(null, false);
        var pool = rim.up().west();
        sight.recordObserved(pool, Blocks.LAVA.getDefaultState(), false);
        assertFalse(sight.isNearKnownLava(rim.getX(), rim.getY(), rim.getZ()));
        assertTrue(MiningFace.quarryRim(rim, sight));
        assertFalse(MiningFace.quarryRim(feet.east(), sight));
        sight.recordObserved(pool, Blocks.STONE.getDefaultState(), false);
        assertFalse(MiningFace.quarryRim(rim, sight));
    }

    @Test void acrossTwoLavaCellsEvenAReachableIslandFaceMustWaitForAnotherStance() {
        var sight = new Perception(null, false);
        var rock = Blocks.STONE.getDefaultState();
        var lava = Blocks.LAVA.getDefaultState();
        sight.recordObserved(rim, rock, false);
        sight.recordObserved(rim.down(), rock, false);
        sight.recordObserved(feet.north(), lava, false);
        sight.recordObserved(feet.west(), lava, false);
        assertFalse(sight.isNearKnownLava(rim.getX(), rim.getY(), rim.getZ()));
        assertTrue(MiningFace.pickupReach(rim, sight, 0, 0, 0));
        assertTrue(MiningFace.acrossLavaCorner(feet, rim, sight::getObserved));
        assertFalse(MiningFace.quarryApproach(rim, sight).isSatisfied(0, 0, 0));
        sight.recordObserved(feet.north(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.north().down(), rock, false);
        assertFalse(MiningFace.acrossLavaCorner(feet, rim, sight::getObserved));
        assertTrue(MiningFace.quarryApproach(rim, sight).isSatisfied(0, 0, 0));

        var changed = new LavaBreach.Sight(feet, sight::getObserved,
            p -> p.equals(feet.north().down()) ? lava : sight.getObserved(p));
        var key = new HeldMining.Binding();
        var pick = new ItemStack(Items.STONE_PICKAXE);
        key.request(new HeldMining(21, null, null, rim, rock, here, net.minecraft.entity.EntityPose.STANDING,
            true, new HeldMining.Support(feet.down(), rock), 0, pick, HeldMining.Purpose.ORDINARY,
            () -> !MiningFace.acrossLavaCorner(feet, rim, changed)));
        assertFalse(key.consume(true, accepted -> true), "lava revealed between the decision and the held sample");
        assertFalse(key.confirm(21, null, null, rim, rock));
    }

    @Test void eightCarriedAndAnExhaustedLooseStoneLeaveOneSafeReplacement() {
        pack.setStack(0, new ItemStack(Items.COBBLESTONE, 8));
        cut(STONE, rim, 10);
        for (int tick = 15; tick <= 78; tick++) drops.pursue(feet, 0, tick);
        assertTrue(drops.blockedQuarry());
        assertNull(drops.sideCut(feet, ignored -> false));
        assertEquals(RESELECT, drops.unsafeLanding(79));
        assertFalse(drops.retryExpired(80, true), "a safe face can be a short walk away");
        assertTrue(drops.missedNearby(rim, 80));
        assertFalse(drops.pursue(feet, 0, 80));
        cut(STONE, feet.east(2), 115);
        assertFalse(drops.batchStone(8, 12));
        pack.setStack(0, new ItemStack(Items.COBBLESTONE, 9));
        drops.reconcile(pack, here, 126);
        assertNull(drops.first());
        assertFalse(drops.changingWall());
        assertFalse(drops.blockedQuarry());
        assertTrue(TaskRunner.mayCutStone(work, work, false, 9, 12));
    }

    @Test void anUnsafeItemCannotEraseOtherOutstandingStoneOrARealPayment() {
        cut(STONE, rim, 10);
        cut(DEEPSLATE, feet.east(), 18);
        assertEquals(RESELECT, drops.unsafeLanding(26));
        assertEquals(1, drops.pending(DEEPSLATE));
        assertEquals(feet.east(), drops.first().pos());
        assertTrue(drops.wantsPickup());
        assertFalse(drops.batchStone(0, 12));
        pack.setStack(0, new ItemStack(Items.COBBLED_DEEPSLATE));
        drops.reconcile(pack, here, 31);
        assertNull(drops.first());
        assertFalse(drops.blockedQuarry());
    }

    @Test void alternativeStanceNeedsACompleteSafeWalk() {
        var sight = new Perception(null, false);
        var wall = feet.east(3);
        for (int i = 0; i < 3; i++) {
            var p = feet.east(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(wall, Blocks.STONE.getDefaultState(), false);
        var restricted = MiningFace.quarryApproach(wall, sight, p -> !p.equals(feet.east()));
        var path = new Pathfinder();
        assertTrue(path.search(sight, null, feet, restricted, OreRecovery.QUARRY_WALK).isEmpty());
        var open = MiningFace.quarryApproach(wall, sight, p -> true);
        var route = path.search(sight, null, feet, open, OreRecovery.QUARRY_WALK);
        assertTrue(route.complete());
        assertEquals(feet.east(2), route.bestNode());
        assertTrue(route.steps().stream().allMatch(step -> step.toPlace().isEmpty() && step.toBreak().isEmpty()));
    }
}
