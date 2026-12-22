package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PassageEscapeTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos at = new BlockPos(-28, 73, 4);
    private final Vec3d center = Vec3d.ofBottomCenter(at);
    private final BlockState air = Blocks.AIR.getDefaultState();
    private final BlockState stone = Blocks.NETHERRACK.getDefaultState();
    private final BlockState spill = Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 8);
    private final Map<BlockPos, BlockState> blocks = new HashMap<>();
    private final FootingGuard guard = new FootingGuard(p -> blocks.getOrDefault(p, air), blocks::get);

    private void tread(BlockPos p) {
        blocks.put(p.down(), stone);
        blocks.put(p, air);
        blocks.put(p.up(), air);
    }

    @Test void theRecessedFloorCannotHideAnOverheadSpillOrTheStairBackOut() {
        for (var floor : List.of(Blocks.SOUL_SAND, Blocks.STONE_SLAB)) {
            double y = floor == Blocks.SOUL_SAND ? -.125 : -.5;
            var pos = center.add(0, y, 0);
            var escape = new LavaBreach();
            var back = at.west().down();
            tread(at);
            tread(back);
            blocks.put(back.up(2), air);
            blocks.put(at.down(), floor.getDefaultState());
            blocks.put(at.up(2), spill);
            var raw = BlockPos.ofFloored(pos);
            var sight = new LavaBreach.Sight(raw, blocks::get, blocks::get);
            assertEquals(at.up(2), LavaBreach.threat(raw, sight, true), "the cut guard must see the flow");
            var retreat = escape.escape(pos, true, sight, true);
            assertNotNull(retreat);
            assertEquals(back, retreat.step());
            assertEquals(FootingGuard.Action.WALK, guard.check(pos, Vec3d.ZERO, -1, 0,
                false, false, back, true, 20));
            blocks.put(at.up(2), stone);
            assertNull(LavaBreach.threat(raw, sight, true));
            assertNull(escape.escape(Vec3d.ofBottomCenter(back), true, blocks::get, true));
        }
    }

    @Test void favorARealWayOutOfAFallingStreamOverAnAdjacentDeadPocket() {
        for (var exit : Direction.Type.HORIZONTAL) {
            blocks.clear();
            var first = at.offset(exit);
            var safe = first.offset(exit);
            tread(at);
            tread(first);
            tread(safe);
            tread(at.offset(exit.getOpposite()));
            blocks.put(at.up(2), spill);
            var escape = new LavaBreach();
            var sight = new LavaBreach.Sight(at, blocks::get, blocks::get);
            assertEquals(first, escape.escape(center, true, sight, true).step());
            assertEquals(safe, escape.escape(Vec3d.ofBottomCenter(first), true, blocks::get, true).step());
            assertNull(escape.escape(Vec3d.ofBottomCenter(safe), true, blocks::get, true));
            var stale = new HashMap<>(blocks);
            blocks.put(first.up(), stone);
            assertEquals(at.offset(exit.getOpposite()),
                escape.escape(center, true, new LavaBreach.Sight(at, stale::get, blocks::get), true).step());
        }
    }

    @Test void aDryStrideMustCheckTheWholeHeadWhenFeetAreBelowAnInteger() {
        tread(at);
        tread(at.east());
        blocks.put(at.down(), Blocks.SOUL_SAND.getDefaultState());
        var pos = center.add(0, -.125, 0);
        for (var hazard : List.of(spill, Blocks.SOUL_FIRE.getDefaultState())) {
            blocks.put(at.east().up(), hazard);
            assertEquals(FootingGuard.Action.BRAKE, guard.check(pos, Vec3d.ZERO, 1, 0,
                false, false, null, true, 20));
            assertNotEquals(FootingGuard.Action.BRAKE, guard.check(pos, Vec3d.ZERO, -1, 0,
                false, false, null, true, 20));
        }
        blocks.put(at.east().up(), air);
        assertEquals(FootingGuard.Action.FREE, guard.check(pos, Vec3d.ZERO, 1, 0,
            false, false, null, true, 20));
    }

    @Test void lowHealthCannotRoundDownTheFallFromARecessedFloor() {
        tread(at);
        blocks.put(at.down(), Blocks.SOUL_SAND.getDefaultState());
        var pos = center.add(0, -.125, 0);
        var deep = at.east().down(4);
        tread(deep);
        assertEquals(FootingGuard.Action.EDGE, guard.check(pos, Vec3d.ZERO, 1, 0,
            false, false, deep, true, 4));
        tread(deep.up());
        assertEquals(FootingGuard.Action.WALK, guard.check(pos, Vec3d.ZERO, 1, 0,
            false, false, deep.up(), true, 4));
    }
}
