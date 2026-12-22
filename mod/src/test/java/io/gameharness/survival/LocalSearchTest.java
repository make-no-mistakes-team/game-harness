package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LocalSearchTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final Perception sight = new Perception(null, false);
    private final BlockPos start = new BlockPos(-4, -54, 7);

    private void tunnel(BlockPos feet) {
        sight.recordObserved(feet.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordTread(feet);
    }

    @Test void anExhaustedSurveyAndAnExplicitMiningLegHaveSeparateLimits() {
        var cave = new CaveExplorer();
        var mining = new BranchMine();
        var first = cave.probeWaypoint("lava", -54, start, 0, Direction.NORTH, sight);
        for (int i = 0; i <= 8; i++) tunnel(start.north(i));
        var end = cave.probeWaypoint("lava", -54, first, 16, Direction.NORTH, sight);
        for (int i = 1; i <= 8; i++) tunnel(first.east(i));
        assertEquals(first.east(8), end);
        assertNull(cave.probeWaypoint("lava", -54, end, 32, Direction.EAST, sight));

        var plan = new Pathfinder();
        var opts = Pathfinder.Options.mining(0, true, true).withBareHandedEscape();
        var next = mining.next(sight, end, -54, Direction.WEST, 100);
        assertNotNull(next);
        var path = plan.search(sight, null, end, next, opts);
        assertTrue(path.complete());
        assertFalse(path.steps().getFirst().toBreak().isEmpty(), "first action must open rock");
        assertNotEquals(first, path.bestNode());
        assertSame(next, mining.next(sight, end, -54, Direction.EAST, 220), "retain the leg across repair");
    }

    @Test void noMiningLegCanStartThroughWater() {
        tunnel(start);
        for (var dir : Direction.Type.HORIZONTAL)
            sight.recordObserved(start.offset(dir), Blocks.WATER.getDefaultState(), false);
        assertNull(new BranchMine().next(sight, start, -54, Direction.NORTH, 100));
    }
}
