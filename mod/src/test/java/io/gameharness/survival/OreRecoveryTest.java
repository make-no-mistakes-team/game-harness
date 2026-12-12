package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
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
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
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
        assertTrue(drops.pursue());
        BlockPos landing = feet.east(2).north();
        Vec3d aim = drops.aim(feet.getY(), 92, landing.down()::equals);
        assertEquals(Vec3d.ofBottomCenter(landing), aim);
        assertEquals(landing, drops.stance(aim, feet, landing::equals));
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 5));
        drops.reconcile(pack, aim, 107);
        assertFalse(drops.pursue());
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
        assertTrue(drops.pursue());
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
        assertEquals(Vec3d.ofBottomCenter(BlockPos.ORIGIN), drops.aim(0, 61, p -> false));
    }

    @Test
    void aBlockedPocketAllowsAReachableNeighbourButNoBlindStepOrEndlessChase() {
        var feet = BlockPos.ORIGIN;
        var cut = feet.east(3);
        Vec3d aim = Vec3d.ofBottomCenter(cut);
        var drops = new OreRecovery();
        assertNull(drops.stance(aim, feet, p -> false));
        assertEquals(feet.east(), drops.stance(aim, feet, feet.east()::equals));
        Set<BlockPos> ledges = Set.of(cut.west(), cut.east());
        assertEquals(cut.west(), drops.stance(aim, feet, ledges::contains));
        drops.unreachable(cut.west());
        assertEquals(cut.east(), drops.stance(aim, feet, ledges::contains));
        for (int i = 0; i < 8; i++) drops.confirm(COAL, cut.up(i % 2).north(i / 2), i * 30, 0);
        for (int i = 0; i < 120; i++) drops.pursue();
        assertNull(drops.first());
        drops.confirm(DIAMOND, cut, 400, 0);
        assertTrue(drops.pursue());
        drops.reconcile(new SimpleInventory(41), aim, 1400);
        assertNull(drops.first());
    }
}
