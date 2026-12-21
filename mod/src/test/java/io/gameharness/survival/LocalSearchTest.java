package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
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

    private TaskRunner.Task search(String source, String target) {
        return new TaskRunner.Task("search", EXPLORE_CAVE, target, -54, null, true, source);
    }

    @Test void afterTwoEmptyProbesLocalPlayCanOpenNewGroundWithoutWalkingTheSameTunnel() {
        var cave = new CaveExplorer();
        var mining = new BranchMine();
        var first = cave.probeWaypoint("lava", -54, start, 0, Direction.NORTH, sight);
        for (int i = 0; i <= 8; i++) tunnel(start.north(i));
        var end = cave.probeWaypoint("lava", -54, first, 16, Direction.NORTH, sight);
        for (int i = 1; i <= 8; i++) tunnel(first.east(i));
        assertEquals(first.east(8), end);
        assertNull(cave.probeWaypoint("lava", -54, end, 32, Direction.EAST, sight));
        assertTrue(TaskRunner.mayExtendSurvey(search("local", "lava"), false, -54));

        var plan = new Pathfinder();
        var opts = Pathfinder.Options.mining(0, true, true).withBareHandedEscape();
        var next = mining.next(sight, end, -54, Direction.WEST, 100);
        assertNotNull(next);
        var path = plan.search(sight, null, end, next, opts);
        assertTrue(path.complete());
        assertFalse(path.steps().getFirst().toBreak().isEmpty(), "first action must open rock");
        assertNotEquals(first, path.bestNode());
        assertSame(next, mining.next(sight, end, -54, Direction.EAST, 220), "retain the leg across repair");
        for (String source : List.of("model", "field", "local")) {
            assertFalse(TaskRunner.mayExtendSurvey(search(source, "lava"), true, -54));
        }
        assertFalse(TaskRunner.mayExtendSurvey(search("local", "lava"), false, 63));
        assertFalse(TaskRunner.mayExtendSurvey(search("local", "diamond"), false, -54));
    }

    @Test void anExhaustedSurveyWithNoSafeRockNeedsAnAlternative() {
        var task = search("local", "lava");
        touchWaterOnEverySide();
        assertNull(new BranchMine().next(sight, start, -54, Direction.NORTH, 100));
        var different = TaskRunner.localSearch(task, sight, start, Set.of(), p -> false, true);
        assertEquals(EXPLORE, different.kind());
        assertTrue(different.target().startsWith("seek:underground:"));
        assertTrue(different.count() > 20, "leave the original probe radius");
        assertSameTask(search("field", "lava"));
        assertSameTask(search("model", "lava"));
    }

    private void touchWaterOnEverySide() {
        tunnel(start);
        for (var dir : Direction.Type.HORIZONTAL)
            sight.recordObserved(start.offset(dir), Blocks.WATER.getDefaultState(), false);
    }

    private void assertSameTask(TaskRunner.Task task) {
        assertSame(task, TaskRunner.localSearch(task, sight, start, Set.of(), p -> true, true));
    }

    @Test void newRelocationDoesNotReportThePreviousTripAsAlreadyComplete() {
        var trip = new CaveJourney();
        var home = net.minecraft.util.math.Vec3d.ofBottomCenter(start);
        var away = TaskRunner.localSearch(search("local", "lava"), sight, start, Set.of(), p -> false, true);
        assertTrue(trip.admit(away, home, true));
        for (int step = 0; step <= away.count(); ++step) {
            trip.observe(home.add(0, 0, step), "plains", Math.PI / 2, step + 1);
        }
        assertTrue(trip.reached());
        trip.pause();
        var arrived = home.add(0, 0, away.count());
        assertTrue(trip.admit(away, arrived, true));
        trip.observe(arrived, "plains", Math.PI / 2, 100);
        assertFalse(trip.reached());
        assertEquals(0, trip.netBlocks());
    }

    @Test void seeingAnimalsDuringAChaseDoesNotReissueTheSameMealEveryTick() {
        for (int i = 0; i < 100; i++) {
            assertNull(TaskRunner.localMeal(false, false, true, (k,t) -> false));
            assertNull(TaskRunner.localMeal(false, true, true, (k,t) -> false));
        }
        assertNull(TaskRunner.localMeal(true, false, true, (k,t) -> k == GATHER_FOOD && "food".equals(t)));
        assertEquals(GATHER_FOOD, TaskRunner.localMeal(true, false, true, (k,t) -> false));
        assertEquals(SMELT, TaskRunner.localMeal(true, true, true, (k,t) -> k == GATHER_FOOD));
        assertNull(TaskRunner.localMeal(true, true, false, (k,t) -> k == SMELT && "raw_meat".equals(t)));
        assertEquals(GATHER_FOOD, TaskRunner.localMeal(true, true, true, (k,t) -> k == SMELT));
    }
}
