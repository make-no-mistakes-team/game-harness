package io.gameharness.survival;

import static io.gameharness.survival.ChannelSwim.Action.*;
import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

class ChannelSwimTest {
    private static final BlockPos HOME = new BlockPos(-7, 63, 18);
    private static final ChannelSwim.Condition WELL = new ChannelSwim.Condition(20, 20, 300, false, false);
    private static final ChannelSwim.Condition HURT = new ChannelSwim.Condition(13, 19, 300, false, true);

    private static ShoreExit.Probe reach(int width) {
        return p -> {
            int east = p.getX() - HOME.getX();
            if (p.getY() >= HOME.getY()) return OPEN;
            return east > 0 && east < width ? WATER : SOLID;
        };
    }

    private static Vec3d at(double x, double z) {
        return Vec3d.ofBottomCenter(HOME).add(x, 0, z);
    }

    @Test void travelToTheFarShoreAndHandOffInlandBeforeResumingTheTree() {
        for (int span : new int[]{30, 45, 60}) {
            var course = new SurfaceCourse();
            var crossing = course.channel;
            var beach = reach(span);
            var tree = HOME.east(span + 4).up(3);
            var bank = HOME.east(span);
            assertFalse(course.startSwim(HOME, 0, 0, beach));
            assertTrue(crossing.begin(HOME, tree, 1, WELL, beach));
            for (int t = 0; t < span * 6; t++) {
                double east = t / 6.0;
                var step = crossing.tick(at(east, 0), t == 0, t > 0, t + 2, WELL, true, beach);
                assertEquals(SWIM, step.action(), "shore distance " + span + ", tick " + t);
                assertEquals(bank, crossing.bank());
                assertTrue(course.swimming());
                assertTrue(step.target().getX() + .5 > at(east, 0).x);
                assertTrue(step.target().getX() <= bank.getX());
            }
            int tick = span * 6 + 2;
            var arrival = crossing.tick(at(span, 0), true, false, tick, WELL, true, beach);
            assertEquals(LAND, arrival.action());
            assertEquals(bank, arrival.target());
            course.stopSwim(tick);
            var shore = new ShoreExit();
            shore.land(arrival.target(), arrival.bearing(), tick);
            for (int n = 0; n <= 3; n++) {
                var step = shore.tick(at(span + n, 0), false, true, tick + n, Math.PI, beach);
                if (n < 3) assertEquals(bank.east(n + 1), step.target());
                else assertNull(step);
            }
            assertTrue(shore.arrived());
            assertTrue(shore.avoidsReturn(tick + 5, Math.PI));
            assertFalse(course.canInspectChannel(tick + 6));
            assertFalse(course.startSwim(bank, Math.PI, tick + 6, beach));
        }
    }

    @Test void doNotReplaceAnObservedDestinationWithACloseIsletOrAnUnseenLanding() {
        var crossing = new ChannelSwim();
        var tree = HOME.east(52);
        assertFalse(ChannelSwim.toward(HOME, tree, HOME.east(11)));
        assertFalse(ChannelSwim.toward(HOME, tree, HOME.west(48)));
        assertFalse(ChannelSwim.toward(HOME, tree, HOME.east(40).south(27)));
        assertTrue(crossing.begin(HOME, tree, 1, WELL, reach(11)));
        for (int i = 0; i < 36; i++) {
            var step = crossing.tick(at(0, 0), true, false, i + 2, WELL, true, reach(11));
            assertEquals(LOOK, step.action());
            assertFalse(crossing.committed());
        }
        assertEquals(ABORT, crossing.tick(at(0, 0), true, false, 38, WELL, true, reach(11)).action());
        assertFalse(crossing.begin(HOME, tree, 39, WELL, reach(50)));
        ShoreExit.Probe noAir = p -> p.getX() > HOME.getX() + 42 && p.getY() > HOME.getY()
            ? BLOCKED : reach(50).at(p);
        assertTrue(crossing.begin(HOME, tree, 150, WELL, noAir));
        assertEquals(LOOK, crossing.tick(at(0, 0), true, false, 151, WELL, true, noAir).action());
        assertEquals(SWIM, crossing.tick(at(0, 0), true, false, 152, WELL, true, reach(50)).action());
    }

