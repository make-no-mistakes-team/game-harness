package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class CaveCourseTest {
    private static final BlockPos START = new BlockPos(-90, 67, -39);
    private final Perception sight = new Perception(null, false);
    private final CaveJourney trip = new CaveJourney();
    private final Pathfinder pathfinder = new Pathfinder();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos pos) {
        sight.recordObserved(pos.down(), Blocks.NETHERRACK.getDefaultState(), false);
        for (int h = 0; h <= 3; h++) sight.recordObserved(pos.up(h), Blocks.AIR.getDefaultState(), false);
    }

    private void plan(BlockPos vista, boolean longTunnel) {
        var order = new TaskRunner.Task("search", TaskRunner.TaskKind.EXPLORE,
            longTunnel ? "seek:underground:check this height" : "seek:a broad view",
            128, START.east(128), true, "model");
        assertTrue(trip.admit(order, Vec3d.ofBottomCenter(START), true, true));
        trip.observe(Vec3d.ofBottomCenter(START), "nether_wastes", 0, 1);
        tread(vista);
        trip.plan(START, List.of(new Perception.CaveSight(vista, 57, 0, true, 1)), p -> p,
            p -> LavaSearch.safeColumn(sight, p), true, sight);
        assertEquals(vista, trip.target());
    }

    private Pathfinder.Plan route(BlockPos from) {
        return pathfinder.search(sight, null, from, trip.goal(from, sight, p -> LavaSearch.safeColumn(sight, p)),
            Pathfinder.Options.travel(8, true));
    }

    @Test void theFarShelfIsAcrossAVoidButAFullDetourIsAlreadyVisible() {
        for (int i = 0; i <= 4; i++) tread(START.east(i));
        sight.recordObserved(START.east(5).down(), Blocks.LAVA.getDefaultState(), false);
        for (int i = 0; i <= 5; i++) tread(START.south(i));
        for (int i = 1; i <= 10; i++) tread(START.south(5).east(i));
        var across = START.east(24);
        plan(across, false);
        var walk = route(START);
        assertTrue(walk.complete(), "choose the reachable passage instead of a partial walk to the lava");
        assertEquals(START.getZ() + 5, walk.bestNode().getZ());
        assertTrue(walk.bestNode().getX() >= START.getX() + 5);
        assertTrue(walk.steps().stream().allMatch(s -> s.toPlace().isEmpty() && s.toBreak().isEmpty()));
        assertNotEquals(across, walk.bestNode());
    }

    @Test void doNotRestartAPartialApproachForOneOrTwoStepsAtTheLip() {
        for (int i = -4; i <= 2; i++) tread(START.east(i));
        plan(START.east(19), false);
        assertTrue(route(START).isEmpty());
        for (int i = 3; i <= 4; i++) tread(START.east(i));
        var way = route(START);
        assertFalse(way.isEmpty(), "short useful progress can reveal the next step");
        assertFalse(way.complete());
        assertTrue(route(way.bestNode()).isEmpty());
    }

    @Test void aRequestedUndergroundLevelStillUsesTheChosenGallery() {
        for (int i = 0; i <= 14; i++) tread(START.east(i));
        var goal = START.east(14);
        plan(goal, true);
        var walk = route(START);
        assertTrue(walk.complete());
        assertTrue(goal.getSquaredDistance(walk.bestNode()) <= 3);
    }

    @Test void stairsAreUsefulButADeadEndBehindThePlayerIsNotADiscovery() {
        for (int i = -10; i <= 0; i++) tread(START.east(i));
        plan(START.east(30), false);
        assertTrue(route(START).isEmpty());
        for (int i = 1; i <= 8; i++) tread(START.east(i).up(i / 2));
        var climb = route(START);
        assertTrue(climb.complete());
        assertTrue(climb.bestNode().getY() > START.getY());
    }

    @Test void aRequestedHighViewPrefersTheRiseAndKeepsItsOriginalDirection() {
        var target = START.east(20).up(27);
        var order = new TaskRunner.Task("rise", TaskRunner.TaskKind.EXPLORE,
            "seek:upper level", 48, target, true, "model");
        assertTrue(trip.admit(order, Vec3d.ofBottomCenter(START), true, true));
        trip.observe(Vec3d.ofBottomCenter(START), "nether_wastes", Math.PI, 1);
        assertTrue(trip.wantsRise(START, order));
        assertFalse(trip.wantsRise(START.up(24), order));
        assertEquals(0, trip.heading(), .0001);
        var far = new Perception.CaveSight(START.east(14), 0, 0, false, 1);
        var high = new Perception.CaveSight(START.east(8).up(6), 0, 0, false, 1);
        trip.plan(START, List.of(high, far), p -> p, p -> true, true);
        assertEquals(high.pos(), trip.target());
        assertFalse(trip.wantsRise(START, order), "do not steal controls from a committed leg");
        trip.reset();
        var free = new TaskRunner.Task("free", TaskRunner.TaskKind.EXPLORE,
            "seek:cave", 48, null, true, "model");
        trip.admit(free, Vec3d.ofBottomCenter(START), true, true);
        trip.observe(Vec3d.ofBottomCenter(START.down(12)), "nether_wastes", 0, 10);
        assertFalse(trip.wantsRise(START.down(12), free), "a drop on a free survey is not an ascent order");
    }
}
