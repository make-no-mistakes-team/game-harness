package io.gameharness.survival;

import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CaveGlowTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos start = new BlockPos(-17, -54, 37);
    private final BlockPos face = start.west(8);
    private final BlockPos feet = start.east(4);
    private final Perception sight = new Perception(null, false);
    private final CaveExplorer cave = new CaveExplorer();
    private final RouteExecutor route = new RouteExecutor(null, null, sight);
    private final GuiHands gui = new GuiHands(null);
    private final Pathfinder pathfinder = new Pathfinder();
    private final TaskRunner actor = new TaskRunner(null, null, sight, pathfinder, route, gui,
        new SurvivalReflexes(null, null, sight, gui, null), null, cave, null, "custom");

    private void tread(BlockPos at) {
        sight.recordObserved(at.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        sight.recordObserved(at, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(at.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(at.up(2), Blocks.DEEPSLATE.getDefaultState(), false);
    }

    private void gallery() {
        for (int i = -10; i <= 16; i++) tread(start.east(i));
        cave.finishCaveIntoDeepMine(start, 32);
        cave.recordPlayerPosition(start, 0, true, 129);
        assertEquals(start.east(8), cave.probeWaypoint("lava", start.getY(), start, 0, Direction.EAST, sight));
        cave.recordPlayerPosition(feet, 0, true, 432);
    }

    // Same wall-ray evidence as the ordinary loop, including the independent
    // cave-sight path. A rejected glow must not hide a genuine new passage.
    private void ray(BlockPos front, BlockPos from, int level, int tick) {
        sight.recordObserved(front, Blocks.AIR.getDefaultState(), false);
        sight.recordCaveFace(Blocks.DEEPSLATE.getDefaultState(), front, from,
            Vec3d.ofBottomCenter(from).add(0, 1.62, 0), 0, level, tick);
    }

    private boolean dispatch(int tick) {
        return actor.tryBranchLead(null, feet, 90, feet.getY(), tick, Pathfinder.Options.travel(0, false));
    }

    @Test void turningToDiscardDoesNotScheduleAReverseTripWhenThePocketCooldownEnds() {
        gallery();
        ray(face.up(), start, 7, 129);
        assertEquals(1, sight.observedCaveLights().size());
        assertFalse(cave.readyForLead(feet, 431));
        assertTrue(cave.readyForLead(feet, 432));
        var approach = pathfinder.search(sight, null, feet, Pathfinder.Goal.near(face.up(), 3.5),
            Pathfinder.Options.travel(0, false));
        assertTrue(CaveExplorer.opensPassage(approach, feet, face.up(), feet.getY()));
        var onward = pathfinder.search(sight, null, feet, Pathfinder.Goal.near(feet.east(4), 0),
            Pathfinder.Options.travel(0, false));
        route.setPlan(onward);
        assertFalse(dispatch(432));
        assertSame(onward, route.currentPlan());
        assertEquals(CaveExplorer.Mode.DEEP_BRANCH_MINE, cave.mode());
        ray(face.up(), feet, 7, 433);
        assertFalse(dispatch(440), "A fresh look down a plain rear gallery does not make it an opening");
        assertFalse(cave.isVisitedOrUnreachable(face));
        tread(face.north());
        assertTrue(dispatch(448));
        assertEquals(CaveExplorer.Mode.EXPLORING_CAVE, cave.mode());
        assertTrue(route.hasPlan());
    }

    @Test void aStillRecentGlowCannotBecomeMoreUsefulJustByWalkingAway() {
        ray(face, start, 9, 350);
        assertEquals(face, cave.nearbyGlow(sight, start, Set.of(), 351));
        assertNull(cave.nearbyGlow(sight, feet, Set.of(), 432));
        ray(face, feet, 9, 431);
        assertNull(cave.nearbyGlow(sight, feet, Set.of(), 432));
        assertNull(cave.nearbyGlow(sight, start, Set.of(), 700));
    }

    @Test void aKnownDryGalleryDoesNotReopenWhenTheProbeEndsButAnActualSideBranchCan() {
        gallery();
        cave.abandonProbeLeg();
        ray(face.up(), feet, 8, 431);
        assertFalse(dispatch(432));
        assertFalse(cave.isVisitedOrUnreachable(face));
        tread(face.south());
        assertTrue(dispatch(440));
        assertTrue(route.hasPlan());
    }

    @Test void missingTerrainIsNotProofOfAnOrdinaryCorridor() {
        cave.finishCaveIntoDeepMine(start, 32);
        cave.probeWaypoint("lava", start.getY(), start, 0, Direction.EAST, sight);
        for (int i = -10; i <= 4; i++) {
            var p = start.east(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        ray(face.up(), feet, 10, 431);
        assertTrue(dispatch(432));
        assertTrue(actor.statusText().contains("spotted cave light"));
    }

    @Test void genuinelyNewUnexplainedRearLightCanStillInterruptTheProbe() {
        gallery();
        ray(face.up(2), feet, 10, 431);
        assertTrue(dispatch(432));
        assertTrue(actor.statusText().contains("spotted cave light"));
        assertTrue(route.currentPlan().bestNode().getX() < feet.getX());
        assertTrue(sight.stillLit(face.up(2), 433));
        ray(face.up(2), feet, 3, 434);
        assertFalse(sight.stillLit(face.up(2), 434));
    }

    @Test void anObservedTorchOrPlausibleRedstoneSourceExplainsTheLightInEitherRayOrder() {
        var ore = Blocks.DEEPSLATE_REDSTONE_ORE.getDefaultState().with(Properties.LIT, true);
        assertEquals(9, ore.getLuminance());
        ray(face, start, 7, 129);
        sight.recordObserved(face.north(2), ore, false);
        assertFalse(sight.stillLit(face, 130));
        ray(face, start, 7, 131);
        assertNull(cave.nearbyGlow(sight, start, Set.of(), 131));
        ray(face, start, 8, 132);
        assertEquals(face, cave.nearbyGlow(sight, start, Set.of(), 132), "Too bright to be explained by that ore");
        ray(face, start, 7, 133);
        assertFalse(sight.stillLit(face, 133));
        ray(face, start, 9, 134);
        sight.recordObserved(face.west(4), Blocks.TORCH.getDefaultState(), false);
        assertFalse(sight.stillLit(face, 135));
        ray(face, start, 9, 136);
        assertNull(cave.nearbyGlow(sight, start, Set.of(), 136));
    }

    @Test void aNearerExplainedGlowCannotHideTheNextLightAndDeathClearsTheSightings() {
        var other = start.east(12);
        ray(face, start, 8, 129);
        ray(other, start, 9, 129);
        sight.recordObserved(face.down(2), Blocks.LAVA.getDefaultState(), false);
        assertEquals(other, cave.nearbyGlow(sight, start, Set.of(), 130));
        sight.resetForLife();
        assertNull(cave.nearbyGlow(sight, start, Set.of(), 131));
    }
}
