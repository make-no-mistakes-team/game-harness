package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class WaypointConvergenceTest {
    private static final BlockPos START = new BlockPos(0, 64, 0);
    private final TravelProgress travel = new TravelProgress();
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos at) {
        sight.recordObserved(at.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i <= 3; i++) sight.recordObserved(at.up(i), Blocks.AIR.getDefaultState(), false);
    }

    @Test void climbingAndDismantlingTheSamePillarCannotRefreshTheWaypointOrItsRetries() {
        BlockPos target = START.east(5);
        BlockPos[] loop = { START, START.up(), START.up(2), START.east().up(3),
            START.east().up(2), START.up(), START.south() };
        travel.begin(START.west(20), target, 0);
        travel.observe(START.west(20), true, 0, 0, false);
        for (int i = 0; i < loop.length * 3 && !travel.looping(); i++) {
            int tick = 100 + 15 * i;
            BlockPos feet = loop[i % loop.length];
            travel.observe(feet, true, tick, tick, false);
            travel.observe(feet.up(), false, tick + 1, tick + 1, false);
            if (i % loop.length == 0) travel.tryAnotherApproach(tick);
        }
        assertTrue(travel.looping());
        assertTrue(travel.advanced(START));
        var monitor = new ProgressMonitor();
        assertTrue(travel.inspectLanding(monitor, 450));
        assertTrue(monitor.latest().loopDetected());
        assertFalse(monitor.latest().localEscapeDue(), "The waypoint repair owns the escape");
        assertFalse(travel.inspectLanding(monitor, 470));
        assertEquals(1, monitor.alertSequence());
        assertNull(travel.repairRoute(paths, sight, null, START, 3, 5), "No complete landing in sight");
        travel.blockWaypoint(START, 3, 500);
        travel.begin(START.east().up(3), target, 550);
        assertTrue(travel.blocked(START.east().up(3), 3, 550));
        assertFalse(travel.blocked(START, 4, 551), "A newly allowed landing deserves a search");
        assertFalse(travel.blocked(START.north(12), 3, 552), "Another approach is not a failed region");
        travel.begin(START, target.west(10), 553);
        assertFalse(travel.blocked(START, 3, 553));
        travel.begin(START, target, 554);
        assertTrue(travel.blocked(START, 3, 554));
        assertFalse(travel.blocked(START, 3, 2000));
    }

    @Test void changingOrdersDoesNotHideARepeatedFlightButNewClimbsCanContinue() {
        for (int i = 0; i < 20; i++) {
            BlockPos feet = i % 2 == 0 ? START : START.east().up(3);
            travel.begin(feet, START.east(20 + i % 2), 20 * i);
            travel.observe(feet, true, 20 * i, 0, false);
        }
        assertTrue(travel.looping());
        travel.reset();
        travel.begin(START, START.east(5).up(50), 400);
        for (int i = 0; i <= 45; i++) {
            BlockPos feet = START.east(i % 2).up(i);
            for (int t = 0; t < 100; t++) {
                int elapsed = 100 * i + t;
                travel.observe(feet, true, 400 + elapsed, elapsed, false);
                assertFalse(travel.looping());
            }
        }
    }

    @Test void reissuingTheSameOrderCannotKeepRestartingAnInterruptedRepair() {
        BlockPos target = START.east(6);
        for (int i = 0; i <= 18; i++) {
            BlockPos feet = i % 2 == 0 ? START : START.west().up();
            travel.begin(feet, target, 10 * i);
            travel.observe(feet, true, 10 * i, 0, false);
        }
        for (int i = 0; i <= 6; i++) tread(START.east(i));
        var plan = travel.repairRoute(paths, sight, null, START, 2, 0);
        assertNotNull(plan);
        assertTrue(travel.repairing(plan));
        travel.begin(START, target, 200);
        assertNull(travel.repairRoute(paths, sight, null, START, 2, 0));
        travel.observe(START.east(3), true, 230, 30, false);
        assertFalse(travel.looping());
    }

    @Test void repairRequiresACompleteObservedApproachInsideTheRequestedSphere() {
        BlockPos target = START.east(6);
        travel.begin(START, target, 0);
        tread(START);
        for (int i = 1; i < 4; i++) {
            for (int dy = -1; dy <= 2; dy++) sight.recordObserved(START.east(i).up(dy), Blocks.AIR.getDefaultState(), false);
        }
        tread(START.east(4));
        assertNull(travel.repairRoute(paths, sight, null, START, 1.5, 6));
        var crossing = travel.repairRoute(paths, sight, null, START, 2, 3);
        assertNotNull(crossing);
        assertTrue(crossing.complete());
        assertEquals(START.east(4), crossing.bestNode());
        assertEquals(3, crossing.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        assertNull(travel.repairRoute(paths, sight, null, START, 2, 2));
    }

    @Test void returningToAnOldMineUsesTheWalkedSwitchbackAfterTheAscentErasedTheOutwardTrail() {
        BlockPos bottom = START.down(25);
        travel.begin(START, null, 0);
        var stairs = new java.util.ArrayList<BlockPos>();
        for (int i = 0; i <= 25; i++) stairs.add(bottom.up(i).east(Math.min(15, i)).north(Math.max(0, i - 15)));
        int tick = 0;
        for (var p : stairs.reversed()) travel.observe(p, true, ++tick, tick, false);
        travel.begin(bottom, stairs.getLast(), tick);
        for (var p : stairs) {
            if (p.getY() >= START.getY() - 13) tread(p); // lower part has aged out of memory
            travel.observe(p, true, ++tick, tick, false);
        }
        travel.begin(stairs.getLast(), null, tick);
        BlockPos feet = stairs.getLast().east(3);
        for (int i = 1; i <= 3; i++) {
            BlockPos p = stairs.getLast().east(i);
            tread(p);
            travel.observe(p, true, ++tick, tick, false);
        }
        travel.begin(feet, bottom.west(2), ++tick);
        var leg = travel.descentRoute(paths, sight, null, feet, bottom.west(2), 3, tick);
        assertNotNull(leg);
        assertTrue(leg.bestNode().getY() <= feet.getY() - 4);
        assertTrue(leg.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertTrue(travel.retracing(leg));
        assertNull(travel.descentRoute(paths, sight, null, feet, bottom.west(8), 3, ++tick));
        sight.recordObserved(feet.west(), Blocks.LAVA.getDefaultState(), false);
        assertNull(travel.descentRoute(paths, sight, null, feet, bottom, 3, ++tick));
    }

    @Test void blockedWaypointReceiptsCountAsNavigationFailuresButNotOtherMissingPrerequisites() {
        var history = new ArrayDeque<ProgressMonitor.MacroSample>();
        var blocked = new TaskRunner.TaskReceipt("a", "navigate", "ledge", "blocked", "no safe approach", 100);
        var material = new TaskRunner.TaskReceipt("b", "craft", "axe", "blocked", "need wood", 100);
        var failed = ProgressMonitor.analyzeMacroLoop(history, List.of(blocked, blocked, blocked), 101, 0);
        assertEquals("navigate", failed.repeatedFailedKind());
        assertEquals(3, failed.repeatedFailedCount());
        assertEquals(0, ProgressMonitor.analyzeMacroLoop(history, List.of(material), 101, 0).repeatedFailedCount());
    }
}
