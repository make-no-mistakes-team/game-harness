package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class BankWindowTest {
    private static final BlockPos FEET = new BlockPos(-18, -54, 42);
    private final Perception sight = new Perception(null, false);
    private final BankWindow window = new BankWindow();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos p) {
        sight.recordObserved(p.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
    }

    private BlockPos covered(Direction d) {
        tread(FEET);
        tread(FEET.offset(d.getOpposite()));
        var source = FEET.offset(d).down();
        sight.recordObserved(source, Blocks.LAVA.getDefaultState(), false);
        for (int i = 1; i <= 3; i++)
            sight.recordObserved(source.up(i), Blocks.DEEPSLATE.getDefaultState(), false);
        return source;
    }

    @Test void inspectFromDryGroundWithoutEverAuthorizingAWalkOverTheSource() {
        var source = covered(Direction.NORTH);
        var search = new LavaSearch();
        assertTrue(search.opportunity(sight, FEET, 10, true).available());
        var view = window.next(sight, FEET, 20);
        assertEquals(source, view.source());
        assertEquals(FEET.south(), view.exit());
        assertEquals(source.up(2), view.cut(sight::getObserved));
        sight.recordObserved(source.up(2), Blocks.AIR.getDefaultState(), false);
        assertSame(view, window.next(sight, FEET, 51));
        assertEquals(source.up(), view.cut(sight::getObserved));
        sight.recordObserved(source.up(), Blocks.AIR.getDefaultState(), false);
        assertNull(view.cut(sight::getObserved));
        assertFalse(LavaSurvey.tread(sight, source.up()));
        assertFalse(LavaSearch.safeColumn(sight, source.up()));
        for (int i = 0; i < LavaSearch.LOOK_TICKS; i++) window.looked();
        assertNull(window.next(sight, FEET, 90));
        sight.recordObserved(source.up(), Blocks.DEEPSLATE.getDefaultState(), false);
        assertNull(window.next(sight, FEET, 200));
    }

    @Test void doNotMineBesideAnUncontainedFlowOrUnderAFallingRoof() {
        var source = covered(Direction.EAST);
        for (var block : List.of(Blocks.GRAVEL, Blocks.SAND, Blocks.LAVA, Blocks.WATER)) {
            sight.recordObserved(source.up(3), block.getDefaultState(), false);
            assertNull(window.find(sight, FEET));
        }
        sight.recordObserved(source.up(3), Blocks.STONE.getDefaultState(), false);
        for (var block : List.of(Blocks.LAVA, Blocks.WATER)) {
            sight.recordObserved(source.up().north(), block.getDefaultState(), false);
            assertNull(window.find(sight, FEET));
        }
        sight.recordObserved(source.up().north(), Blocks.STONE.getDefaultState(), false);
        assertNotNull(window.find(sight, FEET));
        sight.recordObserved(source.up(), Blocks.DEEPSLATE_DIAMOND_ORE.getDefaultState(), false);
        assertNull(window.find(sight, FEET));
        sight.recordObserved(source.up(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(source, Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 4), false);
        assertNull(window.find(sight, FEET));
    }

    @Test void aLostTreadOrNewFluidRevokesTheHeldSwingAndAShiftOfFeetDropsTheAttempt() {
        var source = covered(Direction.WEST);
        var view = window.next(sight, FEET, 20);
        for (var p : List.of(FEET.down(), view.exit().down(), source.up().south(), source.up(3), source)) {
            var changed = new LavaBreach.Sight(FEET, sight::getObserved, q -> p.equals(q)
                ? (p.equals(source) ? Blocks.AIR : Blocks.LAVA).getDefaultState() : sight.getObserved(q));
            assertFalse(view.safe(changed), () -> "changed " + p);
        }
        assertNull(window.next(sight, view.exit(), 21));
        assertFalse(window.owns(view));
    }

    @Test void stalledAimAndInterruptedWorkHaveFiniteCosts() {
        var source = covered(Direction.SOUTH);
        var view = window.next(sight, FEET, 10);
        assertNotNull(view);
        for (int i = 1; i <= 120; i++) assertSame(view, window.next(sight, FEET, 10 + i));
        assertNull(window.next(sight, FEET, 131));
        assertNull(window.find(sight, FEET));
        window.clear();
        assertEquals(source, window.next(sight, FEET, 300).source());
        assertNull(window.next(sight, FEET, 401));
    }

    @Test void aWornPickCannotSpendTheOnlyViewAndAFreshBreachBlocksTheLowerSwing() {
        var source = covered(Direction.SOUTH);
        var kit = new net.minecraft.inventory.SimpleInventory(9);
        var pick = new net.minecraft.item.ItemStack(net.minecraft.item.Items.STONE_PICKAXE);
        kit.setStack(0, pick);
        pick.setDamage(pick.getMaxDamage() - 3);
        assertNull(window.next(sight, FEET, 10, v -> v.equipped(sight, kit)));
        pick.setDamage(pick.getMaxDamage() - 4);
        var view = window.next(sight, FEET, 11, v -> v.equipped(sight, kit));
        assertNotNull(view);
        assertFalse(window.checkBehind(view.head()));
        sight.recordObserved(view.head(), Blocks.AIR.getDefaultState(), false);
        pick.setDamage(pick.getDamage() + 1);
        assertTrue(view.equipped(sight, kit));
        assertTrue(window.checkBehind(view.cut(sight::getObserved)));
        sight.recordObserved(source.up(2).south(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(view.safe(new LavaBreach.Sight(FEET, sight::getObserved, sight::getObserved)));
    }
}
