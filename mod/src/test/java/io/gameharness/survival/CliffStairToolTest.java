package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Set;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class CliffStairToolTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static final BlockPos FEET = BlockPos.ORIGIN;
    private static final BlockPos FRONT = FEET.north().down();
    private static final BlockPos SIDE = FEET.east().down();
    private final BlockState diamond = Blocks.DEEPSLATE_DIAMOND_ORE.getDefaultState();
    private final BlockState stone = Blocks.STONE.getDefaultState();
    private final BlockState air = Blocks.AIR.getDefaultState();
    private final SimpleInventory pack = new SimpleInventory(41);
    private final Perception sight = new Perception(null, false);
    private final HashMap<BlockPos, BlockState> column = new HashMap<>();
    private final SafeDescent.StairView stairs = new SafeDescent.StairView(
        p -> column.getOrDefault(p, Blocks.BEDROCK.getDefaultState()), sight, pack);

    private void tread(BlockPos step, BlockState body) {
        column.put(step, body);
        column.put(step.up(), air);
        column.put(step.up(2), air);
        sight.recordObserved(step.down(), stone, false);
    }

    private SafeDescent.StairChoice next() {
        return stairs.choose(FEET, Direction.NORTH, Set.of(), null, -12);
    }

    @Test void turnBeforeTheFirstRefusedCutEvenIfTheOreIsBelowTwoOrdinaryBlocks() {
        pack.setStack(0, new ItemStack(Items.STONE_PICKAXE));
        tread(FRONT, diamond);
        column.put(FRONT.up(), stone);
        column.put(FRONT.up(2), stone);
        tread(SIDE, air);
        var choice = next();
        assertEquals(SIDE, choice.step());
        assertEquals(Direction.EAST, choice.heading());
        assertNull(choice.missing());
        assertNull(stairs.missingTool(FEET, SIDE));
        assertEquals(diamond, column.get(FRONT));
        // The rejected ore never becomes an attack. A real landing is still required.
        sight.recordObserved(SIDE.down(), Blocks.WATER.getDefaultState(), false);
        assertNotEquals(SIDE, next().step());
        sight.recordObserved(SIDE.down(), stone, false);
        assertNotEquals(SIDE, stairs.choose(FEET, Direction.NORTH, Set.of(SIDE), null, -12).step());
        assertNotEquals(SIDE, stairs.choose(FEET, Direction.NORTH, Set.of(), SIDE, -12).step());
    }

    @Test void anUnusableColumnRefusesImmediatelyAndOnlyAHotbarUpgradeReopensIt() {
        pack.setStack(0, new ItemStack(Items.STONE_PICKAXE));
        tread(FRONT, stone);
        column.put(FRONT.up(), diamond); // also blocks the same-height fallback
        for (int tick = 0; tick <= 181; tick++) {
            if (tick == 30) pack.setStack(40, new ItemStack(Items.IRON_PICKAXE));
            if (tick == 70) pack.setStack(11, new ItemStack(Items.IRON_PICKAXE));
            var refused = next();
            assertNull(refused.step(), "waiting cannot make an unsuitable cut safe");
            assertEquals(diamond, refused.missing());
            assertEquals(tick >= 70, stairs.canStage(refused, false));
            assertFalse(stairs.canStage(refused, true));
        }
        pack.setStack(8, pack.removeStack(11));
        assertEquals(FRONT, next().step());
        assertNull(stairs.missingTool(FEET, FRONT));
        assertTrue(HeldMining.permits(diamond, pack.getStack(8), HeldMining.Purpose.ORDINARY, FEET, FRONT.up()));
    }

    @Test void lostToolOrNewlyRevealedOreForcesARecheckWithoutPermanentlyBanningTheStep() {
        pack.setStack(0, new ItemStack(Items.STONE_PICKAXE));
        tread(FRONT, stone);
        tread(SIDE, air);
        var active = next().step();
        assertEquals(FRONT, active);
        column.put(FRONT.up(2), Blocks.GOLD_ORE.getDefaultState());
        assertNotNull(stairs.missingTool(FEET, active));
        assertEquals(SIDE, next().step());
        pack.setStack(1, new ItemStack(Items.IRON_PICKAXE));
        assertNull(stairs.missingTool(FEET, active));
        assertEquals(FRONT, next().step());
        pack.removeStack(1);
        assertNotNull(stairs.missingTool(FEET, active));
        assertEquals(SIDE, next().step());
        column.put(FRONT.up(2), Blocks.IRON_ORE.getDefaultState());
        assertEquals(FRONT, next().step());
    }

    @Test void flatTurnChecksItsHeadroomButLeavesAnOreCeilingAndSolidFloorIntact() {
        pack.setStack(0, new ItemStack(Items.STONE_PICKAXE));
        tread(FRONT, diamond);
        var flat = FRONT.up();
        column.put(flat.up(), Blocks.OBSIDIAN.getDefaultState());
        assertNull(next().step());
        column.put(flat.up(), air);
        column.put(flat.up(2), diamond);
        assertEquals(flat, next().step());
        assertEquals(flat.up().getY(), SafeDescent.StairView.topY(FEET, flat));
        assertNull(stairs.missingTool(FEET, flat));
        assertEquals(diamond, column.get(flat.down()));
        assertEquals(diamond, column.get(flat.up(2)));
    }
}
