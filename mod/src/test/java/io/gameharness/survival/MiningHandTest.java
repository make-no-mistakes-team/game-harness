package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class MiningHandTest {
    private final SimpleInventory pack = new SimpleInventory(41);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private int choose(int selected, Block contact, boolean continuing) {
        var state = contact.getDefaultState();
        return Motor.miningSlot(pack, selected, state, state.getHardness(null, BlockPos.ORIGIN), continuing);
    }

    @Test void staleCrosshairAndInstantMasksNeverPreferAnEmptyOrDisposableFirstSlot() {
        pack.setStack(6, new ItemStack(Items.WOODEN_PICKAXE));
        assertEquals(-1, choose(6, Blocks.AIR, false));
        assertEquals(-1, choose(6, Blocks.WATER, false));
        assertEquals(-1, choose(6, Blocks.BEDROCK, false));
        assertEquals(6, choose(6, Blocks.SHORT_GRASS, false));
    }

    @Test void deliberateCutsKeepEquivalentToolsButSwitchForAnActualMiningAdvantage() {
        pack.setStack(0, new ItemStack(Items.STONE_PICKAXE));
        pack.setStack(6, new ItemStack(Items.STONE_PICKAXE));
        pack.setStack(3, new ItemStack(Items.STONE_SHOVEL));
        assertEquals(6, choose(6, Blocks.STONE, false));
        assertEquals(3, choose(6, Blocks.DIRT, false));
        assertEquals(0, choose(3, Blocks.STONE, false));
    }

    @Test void aSwordWithoutAnAxeGivesWayOnceAcrossATableAndLogs() {
        pack.setStack(5, new ItemStack(Items.STONE_SWORD));
        pack.setStack(12, new ItemStack(Items.IRON_AXE));
        int hand = choose(5, Blocks.CRAFTING_TABLE, false);
        assertTrue(pack.getStack(hand).isEmpty());
        for (int i = 0; i < 3; i++) assertEquals(hand, choose(hand, Blocks.OAK_LOG, false));
        assertTrue(pack.getStack(choose(5, Blocks.OAK_LOG, false)).isEmpty());
        assertTrue(Motor.weaponScore(pack.getStack(5)) > Motor.weaponScore(pack.getStack(hand)));
        assertEquals(5, choose(hand, Blocks.COBWEB, false));
        pack.setStack(7, pack.removeStack(12));
        assertEquals(7, choose(5, Blocks.CRAFTING_TABLE, false));
        assertEquals(7, choose(5, Blocks.OAK_LOG, false));
    }

    @Test void switchingOffAPickUsesTheFreeHandOrRubbleBeforeAWorkbenchOrMeal() {
        pack.setStack(0, new ItemStack(Items.CRAFTING_TABLE));
        pack.setStack(1, new ItemStack(Items.COOKED_CHICKEN));
        pack.setStack(2, new ItemStack(Items.DIRT));
        pack.setStack(8, new ItemStack(Items.STONE_PICKAXE));
        assertTrue(pack.getStack(choose(8, Blocks.DIRT, false)).isEmpty());
        for (int i = 3; i < 8; i++) pack.setStack(i, new ItemStack(Items.OAK_LOG));
        assertEquals(2, choose(8, Blocks.DIRT, false));
        assertEquals(0, choose(0, Blocks.DIRT, true), "do not reset a swing");
        assertTrue(pack.getStack(choose(0, Blocks.DIRT, false)).isEmpty()
            || choose(0, Blocks.DIRT, false) == 2, "put away crafting table before digging dirt");
        assertEquals(8, choose(2, Blocks.STONE, false));
    }

    @Test void fullBeltSpendsNoPickDurabilityOnDirtAndNeverShufflesMidCut() {
        for (int i = 0; i < 9; i++) pack.setStack(i, new ItemStack(Items.WOODEN_PICKAXE));
        assertEquals(5, choose(5, Blocks.DIRT, false));
        pack.setStack(7, new ItemStack(Items.COBBLESTONE));
        assertEquals(5, choose(5, Blocks.DIRT, true), "picking up rubble should not reset progress");
        assertEquals(7, choose(5, Blocks.DIRT, false));
        assertEquals(7, choose(7, Blocks.DIRT, false));
        pack.setStack(2, new ItemStack(Items.STONE_SHOVEL));
        assertEquals(7, choose(7, Blocks.DIRT, true));
        assertEquals(2, choose(7, Blocks.DIRT, false));
    }

    @Test void routineLeafCutsSaveTheSwordWithoutSlowingAnEscapeOrRestartingAHit() {
        var leaves = Blocks.OAK_LEAVES.getDefaultState();
        float hardness = leaves.getHardness(null, BlockPos.ORIGIN);
        pack.setStack(2, new ItemStack(Items.STONE_SWORD));
        pack.setStack(6, new ItemStack(Items.COBBLED_DEEPSLATE));
        assertEquals(2, Motor.miningSlot(pack, 6, leaves, hardness, false, HeldMining.Purpose.UNBURY));
        assertEquals(2, Motor.miningSlot(pack, 6, leaves, hardness, false, HeldMining.Purpose.ROUTE));
        assertEquals(6, Motor.miningSlot(pack, 6, leaves, hardness, false, HeldMining.Purpose.HARVEST));
        assertEquals(2, Motor.miningSlot(pack, 2, leaves, hardness, true, HeldMining.Purpose.HARVEST));
        assertTrue(pack.getStack(Motor.miningSlot(pack, 2, leaves, hardness, false, HeldMining.Purpose.HARVEST)).isEmpty());
        pack.setStack(7, new ItemStack(Items.STONE_HOE));
        assertEquals(7, Motor.miningSlot(pack, 6, leaves, hardness, false, HeldMining.Purpose.HARVEST));
        pack.setStack(8, new ItemStack(Items.SHEARS));
        assertEquals(8, Motor.miningSlot(pack, 6, leaves, hardness, false, HeldMining.Purpose.HARVEST));
    }

    @Test void wearingAWeaponAndHoldingAnItemThatDoesNotWearAreDifferentTies() {
        pack.setStack(4, new ItemStack(Items.WOODEN_SWORD));
        pack.setStack(5, new ItemStack(Items.BOW));
        assertEquals(5, choose(5, Blocks.OAK_LOG, false));
        assertTrue(pack.getStack(choose(4, Blocks.DIRT, false)).isEmpty());
        assertEquals(4, choose(4, Blocks.STONE, true), "no tie swap on an ongoing clearance cut");
        pack.setStack(7, new ItemStack(Items.WOODEN_PICKAXE));
        assertEquals(7, choose(4, Blocks.STONE, true), "switch for a newly possible harvest");
    }

    @Test void scarceIronStillHarvestsDiamondsAndStoneDoesTheBulkCuts() {
        var iron = new ItemStack(Items.IRON_PICKAXE);
        iron.setDamage(iron.getMaxDamage() - 3);
        pack.setStack(1, iron);
        pack.setStack(7, new ItemStack(Items.STONE_PICKAXE));
        assertEquals(7, choose(1, Blocks.COBBLESTONE, false));
        assertEquals(1, choose(7, Blocks.DIAMOND_ORE, false));
        assertEquals(1, choose(7, Blocks.DIAMOND_ORE, true));
    }

    @Test
    void onlyACompletedLocalCutIsPublishedAtTheNextAgentTick() {
        var cuts = new Motor.CutHistory();
        var cell = new BlockPos.Mutable(2, 31, 4);
        cuts.beginTick(430);
        cuts.beginTick(431);
        assertNull(cuts.lastBlock());
        cuts.confirm(cell);
        cell.move(Direction.UP);
        cuts.beginTick(432);
        assertEquals(new BlockPos(2, 31, 4), cuts.lastBlock());
        cuts.beginTick(433);
        assertEquals(432, cuts.lastTick());
        cuts.confirm(cell);
        cuts.reset();
        cuts.beginTick(500);
        assertNull(cuts.lastBlock());
        assertEquals(-1, cuts.lastTick());
    }

    @Test
    void aimingOrWaitingForUseCannotCommitAScaffoldOrTorchSwap() {
        BlockPos support = new BlockPos(-1, 21, 3);
        var ray = new BlockHitResult(Vec3d.ofCenter(support), Direction.UP, support, false);
        assertNull(Motor.readyPlacement(null, support, Direction.UP, 0, false));
        assertNull(Motor.readyPlacement(ray, support.east(), Direction.UP, 0, false));
        assertNull(Motor.readyPlacement(ray, support, Direction.EAST, 0, false));
        assertNull(Motor.readyPlacement(ray, support, Direction.UP, 1, false));
        assertNull(Motor.readyPlacement(ray, support, Direction.UP, 0, true));
        assertSame(ray, Motor.readyPlacement(ray, support, Direction.UP, 0, false));
    }

    @Test
    void bucketRequiresExactSourceOrPourFace() {
        BlockPos source = new BlockPos(4, 20, 1);
        var ray = new BlockHitResult(Vec3d.ofCenter(source), Direction.UP, source, false);
        assertTrue(Motor.matchesBucketHit(ray, source, true, true));
        assertFalse(Motor.matchesBucketHit(ray, source, true, false));
        assertFalse(Motor.matchesBucketHit(ray, source.east(), true, true));
        assertTrue(Motor.matchesBucketHit(ray, source.up(), false, false));
        assertFalse(Motor.matchesBucketHit(ray, source.east(), false, false));
        var miss = BlockHitResult.createMissed(Vec3d.ofCenter(source), Direction.UP, source);
        assertFalse(Motor.matchesBucketHit(miss, source, true, true));
    }
}
