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
}