    @Test void aMissingStretchOrOneWayDropCannotAuthorizeASwim() {
        var tree = HOME.east(47);
        var crossing = new ChannelSwim();
        var water = reach(43);
        assertFalse(crossing.begin(HOME.up(), tree, 1, WELL, water));
        assertFalse(crossing.begin(HOME, tree, 2, WELL, p ->
            p.getX() < HOME.getX() ? BLOCKED : water.at(p)));
        ShoreExit.Probe gap = p -> p.getX() == HOME.getX() + 3 ? BLOCKED : water.at(p);
        assertTrue(crossing.begin(HOME, tree, 3, WELL, gap));
        assertEquals(LOOK, crossing.tick(at(0, 0), true, false, 4, WELL, true, gap).action());
        assertEquals(SWIM, crossing.tick(at(0, 0), true, false, 5, WELL, true, water).action());
    }

    @Test void preferALowReversibleEntryBesideAHighShelf() {
        var low = HOME.south();
        ShoreExit.Probe shelf = p -> {
            if (p.getZ() == HOME.getZ() + 1) return reach(40).at(p);
            if (p.getZ() != HOME.getZ()) return BLOCKED;
            if (p.getX() == HOME.getX()) return p.getY() <= HOME.getY() ? SOLID : OPEN;
            return BLOCKED;
        };
        assertEquals(low, ChannelSwim.entry(HOME.up(), HOME.east(43).south(), shelf));
    }

    @Test void correctionAroundAClosedCellKeepsTheSameLanding() {
        var crossing = new ChannelSwim();
        var water = reach(36);
        assertTrue(crossing.begin(HOME, HOME.east(40), 1, WELL, water));
        crossing.tick(at(0, 0), true, false, 2, WELL, true, water);
        var bank = crossing.bank();
        ShoreExit.Probe changed = p -> p.getX() == HOME.getX() + 12 && p.getZ() == HOME.getZ()
            ? BLOCKED : water.at(p);
        var flank = crossing.tick(at(8, 0), false, true, 41, WELL, true, changed);
        assertEquals(SWIM, flank.action());
        assertNotEquals(HOME.getZ(), flank.target().getZ());
        assertEquals(bank, crossing.bank());
        var onward = crossing.tick(at(14, 2), false, true, 82, WELL, true, changed);
        assertEquals(SWIM, onward.action());
        assertEquals(bank, crossing.bank());
        assertTrue(onward.target().getZ() < HOME.getZ() + 2);
    }

    @Test void anInjuryOrChangedOrderEarlyReturnsAlongWitnessedWaterButLateHandoffFinishesAshore() {
        for (boolean changedOrder : new boolean[]{true, false}) {
            var crossing = new ChannelSwim();
            var water = reach(40);
            assertTrue(crossing.begin(HOME, HOME.east(46), 1, WELL, water));
            for (int n = 0; n <= 14; n++)
                crossing.tick(at(n, 0), n == 0, n > 0, 2 + n, WELL, true, water);
            for (int n = 14; n > 0; n--) {
                var step = crossing.tick(at(n, 0), false, true, 32 - n, changedOrder ? WELL : HURT,
                    !changedOrder, water);
                assertEquals(RETURN, step.action());
                assertTrue(step.target().getX() < HOME.getX() + n);
            }
            var back = crossing.tick(at(0, 0), true, false, 32, WELL, false, water);
            assertEquals(LAND, back.action());
            assertEquals(HOME, back.target());
        }
        var crossing = new ChannelSwim();
        var water = reach(40);
        assertTrue(crossing.begin(HOME, HOME.east(42), 1, WELL, water));
        crossing.tick(at(0, 0), true, false, 2, WELL, true, water);
        assertEquals(SWIM, crossing.tick(at(31, 0), false, true, 35, WELL, false, water).action());
    }

