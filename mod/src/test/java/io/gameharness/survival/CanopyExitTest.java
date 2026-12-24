package io.gameharness.survival;

import static io.gameharness.survival.CanopyExit.Action.*;
import static io.gameharness.survival.LedgeExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class CanopyExitTest {
    private final BlockPos top = new BlockPos(-22, 86, 4);
    private final BlockPos lip = top.east();
    private final CanopyExit exit = new CanopyExit();
    private final Map<BlockPos, LedgeExit.Cell> cells = new HashMap<>();
    private final LedgeExit.Probe view = p -> cells.getOrDefault(p, BLOCKED);
    private final Predicate<BlockPos> clear = lip.down()::equals;

    private void tread(BlockPos p) {
        cells.put(p.down(), LEAF);
        cells.put(p, OPEN);
        cells.put(p.up(), OPEN);
    }

    private void repeat() {
        tread(top);
        tread(top.west());
        tread(lip);
        for (int tick = 1; tick <= 27; tick++)
            assertNull(exit.next(tick % 2 == 0 ? top.west() : top, Math.PI, tick, 20, view, clear));
    }

    @Test void canOpenAWindowOnAConnectedCrownAndStepOnlyAfterSeeingTheFloor() {
        repeat();
        assertEquals(new CanopyExit.Move(CUT, lip.down()), exit.next(top, 0, 28, 20, view, clear));
        assertTrue(exit.checking());
        assertEquals(CUT, exit.next(top, Math.PI, 29, 20, view, clear).action());
        cells.put(lip.down(), OPEN);
        assertEquals(LOOK, exit.next(top, 0, 30, 20, view, clear).action());
        cells.put(lip.down(2), OPEN);
        assertEquals(LOOK, exit.next(top, 0, 31, 20, view, clear).action());
        cells.put(lip.down(3), GROUND);
        assertEquals(new CanopyExit.Move(STEP, lip.down(2)), exit.next(top, 0, 32, 20, view, clear));
        assertFalse(exit.checking());
        assertNull(exit.next(lip.down(2), 0, 33, 20, view, clear));
    }

    @Test void aMissingFloorARejectedCutOrChangedGroundCannotAuthorizeDescent() {
        repeat();
        assertNull(exit.next(top, 0, 28, 20, view, p -> false));
        assertEquals(CUT, exit.next(top, 0, 29, 20, view, clear).action());
        cells.put(lip.down(), OPEN);
        for (int i = 30; i < 42; i++) assertEquals(LOOK, exit.next(top, 0, i, 20, view, clear).action());
        for (int i = 42; i <= 88; i++) assertNull(exit.next(top, 0, i, 20, view, clear));
        cells.put(top.down(), GROUND);
        cells.put(lip.down(2), GROUND);
        assertNull(exit.next(top, 0, 89, 20, view, clear));
    }

    @Test void openStepsBeatCutsAndALongInterruptionResetsTheChoice() {
        repeat();
        tread(top.south().down());
        cells.put(top.south().up(), OPEN);
        assertEquals(new CanopyExit.Move(STEP, top.south().down()), exit.next(top, 0, 28, 20, view, clear));
        assertNull(exit.next(top, 0, 200, 20, view, clear));
    }

    @Test void neverCutsTheCurrentSupportOrAPassingRoute() {
        for (int x = 0; x <= 100; x++) tread(top.east(x));
        for (int i = 1; i < 400; i++) {
            BlockPos feet = top.east(i / 4);
            assertNull(exit.next(feet, 0, i, 20, view, p -> true));
        }
    }

    @Test void giantTwoByTwoTrunkCanSpiralDescendSafelyToLowerCanopyOrGround() {
        VanillaTags.load();
        var sight = new Perception(null, false);
        // 2x2 giant jungle trunk from y=70 to y=85 surrounded by air, standing on top at (0, 86, 0).
        for (int y = 69; y <= 85; y++) {
            for (int x = -1; x <= 2; x++) {
                for (int z = -1; z <= 2; z++) {
                    boolean trunk = x >= 0 && x <= 1 && z >= 0 && z <= 1 && y >= 70;
                    boolean ground = y == 69;
                    var state = ground ? net.minecraft.block.Blocks.GRASS_BLOCK.getDefaultState()
                        : trunk ? net.minecraft.block.Blocks.JUNGLE_LOG.getDefaultState()
                        : net.minecraft.block.Blocks.AIR.getDefaultState();
                    sight.recordObserved(new BlockPos(x, y, z), state, false);
                }
            }
        }
        for (int x = -1; x <= 2; x++) for (int z = -1; z <= 2; z++) {
            for (int y = 86; y <= 88; y++) {
                sight.recordObserved(new BlockPos(x, y, z), net.minecraft.block.Blocks.AIR.getDefaultState(), false);
            }
        }
        var plan = new Pathfinder().search(sight, null, new BlockPos(0, 86, 0),
            Pathfinder.Goal.reachY(76), Pathfinder.Options.mining(0, true, true));
        assertTrue(plan.complete(), "should plan a safe spiral descent down a 2x2 giant jungle trunk");
        assertTrue(plan.bestNode().getY() <= 76);
        assertTrue(plan.steps().stream().allMatch(s -> s.from().getY() - s.to().getY() <= 3));
    }

    @Test void confinedCanopyAllowsFourOrFiveBlockDropOntoWitnessedGroundWhenHealthy() {
        var c = new CanopyExit();
        var map = new HashMap<BlockPos, LedgeExit.Cell>();
        // 2-block leaf canopy at y=75 over solid grass 5 blocks below (y=70, floor at y=69).
        BlockPos perch = new BlockPos(0, 75, 0);
        for (var p : java.util.List.of(perch, perch.west())) {
            map.put(p.down(), LEAF);
            map.put(p, OPEN);
            map.put(p.up(), OPEN);
        }
        // Clear air column to the east down to grass floor at y=69 (landing at y=70, drop=5).
        for (int dy = 1; dy >= -5; dy--) map.put(perch.east().up(dy), OPEN);
        map.put(perch.east().down(6), GROUND);
        LedgeExit.Probe probe = p -> map.getOrDefault(p, BLOCKED);
        for (int t = 1; t <= 27; t++) assertNull(c.next(t % 2 == 0 ? perch.west() : perch, 0, t, 20, probe, p -> false));
        // Hurt player must NOT jump 5 blocks.
        assertNull(c.next(perch, 0, 28, 14, probe, p -> false));
        // Healthy player steps cleanly onto witnessed solid grass 5 blocks below.
        var step = c.next(perch, 0, 29, 20, probe, p -> false);
        assertEquals(new CanopyExit.Move(STEP, perch.east().down(5)), step);
        // A 6-block drop is still refused even at full health.
        map.put(perch.east().down(6), OPEN);
        map.put(perch.east().down(7), GROUND);
        assertNull(LedgeExit.canopyGroundDrop(perch, 0, 20, probe, p -> false));
    }
}
