package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ShorelineTest {
    private static final BlockPos HOME = new BlockPos(-13, 63, 24);
    private static final double NORTH = -Math.PI / 2;
    private static final ShoreExit.Probe SEA = p -> p.getY() >= 63 ? OPEN : p.getZ() < HOME.getZ() ? WATER : SOLID;

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void sightOfWideWaterJustifiesADetourButNotAnUnseenLaunchOrSwim() {
        ShoreExit.Probe sparse = p -> p.getX() == HOME.getX() && p.getY() == 62
            && (HOME.getZ() - p.getZ()) % 3 == 1 ? WATER : BLOCKED;
        assertTrue(Shoreline.wide(HOME.up(2), NORTH, sparse));
        assertFalse(Shoreline.wide(HOME, 0, SEA));
        assertFalse(Shoreline.wide(HOME, NORTH, p -> p.equals(HOME.north(6).down()) ? SOLID : SEA.at(p)));
        assertFalse(Shoreline.wide(HOME, NORTH, p -> p.getZ() < HOME.getZ() - 3 ? BLOCKED : SEA.at(p)));
        assertNull(BoatCrossing.launch(Vec3d.ofBottomCenter(HOME), NORTH, false, sparse));
        assertFalse(new SurfaceCourse().startSwim(HOME, NORTH, 1, sparse));
    }

    @Test void aWetCornerLeadingBackOntoTheBeachIsNotAPlannedCrossing() {
        // A triangular notch in a thin strip of sand. A diagonal hits a
        // wet block followed by two dry treads, all on the same shoreline.
        ShoreExit.Probe notch = p -> {
            if (p.getY() >= 63) return OPEN;
            if (p.getZ() < HOME.getZ() - 1 || p.getZ() == HOME.getZ() - 1 && p.getX() <= HOME.getX() + 1)
                return WATER;
            return SOLID;
        };
        assertFalse(new SurfaceCourse().startSwim(HOME, -Math.PI / 3, 5, notch));
        var stream = (ShoreExit.Probe) p -> p.getY() >= 63 ? OPEN
            : p.getZ() == HOME.getZ() - 1 ? WATER : SOLID;
        var course = new SurfaceCourse();
        assertTrue(course.startSwim(HOME, NORTH, 5, stream), "a genuine short stream is still usable");
        assertEquals(HOME.north(2), course.swimBank());
    }

    @Test void requireWetContactAndGroundOnTheActualTreadBeforeHandingOffToTheExit() {
        ShoreExit.Probe stream = p -> p.getY() >= 63 ? OPEN : p.getZ() < HOME.getZ()
            && p.getZ() > HOME.getZ() - 4 ? WATER : SOLID;
        for (boolean wet : new boolean[]{true, false}) {
            var course = new SurfaceCourse();
            assertTrue(course.startSwim(HOME, NORTH, 5, stream));
            BlockPos bank = course.swimBank();
            var end = Vec3d.ofBottomCenter(bank);
            assertEquals(bank, course.swimTarget(end.add(0, 0, 2), false, wet, 8, stream));
            assertEquals(bank, course.swimTarget(end.add(0, 0, .65), true, false, 14, stream));
            assertFalse(course.landedAfterSwim(bank.south(), bank, stream));
            assertFalse(course.landedAfterSwim(bank.up(), bank, stream));
            assertNull(course.swimTarget(end, true, false, 19, stream));
            assertEquals(wet, course.landedAfterSwim(bank, bank, stream));
            assertFalse(course.landedAfterSwim(bank, bank, p -> p.equals(bank) ? BLOCKED : stream.at(p)));
        }
    }

    @Test void freshBoatOpensOneHullCheckOnTheSameBankAndStaysWithTheJourney() {
        var eye = new Task("eye", TaskKind.EYE, "search:12", 3, null, true, "model");
        var walk = new Task("walk", TaskKind.NAVIGATE, "travel", 2, HOME.north(90), true, "model");
        var water = new Task("water", TaskKind.FILL_WATER, "water", 1, HOME.north(70), true, "model");
        assertFalse(TaskRunner.boatJourney(eye, false), "a launch or pickup is not a travel leg");
        assertTrue(TaskRunner.boatJourney(eye, true));
        assertTrue(TaskRunner.boatJourney(walk, true));
        assertFalse(TaskRunner.boatJourney(water, true));
        var exit = new ShoreExit();
        assertNotNull(exit.survey(HOME, NORTH, 1, SEA, false));
        assertNull(exit.survey(HOME, NORTH, 18, SEA, false));
        assertNotNull(exit.survey(HOME, NORTH, 20, SEA, true));
        assertNull(exit.survey(HOME, NORTH, 45, SEA, true));
        var plan = BoatCrossing.launch(Vec3d.ofBottomCenter(HOME), NORTH, false, SEA);
        assertNotNull(plan);
        assertEquals(NORTH, plan.bearing(), 1e-6);
        assertNull(BoatCrossing.launch(Vec3d.ofBottomCenter(HOME), NORTH, false,
            p -> p.getZ() == HOME.getZ() - 5 && p.getY() == 64 ? BLOCKED : SEA.at(p)));
    }

    @Test void obliqueLaunchNeedsObservedAirAndWaterAcrossTheWholeHull() {
        for (int degrees : new int[]{90, 72, 77, 45, 50, 103, 133}) {
            double bearing = Math.toRadians(degrees);
            for (var pos : new Vec3d[]{new Vec3d(.5, 64, .5), new Vec3d(.1, 64, .1),
                    new Vec3d(.3, 64, .9), new Vec3d(.82, 64, .1)}) {
                var view = new ChannelSightTest.View(63);
                var eye = pos.add(0, 1.62, 0);
                view.yaw = 90 - degrees;
                assertNull(BoatCrossing.launch(pos, bearing, false, view));
                for (int row = 1; row <= 10; row += 3) {
                    view.pitch = row == 1 ? 26 : 12;
                    ShoreExit.inspectBand(pos, 63, bearing, row, view.seen::contains, p -> view.at(p) == SOLID,
                        target -> view.look(eye, target));
                }
                String label = "bearing " + degrees + " from " + pos;
                var plan = BoatCrossing.launch(pos, bearing, false, view);
                assertNotNull(plan, label);
                assertEquals(bearing, plan.bearing(), 1e-6, label);
            }
        }
    }

    private static void tread(Perception sight, BlockPos p) {
        sight.recordObserved(p.down(), Blocks.SAND.getDefaultState(), false);
        for (int dy = 0; dy <= 2; dy++) sight.recordObserved(p.up(dy), Blocks.AIR.getDefaultState(), false);
    }

    private static Pathfinder.Plan walk(Shoreline shore, Perception sight, BlockPos feet, double heading, int tick, boolean boat) {
        return shore.approach(new Pathfinder(), sight, null, feet, heading, boat, tick,
            p -> TaskRunner.terrainCell(sight.getObserved(p)), p -> true);
    }

    @Test void keepOneSideAlongUnevenSandThenReportTheMissingBoatAndRememberOnReissue() {
        var shore = new Shoreline();
        var sight = new Perception(null, false);
        for (int x = -24; x <= 24; x++) tread(sight, HOME.east(x).up(Math.abs(x / 3) % 2));
        BlockPos feet = HOME;
        int side = 0;
        for (int i = 0; i < 3; i++) {
            var plan = walk(shore, sight, feet, NORTH + .05 * i, i * 44, false);
            assertNotNull(plan);
            assertTrue(shore.owns(plan));
            assertTrue(plan.complete());
            int dx = plan.bestNode().getX() - feet.getX();
            if (side == 0) side = Integer.signum(dx);
            assertTrue(side * dx >= 5);
            for (var step : plan.steps()) {
                assertTrue(step.toBreak().isEmpty() && step.toPlace().isEmpty());
                assertTrue(Math.abs(step.to().getY() - step.from().getY()) <= 1);
            }
            feet = plan.bestNode();
        }
        assertTrue(shore.status().contains("no boat"));
        assertNull(walk(shore, sight, feet, NORTH, 181, false));
        assertTrue(shore.blocked());
        assertTrue(shore.report().contains("no boat"));
        assertNull(walk(shore, sight, HOME, NORTH, 211, false));
        assertNotNull(walk(shore, sight, HOME, NORTH, 242, true));
        assertFalse(shore.blocked());
        assertFalse(shore.report().contains("no boat"));
    }

    @Test void anUnseenGapOrAHigherViewOfTheSameSpotCannotCountAsAPassage() {
        var shore = new Shoreline();
        var sight = new Perception(null, false);
        for (int x = 0; x <= 10; x++) if (x != 3) tread(sight, HOME.east(x));
        assertNull(walk(shore, sight, HOME, NORTH, 1, false));
        assertFalse(shore.blocked());
        assertNull(walk(shore, sight, HOME, NORTH, 2, false));
        assertFalse(shore.blocked());
        assertNull(walk(shore, sight, HOME, NORTH, 31, false));
        assertTrue(shore.blocked());
        tread(sight, HOME.east(3));
        var onward = walk(shore, sight, HOME, 0, 40, false);
        assertNotNull(onward, "a genuinely different direction is an independent approach");
        assertTrue(onward.bestNode().getX() >= HOME.getX() + 5);
    }

    @Test void freshEvidenceOfABendReopensARefusedBankWithoutAnotherSidewaysWalk() {
        var shore = new Shoreline();
        var sight = new Perception(null, false);
        for (int x = 0; x <= 2; x++) tread(sight, HOME.east(x));
        assertNull(walk(shore, sight, HOME, NORTH, 1, false));
        assertNull(walk(shore, sight, HOME, NORTH, 31, false));
        assertTrue(shore.blocked());
        for (int z = 1; z <= 6; z++) tread(sight, HOME.east(2).north(z));
        var bypass = walk(shore, sight, HOME, NORTH, 32, false);
        assertNotNull(bypass);
        assertEquals(HOME.east(2).north(5), bypass.bestNode());
    }
}
