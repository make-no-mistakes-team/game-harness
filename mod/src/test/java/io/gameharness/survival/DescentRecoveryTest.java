package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class DescentRecoveryTest {
    private static final BlockPos TIP = new BlockPos(-7, 24, 16);
    private static final Pathfinder.Options WALK = new Pathfinder.Options(
        false, false, false, false, false, true, 1, 0);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void lateralCutsAndOrderChangesCannotClaimTheSameBottomTwice() {
        var monitor = new ProgressMonitor();
        var cave = new TaskRunner.Task("search", TaskRunner.TaskKind.EXPLORE_CAVE, "iron", 4, null, true, "model");
        var dig = new TaskRunner.Task("lower", TaskRunner.TaskKind.DIG_DOWN, "", -12, null, true, "model");
        for (int tick = 1; tick <= 420; tick++) {
            var task = tick % 70 < 35 ? cave : dig;
            int offset = Math.abs((tick / 7) % 18 - 9);
            BlockPos feet = tick == 1 ? TIP : TIP.north(offset).up(Math.min(3, offset));
            monitor.observeDepth(feet, task.count(), true, tick);
            if (tick == 30) monitor.descentBlocked(false);
            monitor.observeWork(task, false, (tick % 12) / 12f, tick % 12 == 0 ? tick : -1, tick);
            if (tick % 20 == 0) monitor.observeSample(new ProgressMonitor.Sample(tick, feet,
                tick, task.kind().name(), "", false), true, 0, false, null, null);
        }
        assertEquals("descent_stalled", monitor.latest().diagnosis());
        assertTrue(monitor.toAlertJson().has("descent"));
        assertFalse(monitor.localEscapeDue(dig));
        assertEquals(1, monitor.alertSequence());
        var watch = monitor.observeDepth(TIP.down(2), -20, false, 421);
        assertEquals(TIP, watch.tip());
        assertTrue(watch.bypass());
        monitor.observeDepth(TIP.east(8).down(), -20, true, 422);
        assertFalse(watch.bypass());
        assertFalse(monitor.latest().active());
    }

    @Test void aRealDetourCanClimbAndCrossThePocketButMustEndLower() {
        var sight = new Perception(null, false);
        for (int i = 0; i <= 14; i++) {
            int height = Math.min(Math.min(i, 3), 12 - i);
            BlockPos p = TIP.east(i).up(height);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int h = 0; h <= 3; h++) sight.recordObserved(p.up(h), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(TIP.down(2), Blocks.WATER.getDefaultState(), false);
        var goal = TaskRunner.bypassStair(TIP, TIP.getY() - 2, sight);
        var route = new Pathfinder().search(sight, null, TIP, goal, WALK);
        assertTrue(route.complete());
        assertEquals(TIP.east(14).down(2), route.bestNode());
        assertTrue(route.steps().stream().anyMatch(s -> s.to().getY() == TIP.getY() + 3));
        assertFalse(goal.allowsStep(new Pathfinder.Step(TIP.east().up(), TIP, Pathfinder.MoveKind.DROP,
            List.of(), List.of(), 1)));
        assertFalse(goal.acceptsPartial(TIP.getX() + 8, TIP.getY(), TIP.getZ()));
        // Newly witnessed water spoils the sole onward landing. Don't pay for
        // a partial gallery or the old climb if it cannot end below the tip.
        sight.recordObserved(route.bestNode(), Blocks.WATER.getDefaultState(), false);
        assertTrue(new Pathfinder().search(sight, null, TIP, goal, WALK).isEmpty());
    }

    @Test void lackOfAnExitIsReportedAndAReissuedOrderCannotReopenIt() {
        var monitor = new ProgressMonitor();
        var watch = monitor.observeDepth(TIP, -5, true, 1);
        monitor.descentBlocked(false);
        assertTrue(watch.bypass());
        assertFalse(monitor.latest().active());
        monitor.descentBlocked(true);
        assertEquals("no_safe_lower_route", monitor.latest().diagnosis());
        monitor.observeDepth(TIP.west(4).up(), -10, true, 100);
        assertTrue(watch.refused());
        assertEquals(1, monitor.alertSequence());
        monitor.observeDepth(TIP.west(4).up(), TIP.getY() + 1, true, 101);
        assertFalse(watch.bypass(), "a gallery at its target is not a descent");
        monitor.observeDepth(TIP, -1, true, 102);
        assertTrue(watch.refused());
        monitor.resetForLife();
        assertFalse(monitor.observeDepth(TIP, -1, true, 103).bypass());
    }

    @Test void workElsewhereAndAnInterruptedProductiveStairDoNotConsumeTheBudget() {
        var monitor = new ProgressMonitor();
        var watch = monitor.observeDepth(TIP, -30, true, 1);
        for (int tick = 1000; tick <= 1650; tick++) {
            monitor.observeDepth(TIP.down((tick - 1000) / 250), -30, true, tick);
            assertFalse(watch.bypass());
        }
        monitor.descentBlocked(false);
        monitor.observeDepth(TIP.east(32), -30, true, 1750);
        assertFalse(watch.bypass());
    }

    @Test void aReplannedExcavationKeepsTheLowerGoalAndRejectsAnExposedInlet() {
        var sight = new Perception(null, false);
        var paths = new Pathfinder();
        var monitor = new ProgressMonitor();
        var watch = monitor.observeDepth(TIP, -5, true, 1);
        monitor.descentBlocked(false);
        for (int i = 0; i <= 5; i++) {
            BlockPos p = TIP.south(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        for (int i = 1; i <= 2; i++) {
            BlockPos p = TIP.south(5 + i).down(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int h = 0; h <= 2; h++) sight.recordObserved(p.up(h), Blocks.DIRT.getDefaultState(), false);
        }
        var goal = TaskRunner.bypassStair(watch.tip(), watch.lowerGoal(), sight);
        var plan = paths.search(sight, null, TIP, goal, TaskRunner.bypassOptions(true));
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().anyMatch(s -> s.kind() == Pathfinder.MoveKind.STAIR_DOWN
            && !s.toBreak().isEmpty()));
        watch.follow(plan);
        assertTrue(watch.owns(plan));
        BlockPos side = TIP.south(4);
        monitor.observeDepth(side, -15, true, 80);
        assertFalse(watch.owns(null));
        assertTrue(watch.bypass());
        var next = paths.search(sight, null, side, TaskRunner.bypassStair(watch.tip(), watch.lowerGoal(), sight),
            TaskRunner.bypassOptions(true));
        assertTrue(next.complete());
        assertEquals(plan.bestNode(), next.bestNode());
        assertTrue(next.steps().stream().noneMatch(s -> s.to().equals(TIP)));
        sight.recordObserved(TIP.south(6).east(), Blocks.WATER.getDefaultState(), false);
        assertTrue(paths.search(sight, null, side, goal, TaskRunner.bypassOptions(true)).isEmpty());
    }
}
