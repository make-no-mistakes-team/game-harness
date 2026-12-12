package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class TravelProgressTest {
    private static final BlockPos START = new BlockPos(0, 10, 0);
    private final TravelProgress progress = new TravelProgress();

    @Test
    void aLongStaircaseKeepsItsLastFewStepsButNotAnUnlimitedWait() {
        BlockPos top = START.up(40).east(10);
        progress.begin(START, top, 0);
        int credit = 0;
        for (int tick = 0; tick <= 2600; tick++) {
            int rise = tick / 72;
            BlockPos feet = START.up(rise).east(Math.min(rise, 10));
            credit = progress.observe(feet, true, tick, tick, false);
            assertTrue(TaskRunner.effectiveActiveTicks(tick, credit) <= 2400);
        }
        assertTrue(progress.advanced(top.down(4)));
        assertFalse(progress.advanced(START));
        assertEquals(credit, progress.observe(top.down(4), true, 6000, 6000, false));
        assertTrue(TaskRunner.effectiveActiveTicks(6000, credit) > 2400);
    }

    @Test
    void landingOnHigherTreadsAfterFallingInDuringAScoutEarnsClimbTimeOnly() {
        progress.begin(START, null, 0);
        assertEquals(0, progress.observe(START.east(20), true, 1000, 1000, false));
        BlockPos pit = START.east(20).down(8);
        assertEquals(0, progress.observe(pit, true, 1010, 1010, true));
        for (int i = 1; i <= 5; i++) {
            int tick = 1010 + i * 95;
            assertEquals(95 * i, progress.observe(pit.up(i), true, tick, tick, true));
            assertFalse(progress.riseStalled(tick + 100));
        }
        assertTrue(progress.advanced(pit.up(5)));
        assertTrue(progress.riseStalled(1700));
        assertEquals(475, progress.observe(START.east(22), true, 1710, 1710, false));
    }

    @Test
    void jumpsPacingAndRetargetingDoNotRefreshAStationaryApproach() {
        progress.begin(START, START.east(8), 0);
        for (int t = 0; t < 120; t++) {
            boolean grounded = t % 2 == 0;
            BlockPos feet = grounded ? START : START.up();
            assertEquals(0, progress.observe(feet, grounded, t, t, false));
            if (t % 20 == 0) {
                progress.begin(START, t % 40 == 0 ? START.west(8) : START.east(8), t);
                progress.tryAnotherApproach(t);
            }
        }
        assertFalse(progress.tryAnotherApproach(120));
        assertTrue(progress.riseStalled(150));
        progress.observe(START.east(4), true, 151, 51, false);
        assertTrue(progress.tryAnotherApproach(151));
        progress.reset();
        progress.begin(START, START.west(2), 152);
        assertTrue(progress.tryAnotherApproach(152));
    }

    @Test
    void onlyNewGroundTowardTheWaypointEarnsHorizontalAllowance() {
        progress.begin(START, START.east(500), 0);
        int credit = progress.observe(START.east(10), true, 100, 100, false);
        assertTrue(credit > 0);
        for (int i = 2; i < 30; i++) {
            assertEquals(credit, progress.observe(START.east(i % 2 * 10), true, i * 100, i * 100, false));
        }
        assertTrue(progress.observe(START.east(15), true, 3000, 3000, false) <= credit + 100);
    }

    @Test
    void onlyLandedStepsCountAndEvenSteadyExcavationHasALimit() {
        progress.begin(START, START.up(100), 0);
        assertEquals(0, progress.observe(START.up(), false, 40, 40, false));
        assertFalse(progress.advanced(START.up()));
        for (int step = 1; step <= 99; step++) {
            int tick = step * 125;
            int credit = progress.observe(START.up(step), true, tick, tick, false);
            if (step == 99) assertTrue(TaskRunner.effectiveActiveTicks(tick, credit) > 2400);
        }
        assertTrue(progress.advanced(START.up(99)));
    }

    @Test
    void terminalWalkCannotCompleteJustOutsideTheRequestedCell() {
        var step = new Pathfinder.Step(START, START.east(), Pathfinder.MoveKind.WALK, List.of(), List.of(), 4);
        var lip = new Vec3d(.97, START.getY(), .5);
        assertTrue(RouteExecutor.reached(lip, true, step, false, false));
        assertFalse(RouteExecutor.reached(lip, true, step, false, true));
        assertTrue(RouteExecutor.reached(lip.add(.08, 0, 0), true, step, false, true));
    }
}
