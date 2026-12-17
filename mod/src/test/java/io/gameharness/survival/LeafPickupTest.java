package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.block.Blocks;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class LeafPickupTest {
    private static final BlockPos FEET = BlockPos.ORIGIN;
    private static final Box BODY = new Box(.2, 0, .2, .8, 1.8, .8);
    private static final BlockPos LEAF = FEET.east(2).up(2);
    private static final Box DROP = new Box(2.375, 3, .375, 2.625, 3.25, .625);

    @Test void aSecondLayerIsNotPermissionToStripMoreLeaves() {
        BlockPos near = LEAF.west();
        CanopyExit.Probe shelf = p -> p.equals(near) || p.equals(near.down()) || p.equals(LEAF.down())
            ? CanopyExit.Cell.LEAF : clearing(p);
        assertEquals(near, LeafPickup.landing(FEET, BODY, DROP.offset(-1, 0, 0), near, true, shelf));
        assertNull(LeafPickup.landing(FEET, BODY, DROP, LEAF, true, shelf));
    }

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void logsAndWetLeavesAreNotDisposableSupports() {
        var leaves = Blocks.OAK_LEAVES.getDefaultState();
        assertTrue(CanopyExit.dryLeaf(leaves));
        assertFalse(CanopyExit.dryLeaf(leaves.with(net.minecraft.state.property.Properties.WATERLOGGED, true)));
        assertFalse(CanopyExit.dryLeaf(Blocks.OAK_LOG.getDefaultState()));
        assertFalse(CanopyExit.dryLeaf(null));
    }

    private static CanopyExit.Cell clearing(BlockPos pos) {
        if (pos.equals(LEAF)) return CanopyExit.Cell.LEAF;
        return pos.getY() == -1 ? CanopyExit.Cell.GROUND : CanopyExit.Cell.OPEN;
    }

    @Test void cutOnlyTheSettledStacksSupportAndRequireAWalkableDropDestination() {
        assertEquals(LEAF.down(2), LeafPickup.landing(FEET, BODY, DROP, LEAF, true, LeafPickupTest::clearing));
        assertNull(LeafPickup.landing(FEET, BODY, DROP, LEAF, false, LeafPickupTest::clearing));
        assertNull(LeafPickup.landing(FEET, BODY, DROP.offset(0, .3, 0), LEAF, true, LeafPickupTest::clearing));
        assertNull(LeafPickup.landing(FEET, BODY, DROP.offset(.45, 0, 0), LEAF, true, LeafPickupTest::clearing));
        assertNull(LeafPickup.landing(FEET, BODY, DROP, LEAF, true,
            p -> p.equals(LEAF) ? CanopyExit.Cell.GROUND : clearing(p)));
        for (BlockPos unsafe : new BlockPos[]{LEAF.down(), LEAF.down(2), LEAF.down(3), FEET.east().down(), FEET.east().up()}) {
            assertNull(LeafPickup.landing(FEET, BODY, DROP, LEAF, true,
                p -> p.equals(unsafe) ? CanopyExit.Cell.BLOCKED : clearing(p)));
        }
        assertNull(LeafPickup.landing(FEET, BODY, DROP, LEAF, true,
            p -> p.equals(LEAF.down(3)) ? CanopyExit.Cell.OPEN : clearing(p)));
    }

    @Test void noCutUnderHeelsOrWithinVanillaPickupRange() {
        BlockPos side = FEET.east();
        Box low = DROP.offset(-1, -2, 0);
        assertTrue(LeafPickup.touching(BODY, low));
        assertNull(LeafPickup.landing(FEET, BODY, low, side, true,
            p -> p.equals(side) ? CanopyExit.Cell.LEAF : clearing(p)));
        assertNull(LeafPickup.landing(FEET, BODY.offset(.4, 0, 0), low.offset(0, -1, 0), side.down(), true,
            p -> p.equals(side.down()) ? CanopyExit.Cell.LEAF : clearing(p)));
        assertEquals(FEET.east(2), LeafPickup.landing(FEET, BODY, low.offset(1, 0, 0), side.east(), true,
            p -> p.equals(side.east()) ? CanopyExit.Cell.LEAF : clearing(p)));
    }

    @Test void anObservedDiagonalApproachMustNotCrossAnOpenCorner() {
        BlockPos leaf = LEAF.north(2);
        Box stack = DROP.offset(0, 0, -2);
        CanopyExit.Probe path = p -> p.equals(leaf) ? CanopyExit.Cell.LEAF : clearing(p);
        assertEquals(leaf.down(2), LeafPickup.landing(FEET, BODY, stack, leaf, true, path));
        assertNull(LeafPickup.landing(FEET, BODY, stack, leaf, true,
            p -> p.equals(FEET.north().down()) ? CanopyExit.Cell.OPEN : path.at(p)));
    }

    @Test void losingTheDropCannotAuthorizeAnotherSwingOrClaimSuccess() {
        var pickup = new LeafPickup(3, Items.OAK_LOG, LEAF, 7, 1);
        assertEquals(LeafPickup.Action.CUT, pickup.next(1, 7, false, LEAF.up(), false));
        assertEquals(LeafPickup.Action.RELEASE, pickup.next(2, 7, false, null, false));
        var resumed = new LeafPickup(3, Items.OAK_LOG, LEAF, 7, 9);
        assertEquals(LeafPickup.Action.CUT, resumed.next(9, 7, false, LEAF.up(), false));
        assertEquals(LeafPickup.Action.WAIT, resumed.next(10, 7, true, LEAF.up(), false));
        assertEquals(LeafPickup.Action.WALK, resumed.next(11, 7, true, LEAF.down(2), false));
        assertEquals(LeafPickup.Action.WAIT, resumed.next(12, 7, true, null, true));
        assertEquals(LeafPickup.Action.COLLECTED, resumed.next(13, 8, true, null, true));
    }

    @Test void interruptedOrExpiredAttemptsDoNotKeepStrippingTheCrown() {
        var interrupted = new LeafPickup(10, Items.DIAMOND, LEAF, 0, 5);
        assertEquals(LeafPickup.Action.CUT, interrupted.next(5, 0, false, LEAF.up(), false));
        assertEquals(LeafPickup.Action.RELEASE, interrupted.next(14, 0, false, LEAF.up(), false));
        var lost = new LeafPickup(11, Items.DIAMOND, LEAF, 0, 5);
        for (int tick = 5; tick < 36; tick++) assertEquals(LeafPickup.Action.WAIT, lost.next(tick, 0, true, null, false));
        assertEquals(LeafPickup.Action.EXPIRED, lost.next(36, 0, true, null, false));
    }

    @Test void knownHazardAndPartialSupportCannotCatchADrop() {
        assertEquals(CanopyExit.Cell.BLOCKED, CanopyExit.cell(null));
        for (var block : new net.minecraft.block.Block[]{Blocks.WATER, Blocks.LAVA, Blocks.CAMPFIRE,
                Blocks.SWEET_BERRY_BUSH, Blocks.STONE_SLAB, Blocks.MAGMA_BLOCK, Blocks.POWDER_SNOW}) {
            assertEquals(CanopyExit.Cell.BLOCKED, CanopyExit.cell(block.getDefaultState()));
        }
    }
}
