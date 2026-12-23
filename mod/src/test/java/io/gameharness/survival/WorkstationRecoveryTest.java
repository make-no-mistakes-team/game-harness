package io.gameharness.survival;

import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.PickupClaim.Result.WAIT;
import static io.gameharness.survival.PickupClaim.Result.COLLECTED;
import static io.gameharness.survival.PickupClaim.Result.EXPIRED;
import static io.gameharness.survival.WorkstationRecovery.Step.*;
import static org.junit.jupiter.api.Assertions.*;

final class WorkstationRecoveryTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos site = new BlockPos(4, 65, 9);
    private final SimpleInventory pack = new SimpleInventory(41);
    private final WorkstationRecovery table = new WorkstationRecovery(site, Items.CRAFTING_TABLE, 1);
    private final WorkstationRecovery furnace = new WorkstationRecovery(site, Items.FURNACE, 0);

    @Test void packingNeverFollowsTheInterruptedMiningRouteAwayFromTheTable() {
        var route = new RouteExecutor(null, null, null);
        BlockPos feet = site.west(3);
        for (var destination : List.of(feet.west(), feet.west().down())) {
            var step = new Pathfinder.Step(feet, destination, destination.getY() == feet.getY()
                ? Pathfinder.MoveKind.WALK : Pathfinder.MoveKind.STAIR_DOWN, List.of(), List.of(), 2);
            route.setPlan(new Pathfinder.Plan(List.of(step), true, destination, true));
            assertTrue(route.hasPlan());
            var job = WorkstationRecovery.start(site, Items.CRAFTING_TABLE, 0, route);
            assertFalse(route.hasPlan());
            assertEquals(APPROACH, job.next(Blocks.CRAFTING_TABLE.getDefaultState(), pack, false, 0));
            assertEquals(STRIKE, job.next(Blocks.CRAFTING_TABLE.getDefaultState(), pack, true, 0));
            assertEquals(COLLECT, job.next(Blocks.AIR.getDefaultState(), pack, false, 0));
            assertEquals(site, job.claim().target());
            assertEquals(COLLECTED, job.claim().observe(4, 1, null, false));
        }
    }

    @Test void unpaidQuarryDropDoesNotStealTheViewBackBetweenTableSwings() {
        var face = new MiningFace();
        var ore = new OreRecovery();
        var stone = site.west(4).down();
        var kind = MiningFace.Kind.STONE;
        face.request(stone, kind, stone, kind, 100, 0);
        assertTrue(face.confirm(stone, 123));
        var quarry = new OreRecovery();
        quarry.armQuarry(kind, stone, pack, 122);
        assertTrue(quarry.confirmQuarry(kind, stone, 123));
        var block = Blocks.CRAFTING_TABLE.getDefaultState();
        for (int tick = 150; tick < 225; tick++) {
            face.expire(tick);
            assertFalse(TaskRunner.resumeMining(table, face, ore, quarry.first() != null));
            assertEquals(STRIKE, table.next(block, pack, true, (tick - 150) / 75f));
        }
        assertEquals(COLLECT, table.next(Blocks.AIR.getDefaultState(), pack, false, 0));
        assertFalse(TaskRunner.resumeMining(table, face, ore, true));
        assertEquals(COLLECTED, table.claim().observe(4, 2, null, false));
        assertEquals(stone, quarry.first().pos());
        assertTrue(TaskRunner.resumeMining(null, face, ore, quarry.first() != null));
        assertFalse(TaskRunner.resumeMining(null, face, ore, false));
    }

    @Test void displacedHandCutCanFinishAfterTwoInterruptedSwingsAndASecondApproach() {
        var block = Blocks.CRAFTING_TABLE.getDefaultState();
        pack.setStack(2, new ItemStack(Items.RAW_IRON));
        assertTrue(table.fresh());
        int hand = Motor.miningSlot(pack, 2, block, block.getHardness(null, site), false);
        assertEquals(2, hand);
        assertTrue(table.permits(block, pack.getStack(hand), pack));
        float delta = pack.getStack(hand).getMiningSpeedMultiplier(block) / block.getHardness(null, site) / 30;
        // Survival movement may take over for an arbitrary number of game
        // ticks. The next vanilla sample is a fresh cut at zero damage.
        for (int interrupted = 0; interrupted < 2; interrupted++) {
            for (int i = 0; i < 15; i++) assertEquals(STRIKE, table.next(block, pack, true, i * delta));
            assertFalse(table.fresh());
            for (int i = 0; i < 45; i++) assertEquals(APPROACH, table.next(block, pack, false, 0));
        }
        for (float damage = 0; damage < 1; damage += delta) {
            assertEquals(STRIKE, table.next(block, pack, true, damage));
        }
        assertEquals(COLLECT, table.next(Blocks.WATER.getDefaultState(), pack, false, 0));
        var claim = table.claim();
        assertEquals(PickupClaim.Result.APPROACH, claim.observe(table.pickupTicks(), 1, site.east(), false));
        for (int i = 0; i < 12; i++) {
            assertEquals(COLLECT, table.next(Blocks.WATER.getDefaultState(), pack, false, 0));
            assertSame(claim, table.claim());
            assertEquals(WAIT, claim.observe(table.pickupTicks(), 1, null, true));
        }
        assertEquals(COLLECTED, claim.observe(table.pickupTicks(), 2, null, true));
    }

    @Test void aLostRayCannotUseAnUnrelatedCrackToRenewTheWalk() {
        var block = Blocks.CRAFTING_TABLE.getDefaultState();
        for (int i = 0; i < 140; i++) assertEquals(APPROACH, table.next(block, pack, false, .9f));
        assertEquals(STALLED, table.next(block, pack, false, .9f));
    }

    @Test void aBlockedCornerDoesNotKeepRequestingTheSameCompletedApproach() {
        assertEquals(STALLED, furnace.approachResult(RouteExecutor.Status.STUCK));
        for (int i = 0; i < 5; i++) assertEquals(APPROACH, table.approachResult(RouteExecutor.Status.COMPLETE));
        assertEquals(STALLED, table.approachResult(RouteExecutor.Status.COMPLETE));
    }

    @Test void aDisplacedFurnaceSwingStillClaimsTheFollowingWaterborneDrop() {
        var block = Blocks.FURNACE.getDefaultState();
        pack.setStack(2, new ItemStack(Items.STONE_PICKAXE));
        assertEquals(STRIKE, furnace.next(block, pack, true, .98f));
        assertEquals(APPROACH, furnace.next(block, pack, false, 0));
        assertEquals(CONFIRM, furnace.approachResult(RouteExecutor.Status.STUCK));
        assertEquals(COLLECT, furnace.next(Blocks.WATER.getDefaultState(), pack, false, 0));
        var drop = site.east(2);
        assertEquals(PickupClaim.Result.APPROACH, furnace.claim().observe(furnace.pickupTicks(), 0, drop, false));
        assertEquals(drop, furnace.claim().target());
        assertEquals(COLLECT, furnace.next(Blocks.WATER.getDefaultState(), pack, false, 0));
        assertEquals(COLLECTED, furnace.claim().observe(furnace.pickupTicks(), 1, null, true));
    }

    @Test void aFailedApproachAfterASwingOnlyWaitsForSettlement() {
        var block = Blocks.CRAFTING_TABLE.getDefaultState();
        assertEquals(STRIKE, table.next(block, pack, true, .85f));
        assertEquals(APPROACH, table.next(block, pack, false, 0));
        assertEquals(CONFIRM, table.approachResult(RouteExecutor.Status.STUCK));
        assertEquals(CONFIRM, table.next(block, pack, true, .85f));
        assertEquals(CONFIRM, table.next(block, pack, false, 0));
        assertEquals(STALLED, table.next(block, pack, true, .95f));
    }

    @Test void capacityIsRequiredAtTheSwingAndCanBeReclaimedOnceAfterTheBreak() {
        var block = Blocks.FURNACE.getDefaultState();
        for (int i = 0; i < 36; i++) pack.setStack(i, new ItemStack(Items.STONE, 64));
        pack.setStack(1, new ItemStack(Items.STONE_PICKAXE));
        assertEquals(MAKE_ROOM, furnace.next(block, pack, true, 0));
        pack.removeStack(10);
        assertEquals(STRIKE, furnace.next(block, pack, true, 0));
        assertTrue(furnace.permits(block, pack.getStack(1), pack));
        pack.setStack(10, new ItemStack(Items.COBBLESTONE));
        assertFalse(furnace.permits(block, pack.getStack(1), pack));
        assertEquals(MAKE_ROOM, furnace.next(Blocks.AIR.getDefaultState(), pack, false, 0));
        var claim = furnace.claim();
        pack.setStack(10, new ItemStack(Items.FURNACE));
        assertEquals(COLLECT, furnace.next(Blocks.AIR.getDefaultState(), pack, false, 0));
        assertSame(claim, furnace.claim());
        assertEquals(COLLECTED, claim.observe(furnace.pickupTicks(), pack.count(Items.FURNACE), null, true));
    }

    @Test void noSafeClearDoesNotTriggerMoreThrowsOrExpireAVisibleClaim() {
        for (int i = 0; i < 36; i++) pack.setStack(i, new ItemStack(Items.DIAMOND, 64));
        var block = Blocks.CRAFTING_TABLE.getDefaultState();
        assertEquals(MAKE_ROOM, table.next(block, pack, true, 0));
        assertEquals(FULL, table.next(block, pack, true, 0));
        var other = new WorkstationRecovery(site, Items.CRAFTING_TABLE, 1);
        pack.setStack(23, new ItemStack(Items.CRAFTING_TABLE));
        assertEquals(STRIKE, other.next(block, pack, true, .9f), "One matching slot is sufficient");
        pack.setStack(23, new ItemStack(Items.DIAMOND));
        assertEquals(MAKE_ROOM, other.next(Blocks.WATER.getDefaultState(), pack, false, 0));
        assertEquals(FULL, other.next(Blocks.WATER.getDefaultState(), pack, false, 0));
        assertEquals(1, other.pickupTicks());
    }

    @Test void aMatchingPickupBeforeTheBreakCannotSettleIt() {
        var block = Blocks.CRAFTING_TABLE.getDefaultState();
        assertEquals(APPROACH, table.next(block, pack, false, 0));
        pack.setStack(1, new ItemStack(Items.CRAFTING_TABLE, 2));
        assertEquals(STRIKE, table.next(block, pack, true, 0));
        assertEquals(COLLECT, table.next(Blocks.AIR.getDefaultState(), pack, false, 0));
        assertEquals(WAIT, table.claim().observe(table.pickupTicks(), 2, null, true));
        assertEquals(COLLECTED, table.claim().observe(table.pickupTicks(), 3, null, true));
    }

    @Test void theLastSwingCanStillProduceADropAfterTheStrikeBudget() {
        var block = Blocks.CRAFTING_TABLE.getDefaultState();
        for (int i = 0; i < 140; i++) assertEquals(STRIKE, table.next(block, pack, true, (i % 40) / 75f));
        for (int i = 20; i < 75; i++) assertEquals(STRIKE, table.next(block, pack, true, i / 75f));
        assertEquals(CONFIRM, table.next(block, pack, true, 0));
        assertEquals(COLLECT, table.next(Blocks.AIR.getDefaultState(), pack, false, 0));
        assertEquals(WAIT, table.claim().observe(table.pickupTicks(), 1, null, true));
        assertEquals(CHANGED, table.next(block, pack, true, 0), "Never strike a replacement after a break");
    }

    @Test void frozenOrRepeatedlyLostDamageCannotRenewAnAttemptForever() {
        var block = Blocks.CRAFTING_TABLE.getDefaultState();
        for (int pattern = 0; pattern < 3; pattern++) {
            var job = new WorkstationRecovery(site, Items.CRAFTING_TABLE, 0);
            int i = 0;
            WorkstationRecovery.Step step;
            do {
                float damage = pattern == 0 ? .4f : pattern == 1 ? i % 2 * .05f : i / 500f;
                step = job.next(block, pack, true, damage);
                assertTrue(++i < (pattern == 0 ? 50 : 230));
            } while (step == STRIKE || step == CONFIRM);
            assertEquals(STALLED, step);
        }
    }

    @Test void furnaceNeedsARealPickAndChecksTheHandAtContact() {
        var block = Blocks.FURNACE.getDefaultState();
        pack.setStack(2, new ItemStack(Items.RAW_IRON));
        pack.setStack(12, new ItemStack(Items.WOODEN_PICKAXE));
        assertEquals(PREPARE_PICK, furnace.next(block, pack, true, 0));
        assertFalse(furnace.fresh());
        assertTrue(furnace.takeSwap());
        assertFalse(furnace.takeSwap());
        pack.setStack(6, pack.removeStack(12));
        int hand = Motor.miningSlot(pack, 2, block, block.getHardness(null, site), false);
        assertEquals(6, hand);
        assertFalse(furnace.permits(block, pack.getStack(2), pack));
        assertTrue(furnace.permits(block, pack.getStack(hand), pack));
        assertEquals(STRIKE, furnace.next(block, pack, true, 0));
        pack.removeStack(6); // The last pick can break on the same tick.
        assertEquals(CONFIRM, furnace.next(block, pack, true, 0));
        assertEquals(COLLECT, furnace.next(Blocks.AIR.getDefaultState(), pack, false, 0));
        assertEquals(COLLECTED, furnace.claim().observe(furnace.pickupTicks(), 1, null, true));
    }

    @Test void offhandOrFailedSwapDoesNotAuthorizeAFurnaceCut() {
        var block = Blocks.FURNACE.getDefaultState();
        pack.setStack(40, new ItemStack(Items.STONE_PICKAXE));
        var without = new WorkstationRecovery(site, Items.FURNACE, 0);
        assertEquals(NO_TOOL, without.next(block, pack, true, 0));
        pack.setStack(10, new ItemStack(Items.STONE_PICKAXE));
        assertEquals(PREPARE_PICK, furnace.next(block, pack, true, 0));
        assertEquals(NO_TOOL, furnace.next(block, pack, true, 0));
        assertEquals(CHANGED, table.next(block, pack, true, 0));
    }

    @Test void uncollectedLateDropHasItsOwnFiniteObservationWindow() {
        var block = Blocks.FURNACE.getDefaultState();
        pack.setStack(1, new ItemStack(Items.STONE_PICKAXE));
        for (int i = 0; i < 140; i++) assertEquals(APPROACH, furnace.next(block, pack, false, 0));
        assertEquals(STRIKE, furnace.next(block, pack, true, 0));
        for (int i = 0; i <= 91; i++) {
            assertEquals(COLLECT, furnace.next(Blocks.AIR.getDefaultState(), pack, false, 0));
            assertEquals(i <= 90 ? PickupClaim.Result.APPROACH : EXPIRED, furnace.claim().observe(furnace.pickupTicks(), 0, site, false));
        }
    }
}