    @Test void aChangedLandingReversesButUrgentAirThreatAndAStaleSessionReleaseControl() {
        for (var unfit : new ChannelSwim.Condition[]{HURT, new ChannelSwim.Condition(20, 9, 300, false, false),
                new ChannelSwim.Condition(20, 18, 140, false, false), new ChannelSwim.Condition(20, 20, 300, true, false)}) {
            assertFalse(new ChannelSwim().begin(HOME, HOME.east(40), 0, unfit, reach(38)));
        }
        assertTrue(new ChannelSwim.Condition(20, 10, 300, false, false).ready());
        for (int mode = 0; mode < 4; mode++) {
            var crossing = new ChannelSwim();
            var water = reach(38);
            assertTrue(crossing.begin(HOME, HOME.east(40), 0, WELL, water));
            crossing.tick(at(0, 0), true, false, 1, WELL, true, water);
            crossing.tick(at(5, 0), false, true, 31, WELL, true, water);
            var risk = mode == 1 ? new ChannelSwim.Condition(20, 20, 95, false, false)
                : mode == 2 ? new ChannelSwim.Condition(19, 19, 290, true, false) : WELL;
            var step = crossing.tick(at(9, 0), false, true, mode == 3 ? 115 : 56, risk, true,
                p -> p.equals(HOME.east(38).down()) ? BLOCKED : water.at(p));
            assertEquals(mode == 0 ? RETURN : ABORT, step.action());
        }
    }

    @Test void sparseSightMustEarnEachNextLegWithoutAssumingTheWholeChannelIsClear() {
        var crossing = new ChannelSwim();
        var tree = HOME.east(60).up(3);
        var terrain = reach(55);
        var seen = new java.util.HashSet<BlockPos>();
        ShoreExit.Probe visible = p -> seen.contains(p) ? terrain.at(p) : BLOCKED;
        for (int x = -1; x <= 1; x++) for (int y = -1; y <= 2; y++)
            seen.add(HOME.add(x, y, 0));
        assertTrue(crossing.begin(HOME, tree, 1, WELL, visible));
        double east = 0;
        boolean began = false, arrived = false;
        for (int tick = 2; tick < 600; tick++) {
            Vec3d pos = at(east, 0);
            crossing.inspect(pos, seen::contains, p -> visible.at(p) == SOLID,
                target -> seen.add(BlockPos.ofFloored(target)));
            var step = crossing.tick(pos, east == 0 || east >= 55, east > 0 && east < 55,
                tick, WELL, true, visible);
            if (step.action() == LOOK) continue;
            if (step.action() == LAND) {
                arrived = true;
                break;
            }
            assertEquals(SWIM, step.action(), "crossing interrupted at " + east);
            if (!began) {
                assertTrue(ShoreExit.dry(HOME.east(55), visible));
                assertFalse(seen.contains(HOME.east(28).down()));
                began = true;
            }
            assertTrue(ShoreExit.clearLane(pos, Vec3d.ofBottomCenter(step.target()),
                HOME.getY() - 1, .3, false, visible));
            east += .125;
        }
        assertTrue(began);
        assertTrue(arrived);
    }

    @Test void aMissingMiddleBandForcesAReturnInsteadOfChasingTheDestinationBlindly() {
        var crossing = new ChannelSwim();
        var water = reach(42);
        assertTrue(crossing.begin(HOME, HOME.east(46), 1, WELL, water));
        for (int i = 0; i <= 12; i++)
            crossing.tick(at(i, 0), i == 0, i != 0, i + 2, WELL, true, water);
        ShoreExit.Probe gap = p -> p.getX() == HOME.getX() + 14 ? BLOCKED : water.at(p);
        for (int i = 0; i < 15; i++)
            assertEquals(LOOK, crossing.tick(at(12, 0), false, true, 16 + i, WELL, true, gap).action());
        assertEquals(RETURN, crossing.tick(at(12, 0), false, true, 31, WELL, true, gap).action());
    }

