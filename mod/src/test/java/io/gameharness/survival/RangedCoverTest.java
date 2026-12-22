package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class RangedCoverTest {
    private static final BlockPos FEET = new BlockPos(0, 64, 0);
    private static final Vec3d HERE = Vec3d.ofBottomCenter(FEET);
    private static final Vec3d FLIGHT = HERE.add(0, 1, -8);
    private static final ThreatInfo BYSTANDER = new ThreatInfo(7, ThreatKind.ZOMBIE,
        .5, 63, 5, 0, 0, 0, 4.5, 0, false, false, false, 0);

    /** A cliff on two sides, dirt behind and a two-high bank on the right. */
    private static CellProbe cliff(boolean opened, CellKind runout) {
        return (x, y, z) -> {
            if (x < 0 || z < 0) return y < 64 ? WATER : PASSABLE;
            if (z > 0) return SOLID;
            if (x == 0) return y < 64 ? SOLID : PASSABLE;
            if (x == 1) return y < (opened ? 65 : 66) ? SOLID : PASSABLE;
            return y < 65 ? runout : PASSABLE;
        };
    }

    @Test void afterLosingTheThrowerCoverUsesTheFlightAndAnUpperAnchorOverWater() {
        var course = new RetreatCourse();
        var contacts = List.of(BYSTANDER);
        course.watchTrident(10, null, FLIGHT);
        course.watchTrident(32, tridentThreat(contacts), null);
        assertNull(tridentThreat(contacts));
        assertTrue(evaluateEscapeBearings(.5, 64, .5, contacts, cliff(false, SOLID), course, 0).trapped());
        BlockPos wall = RangedCover.wall(FEET, course.tridentSource());
        assertEquals(FEET.north(), wall, "face the incoming flight even when a different drowned is visible");
        var first = RangedCover.next(wall, 2, p -> false, wall.up()::equals, p -> false);
        assertEquals(wall.up(), first);
        var second = RangedCover.next(wall, 2, first::equals, wall::equals, p -> false);
        assertEquals(wall, second, "the upper panel can now support a lower one");
        assertNull(RangedCover.next(wall, 2, p -> true, p -> true, p -> true));
        assertNull(RangedCover.next(wall, 2, p -> false, wall.down()::equals, p -> false),
            "no blind foundation over water");
        course.watchTrident(75, null, null);
        assertNull(course.tridentSource());
    }

    @Test void aMissingPlacementFaceCanGiveWayToACutAndThenARealSideStep() {
        var course = new RetreatCourse();
        course.watchTrident(10, null, FLIGHT);
        var contacts = List.of(BYSTANDER);
        var wall = RangedCover.wall(FEET, FLIGHT);
        assertNull(RangedCover.next(wall, 2, p -> false, p -> false, p -> false));
        assertNull(escapeStep(.5, 64, .5, 0, contacts, cliff(false, SOLID), course, true));
        assertEquals(65, exitObstruction(0, 64, 0, 1, 0, FLIGHT.x, FLIGHT.z, cliff(false, SOLID)));
        var step = escapeStep(.5, 64, .5, 0, contacts, cliff(true, SOLID), course, true);
        assertNotNull(step);
        var movement = escapeInput(.5, 64, .5, 0, step, contacts, cliff(true, SOLID));
        assertNotNull(movement);
        assertTrue(movement.jump() && movement.dx() > .99 && Math.abs(movement.dz()) < .01);
        assertNotNull(escapeStep(.5, 64, .5, 0, List.of(), cliff(true, SOLID), course, true),
            "the witnessed flight alone is sufficient");
        for (var unsafe : List.of(UNKNOWN, HAZARD, WATER, PASSABLE)) {
            assertEquals(Integer.MIN_VALUE, exitObstruction(0, 64, 0, 1, 0, FLIGHT.x, FLIGHT.z, cliff(false, unsafe)));
            assertNull(escapeStep(.5, 64, .5, 0, contacts, cliff(true, unsafe), course, true));
        }
        assertEquals(Integer.MIN_VALUE, exitObstruction(0, 64, 0, 1, 0, 7, .5, cliff(false, SOLID)),
            "do not remove a retaining wall toward the shooter");
    }

    @Test void failedCoverDoesNotBlockAnotherFaceOrAnEscapeFromTheNextTread() {
        var cover = new RangedCover();
        var panel = FEET.north();
        assertTrue(cover.allow(panel, 1));
        assertFalse(cover.allow(panel, 25));
        assertTrue(cover.allow(panel.up(), 26));
        assertTrue(cover.allow(panel.east(), 30));
        assertFalse(cover.allow(panel.east(), 55));
        cover.reset();
        assertTrue(cover.allow(panel.east(), 56));
    }

    @Test void anUnanchoredDropCanBeDefendedFromADryRecessWithoutDiggingDown() {
        var course = new RetreatCourse();
        course.watchTrident(10, null, FLIGHT);
        var contacts = List.of(BYSTANDER);
        var bank = cliff(false, UNKNOWN);
        BlockPos back = FEET.south();
        assertEquals(back.up(), RangedCover.recess(FEET, FLIGHT, bank));
        CellProbe notch = (x, y, z) -> x == 0 && z == 1 && y == 65 ? PASSABLE : bank.probe(x, y, z);
        assertEquals(back, RangedCover.recess(FEET, FLIGHT, notch));
        CellProbe open = (x, y, z) -> x == 0 && z == 1 && y == 64 ? PASSABLE : notch.probe(x, y, z);
        assertNull(RangedCover.recess(FEET, FLIGHT, open));
        var step = evaluateEscapeBearings(.5, 64, .5, contacts, open, course, 0);
        assertFalse(step.trapped());
        var input = escapeInput(.5, 64, .5, 0, step, contacts, open);
        assertNotNull(input);
        assertTrue(input.dz() > .99 && !input.jump());
        assertEquals(FEET, RangedCover.wall(back, FLIGHT));
        assertEquals(FEET, RangedCover.next(FEET, 2, p -> false, FEET::equals, p -> false));
        for (var blocked : List.of(WATER, PASSABLE, UNKNOWN, HAZARD)) {
            CellProbe unsafe = (x, y, z) -> x == 0 && z == 1 && y == 63 ? blocked : bank.probe(x, y, z);
            assertNull(RangedCover.recess(FEET, FLIGHT, unsafe));
        }
    }

    @Test void anIncomingShotCanBeDodgedWithoutSprintRoomOrAnyScaffold() {
        CellProbe shelf = (x, y, z) -> z == 0 && Math.abs(x) <= 1 ? y < 64 ? SOLID : PASSABLE : UNKNOWN;
        var shot = escapeInput(.5, 64, .5, 0, null, List.of(), shelf, 0, 1);
        assertNotNull(shot);
        assertTrue(Math.abs(shot.dx()) > .99 && !shot.runout() && !shot.jump());
        assertNull(escapeInput(.5, 64, .5, 0, null, List.of(), (x, y, z) -> UNKNOWN, 0, 1));
    }

    @Test void aSwimmerCanLeaveTheTridentLaneWithoutMovingTowardAnUnseenShooter() {
        var course = new RetreatCourse();
        course.watchTrident(10, null, FLIGHT);
        ShoreExit.Probe bank = p -> {
            if (p.getY() >= 65) return ShoreExit.Cell.OPEN;
            if (p.getZ() < -1 || p.getX() >= 3) return ShoreExit.Cell.SOLID;
            return ShoreExit.Cell.WATER;
        };
        var step = course.bankStep(HERE, true, false, 11, List.of(), bank);
        assertNotNull(step.target());
        assertTrue(step.target().getX() > 0);
        assertTrue(step.target().getZ() >= 0);
    }

    @Test void volleysDoNotRenewFailedPanelsAtTheSameStance() {
        var cover = new RangedCover();
        BlockPos wall = FEET.south();
        for (int tick = 0; tick < 420; tick++) {
            cover.observe(FEET, tick, true);
            int now = tick;
            var panel = RangedCover.next(wall, 2, p -> false, p -> cover.available(p, now), p -> false);
            if (tick >= 48) {
                assertNull(panel);
            } else {
                assertEquals(tick < 24 ? wall : wall.up(), panel);
                assertTrue(cover.allow(panel, tick));
            }
        }
        cover.observe(FEET.east(), 420, true);
        assertTrue(cover.allow(wall, 420));
        assertFalse(cover.allow(wall, 444));
        cover.observe(FEET.east(), 530, true);
        assertTrue(cover.allow(wall, 530));
    }

    @Test void guardedSideStepLeavesTheSlotBeforeTheNextShotWithoutNeedingARunway() {
        // A lower shooter through a vertical slot. The side tread ends in a drop.
        CellProbe shelf = (x, y, z) -> {
            if (z == 0 && (x == 0 || x == 1)) return y < 64 ? SOLID : PASSABLE;
            return x == 1 && z == 1 ? SOLID : PASSABLE;
        };
        java.util.function.Predicate<BlockPos> wall = p -> shelf.probe(p.getX(), p.getY(), p.getZ()) == SOLID;
        for (var kind : List.of(ThreatKind.SKELETON, ThreatKind.BLAZE)) {
            var shooter = new ThreatInfo(2, kind, .8, 59, 6.5, 0, 0, 0, 7.5, 0, false, true, false, 0);
            var threats = List.of(shooter);
            var course = new RetreatCourse();
            var pos = new Vec3d(.65, 64, .65);
            float yaw = -13;
            assertTrue(evaluateEscapeBearings(pos.x, 64, pos.z, threats, shelf).trapped());
            assertNull(counterApproach(pos.x, 64, pos.z, yaw, shooter, shelf, false, 1));
            for (var bad : List.of(UNKNOWN, PASSABLE, WATER, HAZARD)) {
                CellProbe broken = (x, y, z) -> x == 1 && z == 0 && y <= 63 ? bad : shelf.probe(x, y, z);
                assertNull(RangedCover.screenedStep(pos, yaw, threats, broken, wall, course));
            }
            assertNull(RangedCover.screenedStep(pos, yaw, List.of(shooter, BYSTANDER), shelf, wall, course));
            assertNull(RangedCover.screenedStep(pos, yaw, threats, shelf, p -> false, course));
            for (int tick = 0; tick < 20 && !ShieldRetreat.screened(pos, shooter, wall); tick++) {
                var step = RangedCover.screenedStep(pos, yaw, threats, shelf, wall, course);
                assertNotNull(step);
                assertTrue(step.dx() > 0 && !step.jump() && !step.runout());
                var flight = tick == 2 ? pos.add(0, -.5, 2) : null;
                course.guardLine(tick, pos, shooter, threats, flight);
                assertTrue(course.guardSource(tick).z > pos.z);
                course.follow(new EscapeAssessment(step.dx(), step.dz(), 1, 1, true), tick, pos.x, pos.z, true);
                pos = pos.add(step.dx() * .04, 0, step.dz() * .04);
                assertEquals(0, BlockPos.ofFloored(pos).getZ());
            }
            assertTrue(ShieldRetreat.screened(pos, shooter, wall));
            assertNull(RangedCover.screenedStep(pos, yaw, threats, shelf, wall, course));
        }
    }

    @Test void reserveLogsAndRequireFundingForBothPanelsBeforeSpendingOnABlazeWall() {
        VanillaTags.load();
        for (var item : List.of(Items.OAK_LOG, Items.OAK_PLANKS, Items.OBSIDIAN, Items.CRAFTING_TABLE))
            assertFalse(RangedCover.material(new ItemStack(item)));
        for (var item : List.of(Items.NETHERRACK, Items.COBBLESTONE))
            assertTrue(RangedCover.material(new ItemStack(item)));
        var blaze = new ThreatInfo(7, ThreatKind.BLAZE, .5, 64, 7.5, 0, 0, 0, 7, 0, false, false, false, 0);
        var wall = FEET.south();
        assertFalse(RangedCover.screens(HERE, blaze, wall, 2, 1, p -> false, p -> true));
        assertFalse(RangedCover.screens(HERE, blaze, wall, 2, 2, p -> false, wall::equals));
        assertFalse(RangedCover.screens(HERE, blaze, wall.east(), 2, 2, p -> false, p -> true));
        assertTrue(RangedCover.screens(HERE, blaze, wall, 2, 2, p -> false, p -> true));
        assertTrue(RangedCover.screens(HERE, blaze, wall, 2, 1, wall::equals, p -> true));
        var cover = new RangedCover();
        cover.placed(wall, 1);
        cover.observe(FEET.east(), 11, true);
        assertFalse(cover.canBuild(wall.east(), 12));
        assertTrue(cover.canBuild(wall, 12));
        assertTrue(cover.canBuild(wall.east(6), 13));
    }

    @Test void aShortRetreatCanEarnABiteOnlyAfterBothShouldersClearTheCorner() {
        var shooter = new ThreatInfo(7, ThreatKind.BLAZE, .5, 64, 8.5, 0, 0, 0, 8, 0, false, true, true, 6);
        var group = List.of(shooter);
        java.util.function.Predicate<BlockPos> wall = p -> p.getX() >= 1 && p.getZ() == 1
            && p.getY() >= 64 && p.getY() <= 65;
        CellProbe hall = (x,y,z) -> y < 64 || wall.test(new BlockPos(x,y,z)) ? SOLID : PASSABLE;
        var lip = HERE.add(.65, 0, 0);
        var tucked = HERE.add(1.5, 0, 0);
        var course = new RetreatCourse();
        course.watchPressure(20, HERE, group, true);
        assertFalse(course.quietForBite(26));
        assertFalse(course.canRecover(26));
        assertFalse(RangedCover.protectedMeal(lip, group, hall, wall));
        assertTrue(RangedCover.protectedMeal(tucked, group, hall, wall));
        assertTrue(canFinishBite(tucked.x, 64, tucked.z, group, hall, 32, false));
        assertFalse(canFinishBite(tucked.x, 64, tucked.z, group, hall, 32, true));
        assertFalse(RangedCover.protectedMeal(tucked, List.of(shooter, BYSTANDER), hall, wall));
        assertFalse(RangedCover.protectedMeal(tucked, List.of(), hall, wall));
        assertFalse(RangedCover.protectedMeal(tucked, group, hall, p -> wall.test(p) && p.getY() == 65));
        assertFalse(RangedCover.protectedMeal(tucked, group, (x,y,z) -> UNKNOWN, wall));
        var visible = new ThreatInfo(7, ThreatKind.BLAZE, .5, 64, 8.5, 0, 0, 0, 8, 0, false, true, false, 0);
        assertFalse(RangedCover.protectedMeal(tucked, List.of(visible), hall, wall));
        assertNull(RangedCover.screenedStep(HERE, 0, List.of(visible),
            (x,y,z) -> x != 0 ? HAZARD : hall.probe(x,y,z), wall, course));
    }

    @Test void strafeAroundAnObliqueCornerOnlyIfItScreensEveryCloserShooter() {
        var a = new ThreatInfo(7, ThreatKind.BLAZE, 4, 64, 8, 0, 0, 0, 8.3, 0, false, true, false, 0);
        var b = new ThreatInfo(8, ThreatKind.BLAZE, -9, 64, 2, 0, 0, 0, 9.6, 0, false, true, false, 0);
        java.util.function.Predicate<BlockPos> wall = p -> p.getX() >= 2 && p.getZ() == 1;
        CellProbe shelf = (x, y, z) -> y < 64 || z < 0 || wall.test(new BlockPos(x, y, z)) ? SOLID : PASSABLE;
        var course = new RetreatCourse();
        var step = RangedCover.screenedStep(HERE, 0, List.of(a), shelf, wall, course);
        assertNotNull(step);
        assertTrue(step.dx() > .99 && !step.jump());
        assertNull(RangedCover.screenedStep(HERE, 0, List.of(a, b), shelf, wall, course));
    }

    @Test void twoFiringLinesCanBeScreenedByOneNearbyCornerButFireOnTheWayVetoesIt() {
        var a = new ThreatInfo(7, ThreatKind.BLAZE, .5, 64, 7.5, 0, 0, 0, 7, 0, false, true, false, 0);
        var b = new ThreatInfo(8, ThreatKind.BLAZE, 1.5, 64, 7.5, 0, 0, 0, 7, 0, false, true, false, 0);
        var course = new RetreatCourse();
        java.util.function.Predicate<BlockPos> wall = p -> p.getX() >= 2 && p.getZ() == 1;
        CellProbe shelf = (x, y, z) -> wall.test(new BlockPos(x, y, z)) || y < 64 ? SOLID : PASSABLE;
        var step = RangedCover.screenedStep(HERE, 0, List.of(a, b), shelf, wall, course);
        assertNotNull(step);
        assertTrue(step.dx() > .99 && !step.jump());
        var recessed = HERE.add(0, -.125, 0);
        assertEquals(FEET, RangedCover.groundedFeet(recessed, shelf));
        assertNotNull(RangedCover.screenedStep(recessed, 0, List.of(a, b), shelf, wall, course));
        for (var missing : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe unsafe = (x, y, z) -> y == 63 ? missing : shelf.probe(x, y, z);
            assertEquals(FEET.down(), RangedCover.groundedFeet(recessed, unsafe));
            assertNull(RangedCover.screenedStep(recessed, 0, List.of(a, b), unsafe, wall, course));
        }
        CellProbe fire = (x, y, z) -> x == 1 && y == 64 ? HAZARD : shelf.probe(x, y, z);
        assertNull(RangedCover.screenedStep(HERE, 0, List.of(a, b), fire, wall, course));
        assertFalse(RangedCover.clearBody(fire, HERE.add(.25, 0, 0), 64));
    }
}
