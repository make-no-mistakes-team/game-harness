package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class CutToolTest {
    private final CutTool cut = new CutTool();
    private final SimpleInventory pack = new SimpleInventory(41);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void swapStoneInBeforeExcavatingAndAgainAfterToolsBreakOrLeaveTheBelt() {
        var rock = Blocks.DEEPSLATE.getDefaultState();
        var at = BlockPos.ORIGIN;
        pack.setStack(2, new ItemStack(Items.WATER_BUCKET));
        pack.setStack(5, new ItemStack(Items.WOODEN_PICKAXE));
        pack.setStack(21, new ItemStack(Items.STONE_PICKAXE));
        pack.setStack(26, new ItemStack(Items.IRON_PICKAXE));
        for (int i = 0; i < 3; i++) {
            assertEquals(CutTool.Choice.STAGE, cut.prepare(pack, rock, at, wants -> {
                assertTrue(wants.test(pack.getStack(21)));
                assertFalse(wants.test(pack.getStack(26)));
                return true;
            }));
            pack.setStack(3, pack.removeStack(21));
            assertEquals(CutTool.Choice.READY, cut.prepare(pack, rock, at, wants -> fail("already equipped")));
            pack.setStack(21, pack.removeStack(3));
            pack.setStack(2, new ItemStack(Items.BUCKET));
            pack.removeStack(5);
        }
    }

    @Test void absentPickAndFailedSwapsDoNotAuthorizeBucketMining() {
        pack.setStack(1, new ItemStack(Items.BUCKET));
        pack.setStack(40, new ItemStack(Items.IRON_PICKAXE));
        var rock = Blocks.DEEPSLATE.getDefaultState();
        var at = BlockPos.ORIGIN;
        assertEquals(CutTool.Choice.MISSING, cut.prepare(pack, rock, at, wants -> fail("off hand")));
        pack.setStack(14, new ItemStack(Items.STONE_PICKAXE));
        for (int i = 0; i < 10; i++) assertEquals(i < 2 ? CutTool.Choice.STAGE : CutTool.Choice.MISSING,
            cut.prepare(pack, rock, at, wants -> true));
        pack.setStack(0, pack.removeStack(14));
        assertEquals(CutTool.Choice.MISSING, cut.prepare(pack, Blocks.DIAMOND_ORE.getDefaultState(), at, wants -> true));
        assertEquals(CutTool.Choice.READY, cut.prepare(pack, Blocks.TORCH.getDefaultState(), at, wants -> fail("torch")));
    }
}
