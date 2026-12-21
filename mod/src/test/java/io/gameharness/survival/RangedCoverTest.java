package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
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
}
