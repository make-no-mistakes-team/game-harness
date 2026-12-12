package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class OreRecoveryTest {
    @BeforeAll
    static void bootstrapItems() {
        VanillaTags.load();
    }

    @Test
    void ceilingBurstLooksDownAndWalksForTheRestEvenAfterTheFirstPickupMeetsQuota() {
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var feet = BlockPos.ORIGIN;
        var overhead = feet.east(2).up(3);
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 2));
        pack.setStack(1, new ItemStack(Items.IRON_INGOT, 8));
        drops.confirm(IRON, overhead, 30, 2);
        drops.confirm(IRON, overhead.north(), 60, 2);
        drops.confirm(IRON, overhead.north().up(), 90, 2);
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 3));
        drops.reconcile(pack, Vec3d.ofBottomCenter(feet), 91);
        assertEquals(overhead.north(), drops.first().pos());
        assertTrue(drops.pursue(feet, 0, 91));
        BlockPos landing = feet.east(2).north();
        Vec3d aim = drops.aim(feet.getY(), 92, landing.down()::equals);
        assertEquals(Vec3d.ofBottomCenter(landing), aim);
        assertTrue(drops.contact(aim, p -> true).isSatisfied(2, 0, -1));
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 5));
        drops.reconcile(pack, aim, 107);
        assertNull(drops.first());
    }

    @Test
    void replacementPickAndNewDepositCannotEraseEarlierCutsOrInflateTheReceipt() {
        var drops = new OreRecovery();
        var face = new MiningFace();
        var pack = new SimpleInventory(41);
        pack.setStack(0, new ItemStack(Items.IRON_INGOT, 2));
        var first = new BlockPos(-2, 8, 3);
        for (int i = 0; i < 3; i++) {
            var pos = first.south(i);
            int tick = i * 32;
            face.request(pos, IRON, pos, IRON, tick, 0);
            assertTrue(face.confirm(pos, tick + 30));
            drops.confirm(face.vein(), pos, tick + 30, 0);
        }
        face.replacingPick(95);
        face.endTask();
        face.expire(225);
        assertTrue(face.connected(first.south(3)));
        assertFalse(face.connected(first.east(5)));
        assertTrue(drops.pursue(first, 0, 225));
        var second = first.east(5);
        for (int i = 0; i < 7; i++) drops.confirm(IRON, second.south(i % 3).up(i / 3), 240 + i * 30, 0);
        pack.setStack(2, new ItemStack(Items.RAW_IRON, 7));
        drops.reconcile(pack, Vec3d.ofBottomCenter(second.south()), 445);
        assertEquals(first, drops.first().pos());
        int raw = pack.count(OreRecovery.drop(IRON));
        assertEquals("partial", OreRecovery.outcome(0, raw, 9));
        assertEquals("failed", OreRecovery.outcome(7, raw, 9));
        pack.setStack(2, new ItemStack(Items.RAW_IRON, 10));
        drops.reconcile(pack, Vec3d.ofBottomCenter(first.south()), 465);
        assertNull(drops.first());
        assertEquals("completed", OreRecovery.outcome(0, pack.count(OreRecovery.drop(IRON)), 9));
    }

    @Test
    void onlyMatchingLocalSightingsOverrideTheLandingAndOcclusionDoesNotRetargetImmediately() {
        var drops = new OreRecovery();
        var cut = BlockPos.ORIGIN.up(2);
        drops.confirm(IRON, cut, 30, 0);
        var seen = new Vec3d(1.3, 0, -.2);
        assertFalse(drops.observe(Items.DIAMOND, 1, seen, 31));
        assertFalse(drops.observe(Items.IRON_INGOT, 2, seen, 31));
        assertFalse(drops.observe(Items.RAW_IRON, 3, seen.add(5, 0, 0), 32));
        assertTrue(drops.observe(Items.RAW_IRON, 4, seen, 33));
        assertFalse(drops.observe(Items.RAW_IRON, 5, seen.add(1, 0, 0), 35));
        assertEquals(seen, drops.aim(0, 39, p -> false));
        assertEquals(seen, drops.aim(0, 135, p -> false));
        assertEquals(Vec3d.ofBottomCenter(BlockPos.ORIGIN), drops.aim(0, 300, p -> false));
    }

    @Test
    void aBlockedPocketAllowsAReachableNeighbourButNoBlindStepOrEndlessChase() {
        var feet = BlockPos.ORIGIN;
        var cut = feet.east(3);
        Vec3d aim = Vec3d.ofBottomCenter(cut);
        var drops = new OreRecovery();
        drops.confirm(IRON, cut, 0, 0);
        var goal = drops.contact(aim, p -> true);
        assertFalse(goal.isSatisfied(1, 0, 0));
        assertFalse(goal.isSatisfied(2, 1, 0));
        assertTrue(goal.isSatisfied(2, 0, 0));
        for (int tick = 0; tick < 25; tick++) drops.inspect(feet.east(2));
        assertFalse(goal.isSatisfied(2, 0, 0));
        assertTrue(goal.isSatisfied(4, 0, 0));
        assertFalse(drops.contact(aim, p -> false).isSatisfied(4, 0, 0));
        for (int tick = 1; tick < 300; tick++) drops.pursue(feet.east(tick % 2), 0, tick);
        assertNull(drops.first(), "Pacing between two launch cells must not buy another retry");
    }

    @Test
    void eightOverheadCutsSurviveOcclusionToolReplacementAndProgressBeyondTheOldSharedBudget() {
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var ore = new BlockPos(108, 18, 19);
        for (int i = 0; i < 8; i++) drops.confirm(IRON, ore.add(-(i & 1), i >> 2, -(i >> 1 & 1)), i * 31, 0);
        var landing = Vec3d.ofBottomCenter(ore);
        assertTrue(drops.observe(Items.RAW_IRON, 9, landing, 245));
        for (int tick = 245; tick < 425; tick++) {
            assertTrue(drops.pursue(ore.south(5 - (tick - 245) / 60).down(), 0, tick));
        }
        drops.reconcile(pack, landing.add(0, -1, 3), 800);
        assertEquals(ore, drops.first().pos());
        for (int tick = 800; tick < 930; tick++) {
            assertTrue(drops.pursue(ore.south(2), (tick - 800) / 60, tick));
        }
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 8));
        drops.reconcile(pack, landing, 930);
        assertNull(drops.first());
    }

    @Test
    void abandoningOneInaccessibleCutDoesNotEraseAnotherLandingOrItsLastSighting() {
        var drops = new OreRecovery();
        var ore = BlockPos.ORIGIN;
        var other = ore.east(5).up(2);
        drops.confirm(IRON, ore, 0, 0);
        drops.confirm(IRON, other, 30, 0);
        var seen = Vec3d.ofBottomCenter(other.north());
        assertTrue(drops.observe(Items.RAW_IRON, 10, seen, 31));
        drops.abandonFirst();
        assertEquals(seen, drops.aim(0, 55, p -> false));
        drops.reconcile(new SimpleInventory(41), seen, 6100);
        assertNull(drops.first());
    }

    @Test
    void pickupCanOpenHeadroomThenReachAnElevatedPocketWithoutExcavatingItsSupport() {
        var drops = new OreRecovery();
        var feet = BlockPos.ORIGIN;
        var ore = feet.east(3).up(2);
        drops.confirm(IRON, ore, 0, 0);
        var goal = drops.contact(Vec3d.ofBottomCenter(ore), p -> true);
        var sight = new Perception(null, false);
        for (int x = 0; x < 3; x++) {
            var cell = feet.east(x);
            sight.recordObserved(cell.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(cell, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(cell.up(), Blocks.AIR.getDefaultState(), false);
        }
        var lintel = feet.east().up();
        sight.recordObserved(lintel, Blocks.DIRT.getDefaultState(), false);
        var plan = new Pathfinder().search(sight, null, feet, goal, Pathfinder.Options.access(0));
        assertTrue(plan.complete());
        assertEquals(List.of(lintel), plan.steps().getFirst().toBreak());
        assertEquals(feet.east(2), plan.bestNode());
        sight.recordObserved(lintel.up(), Blocks.GRAVEL.getDefaultState(), false);
        assertFalse(new Pathfinder().search(sight, null, feet, goal, Pathfinder.Options.access(0)).complete());
    }
}