    @Test void sparseDiagonalSightIncludesBothShouldersOfTheRollingLane() {
        for (int dz : new int[]{-32, 27, 38}) {
            var crossing = new ChannelSwim();
            var terrain = reach(37);
            var seen = new java.util.HashSet<BlockPos>();
            for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) for (int y = -1; y <= 2; y++)
                seen.add(HOME.add(x, y, z));
            ShoreExit.Probe visible = p -> seen.contains(p) ? terrain.at(p) : BLOCKED;
            Vec3d pos = at(0, 0);
            assertTrue(crossing.begin(HOME, HOME.east(42).south(dz).up(3), 1, WELL, visible));
            boolean landed = false;
            for (int tick = 2; tick < 620; tick++) {
                crossing.inspect(pos, seen::contains, p -> visible.at(p) == SOLID,
                    target -> seen.add(BlockPos.ofFloored(target)));
                boolean wet = pos.x > HOME.getX() + .75 && pos.x < HOME.getX() + 37.25;
                var step = crossing.tick(pos, !wet, wet, tick, WELL, true, visible);
                if (step.action() == LOOK) continue;
                if (step.action() == LAND) {
                    assertEquals(HOME.getX() + 37, step.target().getX());
                    landed = true;
                    break;
                }
                assertEquals(SWIM, step.action(), "bearing offset " + dz + " at " + pos + " on tick " + tick);
                Vec3d direction = Vec3d.ofBottomCenter(step.target()).subtract(pos).multiply(1, 0, 1).normalize();
                pos = pos.add(direction.multiply(.13));
            }
            assertTrue(landed);
        }
    }

    @Test void onlyTheBoundTreeOrAnObservedSurfaceWaypointCanAdmitThisCrossing() {
        var tree = HOME.east(55).up(4);
        var wood = new TaskRunner.Task("wood", TaskRunner.TaskKind.GATHER_WOOD, "logs", 4, null, true, "model");
        var walk = new TaskRunner.Task("walk", TaskRunner.TaskKind.NAVIGATE, "grove", 3, tree, true, "model");
        var mine = new TaskRunner.Task("ore", TaskRunner.TaskKind.MINE_ORE, "coal", 3, tree, true, "model");
        assertTrue(TaskRunner.channelObjective(wood, tree, tree, false, true, false));
        assertFalse(TaskRunner.channelObjective(wood, tree.west(), tree, false, true, false));
        assertFalse(TaskRunner.channelObjective(wood, tree, tree, false, false, true));
        assertTrue(TaskRunner.channelObjective(walk, null, tree, true, false, true));
        assertFalse(TaskRunner.channelObjective(walk, null, tree, true, false, false));
        assertFalse(TaskRunner.channelObjective(walk, null, tree, false, true, true));
        assertFalse(TaskRunner.channelObjective(walk, null, tree.south(), true, true, true));
        assertFalse(TaskRunner.channelObjective(mine, tree, tree, false, true, true));
    }

    @Test void interruptedInspectionCannotLaunchAndStationarySwimmingHasABoundedRecovery() {
        var course = new SurfaceCourse();
        var water = reach(40);
        var crossing = course.channel;
        assertTrue(crossing.begin(HOME, HOME.east(45), 1, WELL, water));
        assertEquals(ABORT, crossing.tick(at(0, 0), true, false, 2, WELL, false, water).action());
        assertFalse(course.swimming());
        assertTrue(crossing.begin(HOME, HOME.east(45), 140, WELL, water));
        for (int i = 0; i <= 8; i++) crossing.tick(at(i, 0), i == 0, i != 0, 141 + i, WELL, true, water);
        for (int i = 1; i < 55; i++)
            assertEquals(SWIM, crossing.tick(at(8, 0), false, true, 149 + i, WELL, true, water).action());
        assertEquals(RETURN, crossing.tick(at(8, 0), false, true, 204, WELL, true, water).action());
        assertEquals(HOME, course.swimBank());
        course.reset();
        assertFalse(course.swimming());
        assertFalse(crossing.active());
    }

    @Test void theOrdinaryShortCrossingCannotUndoTheFarBankDecision() {
        var water = reach(11);
        var tree = HOME.east(52);
        ShoreExit.Probe islet = p -> p.getX() >= HOME.getX() + 13 && p.getY() < HOME.getY() ? WATER : water.at(p);
        assertTrue(new SurfaceCourse().startSwim(HOME, 0, 1, islet), "two dry treads suffice for ordinary travel");
        assertFalse(new SurfaceCourse().startSwim(HOME, 0, 1, islet, tree));
        assertTrue(new SurfaceCourse().startSwim(HOME, 0, 1, water, tree), "a walkable onward bank is useful");
    }

    private static TaskRunner.ChannelApproach waypoint(SurfaceCourse course, ShoreExit shore, int tick,
                                                         ShoreExit.Probe view) {
        BlockPos goal = HOME.east(52);
        Task order = new Task("across", TaskKind.NAVIGATE, "grove", 3, goal, true, "model");
        assertTrue(TaskRunner.channelObjective(order, null, goal, true, false, ShoreExit.dry(goal, view)));
        return TaskRunner.destinationChannel(order, course, shore, at(0, 0), goal, tick, WELL, view,
            step -> fail("already at a low launch"));
    }

    @Test void overlandWaypointTakesAnObservedShortCrossingBeforeASurveyOrAContour() {
        var water = reach(11);
        for (boolean afterSurvey : new boolean[]{false, true}) {
            var course = new SurfaceCourse();
            var shore = new ShoreExit();
            if (afterSurvey) {
                ShoreExit.Probe hidden = p -> p.getX() == HOME.getX() + 14 ? BLOCKED : water.at(p);
                assertNotNull(waypoint(course, shore, 1, hidden));
                assertTrue(course.channel.active());
                for (int tick = 2; tick <= 38; tick++) {
                    var decision = course.channel.tick(at(0, 0), true, false, tick, WELL, true, hidden);
                    assertEquals(tick < 38 ? LOOK : ABORT, decision.action());
                }
            }
            int start = afterSurvey ? 39 : 1;
            var approach = waypoint(course, shore, start, water);
            assertNotNull(approach);
            assertNull(approach.tread(), "a closed long survey cannot send a usable short crossing to the bank walk");
            assertFalse(course.channel.active(), "an entirely witnessed short river needs no long survey");
            assertFalse(course.bankWalk.following(HOME.east(52)));
            assertTrue(course.preparingSwim());
            var bank = HOME.east(11);
            assertEquals(bank, course.swimBank());
            for (int n = 0; n < 11; n++)
                assertEquals(bank, course.swimTarget(at(n, 0), n == 0, start + n * 5, water));
            assertNull(course.swimTarget(at(11, 0), true, start + 55, water));
            shore.land(bank, course.swimBearing(), start + 55);
            assertEquals(bank.east(), shore.tick(at(11, 0), false, true, start + 55, Math.PI, water).target());
        }
    }

    @Test void anIsletOrMissingWaterCannotPreemptTheDestinationSurvey() {
        var river = reach(11);
        for (int condition : new int[]{0, 1}) {
            ShoreExit.Probe view = p -> {
                int east = p.getX() - HOME.getX();
                if (condition == 0 && east >= 13 && east < 47 && p.getY() < HOME.getY()) return WATER;
                if (condition == 1 && east == 7) return BLOCKED;
                return river.at(p);
            };
            var course = new SurfaceCourse();
            var approach = waypoint(course, new ShoreExit(), 1, view);
            assertNotNull(approach);
            assertTrue(course.channel.active());
            assertFalse(course.preparingSwim());
            assertNull(approach.tread());
        }
    }

    @Test void aShortObliqueIsletMustNotStealTheDirectCrossingToTheDestination() {
        var beach = reach(28);
        BlockPos goal = HOME.east(30);
        var order = new Task("across", TaskKind.NAVIGATE, "grove", 2, goal, true, "model");
        for (int east : new int[]{18, 21, 24}) {
            BlockPos islet = HOME.east(east).south(4);
            ShoreExit.Probe view = p -> p.equals(islet.down()) || p.equals(islet.east().down())
                ? SOLID : beach.at(p);
            var course = new SurfaceCourse();
            var shore = new ShoreExit();
            assertTrue(TaskRunner.channelObjective(order, null, goal, true, false, ShoreExit.dry(goal, view)));
            var decision = TaskRunner.destinationChannel(order, course, shore, at(0, 0), goal, 1, WELL, view,
                step -> fail("already at a low launch"));
            assertNotNull(decision);
            assertNull(decision.tread());
            assertFalse(course.preparingSwim(), "intervening stop " + course.swimBank());
            var bank = HOME.east(28);
            for (int i = 0; i <= 28; i++) {
                var step = course.channel.tick(at(i, 0), i == 0 || i == 28, i > 0 && i < 28, i * 6 + 2, WELL, true, view);
                assertEquals(i < 28 ? SWIM : LAND, step.action());
                if (i < 28) assertEquals(bank, course.swimBank());
                else {
                    assertEquals(bank, step.target());
                    shore.land(step.target(), step.bearing(), 170);
                    assertEquals(bank.east(), shore.tick(at(i, 0), false, true, 171, Math.PI, view).target());
                }
            }
        }
    }

    @Test void aSurveyWaitsForAnOnwardBankWhenOnlyAnInterveningIsletIsVisible() {
        var beach = reach(28);
        BlockPos goal = HOME.east(30), islet = HOME.east(18).south(4);
        ShoreExit.Probe view = p -> p.equals(islet.down()) || p.equals(islet.east().down())
            ? SOLID : p.getX() >= HOME.getX() + 28 && p.getX() < goal.getX() ? BLOCKED : beach.at(p);
        var course = new SurfaceCourse();
        var order = new Task("across", TaskKind.NAVIGATE, "grove", 2, goal, true, "model");
        assertNotNull(TaskRunner.destinationChannel(order, course, new ShoreExit(), at(0, 0), goal, 1, WELL, view,
            step -> fail("already at a low launch")));
        assertTrue(course.channel.active());
        assertEquals(LOOK, course.channel.tick(at(0, 0), true, false, 2, WELL, true, view).action());
        assertEquals(SWIM, course.channel.tick(at(0, 0), true, false, 3, WELL, true, beach).action());
        assertEquals(HOME.east(28), course.swimBank());
    }

    @Test void aShortCrossingCanFinishNearItsTargetWithoutFourExtraInlandSteps() {
        var river = reach(18);
        BlockPos goal = HOME.east(20);
        ShoreExit.Probe view = p -> p.getX() > goal.getX() ? BLOCKED : river.at(p);
        var course = new SurfaceCourse();
        var order = new Task("across", TaskKind.NAVIGATE, "grove", 2, goal, true, "model");
        assertNotNull(TaskRunner.destinationChannel(order, course, new ShoreExit(), at(0, 0), goal, 1, WELL, view,
            step -> fail("already at a low launch")));
        assertTrue(course.preparingSwim());
        assertEquals(HOME.east(18), course.swimBank());
    }

    @Test void aNewTrunkCanAlsoDisplaceAShortDestinationCrossingUntilWaterContact() {
        var river = reach(11);
        var wood = new Task("wood", TaskKind.GATHER_WOOD, "logs", 4, null, true, "model");
        for (boolean wet : new boolean[]{false, true}) {
            var course = new SurfaceCourse();
            assertNotNull(TaskRunner.destinationChannel(wood, course, new ShoreExit(), at(0, 0), HOME.east(52),
                1, WELL, river, p -> fail("no approach needed")));
            assertTrue(course.preparingSwim());
            assertEquals(HOME.east(11), course.swimTarget(at(0, 0), true, 1, river));
            if (wet) assertNotNull(course.swimTarget(at(2, 0), false, 8, river));
            var log = TaskRunner.launchTrunk(course, wood, true, 9, site -> HOME.west());
            assertEquals(wet ? null : HOME.west(), log);
            assertEquals(wet, course.swimming());
        }
    }

    @Test void launchWalkAndDrySurveyYieldToADirectTrunkOnlyWithinTheRequestedGrove() {
        var water = reach(37);
        var tree = HOME.east(42);
        var nearby = HOME.west(2);
        var access = new TrunkAccess();
        var logs = new Task("logs", TaskKind.GATHER_BLOCK, "logs", 4, tree, true, "model");
        var wood = new Task("wood", TaskKind.GATHER_WOOD, "logs", 4, null, true, "model");
        var unbound = new Task("grove", TaskKind.GATHER_BLOCK, "minecraft:wood", 4, null, true, "model");
        var species = new Task("oak", TaskKind.GATHER_BLOCK, "oak_log", 4, tree, true, "model");
        assertTrue(TaskRunner.channelObjective(logs, tree, tree, false, true, false));
        assertFalse(TaskRunner.channelObjective(logs, nearby, nearby, false, true, false));
        assertFalse(TaskRunner.channelObjective(species, tree, tree, false, true, false));
        for (var order : List.of(wood, unbound)) {
            for (boolean selected : new boolean[]{false, true}) {
                var course = new SurfaceCourse();
                var crossing = course.channel;
                assertTrue(crossing.begin(HOME, tree, 1, WELL, water));
                if (selected) assertEquals(SWIM, crossing.tick(at(0, 0), true, false, 2, WELL, true, water).action());
                assertNull(TaskRunner.launchTrunk(course, logs, true, 3, site -> {
                    assertEquals(tree, site);
                    return nearby;
                }));
                assertNull(TaskRunner.launchTrunk(course, order, true, 4,
                    site -> access.nearby(List.of(tree, nearby), HOME, site, null, 4, true,
                        p -> true, p -> false, p -> true)), "a screened log cannot interrupt");
                assertTrue(crossing.active());
                assertEquals(nearby, TaskRunner.launchTrunk(course, order, true, 5,
                    site -> access.nearby(List.of(tree, nearby), HOME, site, null, 5, true,
                        p -> true, p -> true, p -> false)));
                assertFalse(crossing.active());
                assertFalse(crossing.committed());
            }
        }
        var course = new SurfaceCourse();
        var wet = course.channel;
        assertTrue(wet.begin(HOME, tree, 1, WELL, water));
        wet.tick(at(0, 0), true, false, 2, WELL, true, water);
        wet.tick(at(2, 0), false, true, 9, WELL, true, water);
        assertNull(TaskRunner.launchTrunk(course, wood, false, 10, site -> fail("wet")));
        assertNull(TaskRunner.launchTrunk(course, wood, true, 11, site -> fail("already crossed")));
        assertTrue(wet.committed());
    }

    @Test void dryBankWaitsLongerForCameraTurnBeforeAborting() {
        var water = reach(40);
        var crossing = new ChannelSwim();
        assertTrue(crossing.begin(HOME, HOME.east(45), 10, WELL, water));
        // Commit on tick 11 while dry.
        assertEquals(SWIM, crossing.tick(at(0, 0), true, false, 11, WELL, true, water).action());
        // Temporarily occlude the near water cell so leg(...) returns null while still dry.
        ShoreExit.Probe unseen = p -> p.getX() >= HOME.getX() + 2 && p.getX() <= HOME.getX() + 9
            && Math.abs(p.getZ() - HOME.getZ()) <= 5 ? BLOCKED : water.at(p);
        for (int i = 0; i < 20; i++) {
            assertEquals(LOOK, crossing.tick(at(0, 0), true, false, 12 + i, WELL, true, unseen).action(), "tick " + i);
        }
        // Once the scan completes on tick 32 (still under the 28-tick dry wait), swimming resumes without aborting.
        assertEquals(SWIM, crossing.tick(at(0, 0), true, false, 32, WELL, true, water).action());
    }

    @Test void ledgerReplacesTheQuotaWhileThePhysicalTripKeepsItsBankOnlyForACompatibleGrove() {
        var tree = HOME.east(44);
        var initial = new Task("wood", TaskKind.GATHER_WOOD, "logs", 3, null, true, "model");
        var larger = new Task("more", TaskKind.GATHER_WOOD, "logs", 8, null, true, "model");
        var site = new Task("grove", TaskKind.GATHER_BLOCK, "log", 6, tree.north(), true, "model");
        var other = new Task("other", TaskKind.GATHER_BLOCK, "logs", 8, HOME, true, "model");
        var exact = new Task("oak", TaskKind.GATHER_BLOCK, "oak_log", 3, tree, true, "model");
        var mine = new Task("mine", TaskKind.MINE_ORE, "iron", 3, tree, true, "model");
        for (var next : List.of(larger, site, other, exact, mine)) {
            var queue = new ArrayDeque<Task>();
            var orders = new OrderLedger();
            assertTrue(orders.admit(null, false, queue, List.of(initial), false, null, 0, 1, t -> false, r -> {})
                .admission().accepted());
            var active = queue.removeFirst();
            var crossing = new ChannelSwim();
            var water = reach(40);
            assertTrue(crossing.begin(HOME, tree, 2, WELL, water));
            for (int i = 0; i <= 8; i++) crossing.tick(at(i, 0), i == 0, i != 0, 3 + i, WELL, true, water);
            var change = orders.admit(active, false, queue, List.of(next), true, null, 7, 12, t -> false, r -> {});
            assertTrue(change.admission().accepted(), change.admission().reason());
            assertTrue(change.replacing());
            assertNull(change.retained());
            boolean same = TaskRunner.sameChannel(active, queue.peekFirst(), crossing.objective());
            var step = crossing.tick(at(9, 0), false, true, 13, WELL, same, water);
            assertEquals(next == larger || next == site ? SWIM : RETURN, step.action(), next.id());
            assertEquals(next, queue.peekFirst(), "the pending order still owns the new quantity");
        }
    }
}
