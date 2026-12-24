package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class SlopeTraversalTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static void column(Perception sight, int x, int surfaceY, int z) {
        sight.recordObserved(new BlockPos(x, surfaceY, z), Blocks.SAND.getDefaultState(), false);
        for (int dy = 1; dy <= 5; dy++) {
            sight.recordObserved(new BlockPos(x, surfaceY + dy, z), Blocks.AIR.getDefaultState(), false);
        }
    }

    @Test void descendingDiagonalHillsideTakesDiagonalDropsInsteadOfStaircaseZigZag() {
        var sight = new Perception(null, false);
        // Smooth diagonal sand dune sloping down as x+z increases: surfaceY = 100 - (x + z) / 2
        for (int x = -1; x <= 7; x++) {
            for (int z = -1; z <= 7; z++) {
                int surf = 100 - Math.max(0, (x + z) / 2);
                column(sight, x, surf, z);
            }
        }
        var start = new BlockPos(0, 101, 0);
        var end = new BlockPos(6, 95, 6);
        var plan = new Pathfinder().search(sight, null, start, Pathfinder.Goal.near(end, 0),
            Pathfinder.Options.travel(0, true));
        assertTrue(plan.complete());
        long diagDrops = plan.steps().stream()
            .filter(s -> s.kind() == Pathfinder.MoveKind.DROP
                && s.from().getX() != s.to().getX() && s.from().getZ() != s.to().getZ())
            .count();
        assertTrue(diagDrops >= 4, "expected diagonal slope drops, got steps=" + plan.steps());
        assertTrue(plan.steps().size() <= 8, "diagonal hillside should take ~6 steps, not 12 cardinal zig-zags: " + plan.steps().size());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty()));
    }

    @Test void openDesertDuneWalksAroundSandLipInsteadOfPunchingSandBareHanded() {
        var sight = new Perception(null, false);
        // Flat sand terrace at y=100, with a 1-block-wide sand ridge at x=2, z=0..1 that can be walked around at z=2.
        for (int x = 0; x <= 4; x++) {
            for (int z = -1; z <= 3; z++) {
                int surf = (x == 2 && z >= 0 && z <= 1) ? 102 : 100;
                column(sight, x, surf, z);
                if (surf == 102) {
                    sight.recordObserved(new BlockPos(x, 101, z), Blocks.SAND.getDefaultState(), false);
                    sight.recordObserved(new BlockPos(x, 100, z), Blocks.SAND.getDefaultState(), false);
                }
            }
        }
        var plan = new Pathfinder().search(sight, null, new BlockPos(0, 101, 0),
            Pathfinder.Goal.near(new BlockPos(4, 101, 0), 0), Pathfinder.Options.travel(0, true));
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty()),
            "should walk cleanly around a small sand ridge rather than punching sand bare-handed");
    }

    @Test void diagonalDropRejectsCliffAndLavaShoulders() {
        var sight = new Perception(null, false);
        var start = new BlockPos(0, 101, 0);
        column(sight, 0, 100, 0);
        column(sight, 1, 99, 1);
        // One shoulder is a 5-block drop (cliff), the other is safe.
        column(sight, 1, 100, 0);
        column(sight, 0, 95, 1);
        for (int y = 96; y <= 102; y++) sight.recordObserved(new BlockPos(0, y, 1), Blocks.AIR.getDefaultState(), false);
        var plan = new Pathfinder().search(sight, null, start, Pathfinder.Goal.near(new BlockPos(1, 100, 1), 0),
            Pathfinder.Options.travel(0, true));
        assertTrue(plan.complete());
        assertTrue(plan.steps().size() >= 2, "must not step diagonally past a cliff shoulder");
    }

    @Test void continuousOpenSlopeEnablesSmoothFlowAndLookaheadWhileExposedEdgesStillBrake() {
        var sight = new Perception(null, false);
        for (int x = -1; x <= 5; x++) {
            for (int z = -1; z <= 5; z++) {
                int surf = 100 - Math.max(0, Math.min(x, z));
                column(sight, x, surf, z);
            }
        }
        var steps = List.of(
            new Pathfinder.Step(new BlockPos(0, 101, 0), new BlockPos(1, 100, 1), Pathfinder.MoveKind.DROP, List.of(), List.of(), 9.7),
            new Pathfinder.Step(new BlockPos(1, 100, 1), new BlockPos(2, 99, 2), Pathfinder.MoveKind.DROP, List.of(), List.of(), 9.7),
            new Pathfinder.Step(new BlockPos(2, 99, 2), new BlockPos(3, 98, 3), Pathfinder.MoveKind.DROP, List.of(), List.of(), 9.7)
        );
        assertTrue(RouteExecutor.slopeFlow(steps, 0, sight, null));
        assertEquals(Vec3d.ofBottomCenter(new BlockPos(3, 98, 3)), RouteExecutor.slopeLookahead(steps, 0, sight, null));
        // Terminal step must NOT bypass landing brake.
        assertFalse(RouteExecutor.slopeFlow(steps, 2, sight, null));
        // Lava beside the slope immediately disables slopeFlow.
        sight.recordObserved(new BlockPos(2, 99, 1), Blocks.LAVA.getDefaultState(), false);
        assertFalse(RouteExecutor.slopeFlow(steps, 0, sight, null));
    }

    @Test void ridgeDoesNotStepDownIntoDeadEndCliffPocket() {
        var tread = new BlockPos(0, 103, 0);
        // Walkable high ground behind to the west; 3-block drop east onto an isolated 1-block shelf above an abyss.
        LedgeExit.Probe cliff = p -> {
            if (p.equals(tread.down()) || p.equals(tread.west().down())) return LedgeExit.Cell.GROUND;
            if (p.equals(tread.east().down(4))) return LedgeExit.Cell.GROUND;
            return LedgeExit.Cell.OPEN;
        };
        var plan = TaskRunner.ledgePlan(tread, 0.0, 20f, false, false, cliff, p -> false);
        assertEquals(TaskRunner.LedgeAction.KEEP_ROUTE, plan.action(),
            "walkable ridge must not drop 3 blocks onto a dead-end cliff shelf");
        // If the lower ledge actually connects to walkable ground, stepping down is still allowed.
        LedgeExit.Probe terrace = p -> p.equals(tread.east(2).down(4)) ? LedgeExit.Cell.GROUND : cliff.at(p);
        var terracePlan = TaskRunner.ledgePlan(tread, 0.0, 20f, false, false, terrace, p -> false);
        assertEquals(TaskRunner.LedgeAction.STEP, terracePlan.action());
    }

    @Test void surfaceTravelWalksAroundTwoBlockPitInsteadOfDroppingIn() {
        var sight = new Perception(null, false);
        // Flat sand rim at y=100 from (0,100,0) to (4,100,0), with a 2-block-deep gully along x=1..2, z=0..1 and dry rim at z=2.
        for (int x = 0; x <= 4; x++) {
            for (int z = -1; z <= 3; z++) {
                int surf = (x >= 1 && x <= 2 && z >= -1 && z <= 1) ? 98 : 100;
                column(sight, x, surf, z);
                if (surf == 100) {
                    sight.recordObserved(new BlockPos(x, 99, z), Blocks.SAND.getDefaultState(), false);
                    sight.recordObserved(new BlockPos(x, 98, z), Blocks.SAND.getDefaultState(), false);
                }
            }
        }
        var plan = new Pathfinder().search(sight, null, new BlockPos(0, 101, 0),
            Pathfinder.Goal.near(new BlockPos(4, 101, 0), 0), Pathfinder.Options.travel(0, true));
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().allMatch(s -> s.to().getY() == 101),
            "should walk around a 2-block sand pit instead of jumping in and climbing out: " + plan.steps());
    }
}
