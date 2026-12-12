package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

final class EscapeCommitmentTest {
    private static final CombatPlanner.CellProbe FLAT = (x, y, z) -> y < 64 ? SOLID : PASSABLE;

    @Test
    void aMomentaryLostTreadCanBeInspectedButAnUnseenDropCannotHoldControlForever() {
        var course = new RetreatCourse();
        var away = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(skeleton(8, 0.5, false)), FLAT);
        course.follow(away, 100, 0.5, 0.5, true);
        assertTrue(course.inspectFloor());
        course.follow(away, 102, 0.1, 0.5, false);
        assertTrue(course.inspectFloor());
        for (int tick = 0; tick < 10; tick++) course.inspectFloor();
        assertFalse(course.inspectFloor());
    }

    @Test
    void occlusionAndNewAdviceCannotTurnFlightIntoAPeekButUrgentDefenceStillWins() {
        var lost = new CombatPlanner.CombatContext(8, 20, 14, false, 0, false, false, 0, 0, false,
            false, 12, CombatPlanner.CombatStance.AUTO, List.of(), false);
        assertEquals(CombatPlanner.TacticalAction.FLEE, CombatPlanner.decideAction(lost, true));
        var sighted = new CombatPlanner.CombatContext(8, 20, 14, false, 0, false, false, 0, 0, false,
            false, 12, CombatPlanner.CombatStance.AGGRESSIVE, List.of(skeleton(8, 0.5, false)), false);
        assertEquals(CombatPlanner.TacticalAction.FLEE, CombatPlanner.decideAction(sighted, true));
        var projectile = new CombatPlanner.CombatContext(8, 20, 14, false, 0, true, true, 0, 0, false,
            false, 12, CombatPlanner.CombatStance.AUTO, List.of(), true);
        assertEquals(CombatPlanner.TacticalAction.SHIELD_HOLD, CombatPlanner.decideAction(projectile, true));
    }

    private static CombatPlanner.ThreatInfo skeleton(double x, double z, boolean hidden) {
        return new CombatPlanner.ThreatInfo(1, CombatPlanner.ThreatKind.SKELETON, x, 64, z, 0, 0, 0,
            Math.hypot(x - 0.5, z - 0.5), 0, false, false, hidden, hidden ? 10 : 0);
    }

    @Test
    void anEscapedRunnerCanEdgeAroundFoliageButMustNotSprintIntoAnUnseenDrop() {
        var course = new RetreatCourse();
        var east = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(skeleton(-5, 0.5, false)), FLAT);
        course.follow(east, 10, 0, 0, true);
        course.follow(east, 40, 8, 0, false);
        assertFalse(course.canRecover(40));
        assertTrue(course.canRecover(60));
        CombatPlanner.CellProbe bend = (x, y, z) -> x == 9 && z == 0 ? FLAT.probe(x, y, z) : UNKNOWN;
        var step = CombatPlanner.evaluateEscapeBearings(8.5, 64, 0.5, List.of(), bend, course);
        assertFalse(step.trapped());
        assertTrue(step.dirX() > 0.95);
        assertFalse(CombatPlanner.hasRunout(8.5, 64, 0.5, step, bend));
    }

    @Test
    void culDeSacWithRoomToSidestepStillRequiresRealCoverBeforeEating() {
        var attackers = List.of(skeleton(-0.5, 8.5, false), skeleton(1.5, 10, false));
        CombatPlanner.CellProbe alley = (x, y, z) -> y < 64 || Math.abs(x) >= 2 || z < 0 ? SOLID : PASSABLE;
        var escape = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, attackers, alley);
        assertTrue(escape.trapped());
        var injured = new CombatPlanner.CombatContext(8, 20, 14, true, 3, false, false, 0, 20, true,
            escape.trapped(), escape.bestScore(), CombatPlanner.CombatStance.AUTO, attackers, false);
        assertEquals(CombatPlanner.TacticalAction.EMERGENCY_SHELTER, CombatPlanner.decideAction(injured));
    }

    @Test
    void attackerBesideTheRimDoesNotInterruptTheCapButOneInsideDoes() {
        var outside = List.of(skeleton(2, 0.5, false));
        assertFalse(CombatPlanner.shelterBreach(outside, false, false, 64));
        assertTrue(CombatPlanner.shelterBreach(outside, false, false, 65));
        assertTrue(CombatPlanner.shelterBreach(outside, true, false, 64));
    }

    @Test
    void successfulFlightHandsOffItsDirectionOnceAndExpiresAcrossLongInterruptions() {
        var course = new RetreatCourse();
        var east = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(skeleton(-5, 0.5, false)), FLAT);
        course.follow(east, 10, 0, 0, true);
        course.follow(east, 40, 8, 0, false);
        course.release(70);
        course.release(71);
        assertTrue(course.consumeHeading(72).x > 0.95);
        assertNull(course.consumeHeading(73));
        course.follow(east, 80, 8, 0, true);
        course.follow(east, 110, 16, 0, false);
        course.release(140);
        assertNull(course.consumeHeading(241));
    }

    @Test
    void losingSightDoesNotGiveTheBodyBackToNavigationOrReverseTheCamera() {
        var course = new RetreatCourse();
        var away = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(skeleton(8, 0.5, false)), FLAT);
        course.follow(away, 100, 0.5, 0.5, true);
        for (int tick = 101; tick <= 125; tick++) {
            assertTrue(course.active(tick, Double.POSITIVE_INFINITY));
            double x = 0.5 - (tick - 100) * 0.25;
            var next = CombatPlanner.evaluateEscapeBearings(x, 64, 0.5, List.of(), FLAT, course);
            assertTrue(next.dirX() < -0.95);
            course.follow(next, tick, x, 0.5, false);
        }
        assertFalse(course.active(200, Double.POSITIVE_INFINITY));
        assertFalse(course.active(126, 23.0));
    }

    @Test
    void shortOscillationDoesNotCountAsAnEscapeAndForcesASideRoute() {
        var course = new RetreatCourse();
        var threats = List.of(skeleton(-5, 0.5, false));
        var east = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, threats, FLAT);
        for (int tick = 0; tick <= 14; tick++) {
            course.follow(east, tick, tick % 2 == 0 ? 0.5 : 1.3, 0.5, true);
        }
        var alternate = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, threats, FLAT, course);
        assertTrue(Math.abs(alternate.dirZ()) > 0.65);
        assertFalse(alternate.trapped());
        course.reset();
        assertFalse(course.active(15, 5));
        assertTrue(CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, threats, FLAT, course).dirX() > 0.95);
    }

    @Test
    void newCliffOverridesCommitmentAndAOneBlockCornerCanBeRounded() {
        var course = new RetreatCourse();
        var threats = List.of(skeleton(-5, 0.5, false));
        course.follow(CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, threats, FLAT), 1, 0.5, 0.5, true);
        CombatPlanner.CellProbe bend = (x, y, z) -> {
            if (x > 0 && z != 1) return PASSABLE;
            if (y < 64) return SOLID;
            if ((z == 0 && x == 0) || (z == 1 && x >= 0)) return PASSABLE;
            return SOLID;
        };
        var next = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, threats, bend, course);
        assertFalse(next.trapped());
        assertTrue(next.dirZ() > 0.95);
    }

    @Test
    void anIncomingBlastOverridesAnOldBearingAndACloserFlanker() {
        var course = new RetreatCourse();
        var east = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(skeleton(-5, 0.5, false)), FLAT);
        course.follow(east, 10, 0.5, 0.5, true);
        var blast = new CombatPlanner.ThreatInfo(2, CombatPlanner.ThreatKind.CREEPER, 4.5, 64, 0.5,
            0, 0, 0, 4, 0.6f, true, false, false, 0);
        var route = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5,
            List.of(blast, skeleton(-1, 0.5, false)), FLAT, course);
        assertFalse(route.trapped());
        assertTrue(route.dirX() <= 1e-6);
        CombatPlanner.CellProbe pocket = (x, y, z) -> x == -1 && z == 0 ? FLAT.probe(x, y, z) : UNKNOWN;
        var singleStep = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(blast), pocket, course);
        assertFalse(singleStep.trapped());
        assertTrue(singleStep.dirX() < -0.95);
        assertFalse(CombatPlanner.hasRunout(0.5, 64, 0.5, singleStep, pocket));
    }

    @Test
    void aCoveredMealDoesNotPoisonTheEscapeWatchdogOrRenewItsLease() {
        var course = new RetreatCourse();
        var east = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(skeleton(-5, 0.5, false)), FLAT);
        course.follow(east, 10, 0.5, 0.5, true);
        for (int tick = 11; tick <= 43; tick++) course.pause(tick);
        course.follow(east, 44, 0.5, 0.5, false);
        assertFalse(course.blocked(1, 0));
        assertFalse(course.active(101, Double.POSITIVE_INFINITY));
    }

    @Test
    void unknownHeadroomFloodAndDiagonalWallGapAreNotRoutes() {
        for (var blocked : List.of(UNKNOWN, WATER, HAZARD, SOLID)) {
            CombatPlanner.CellProbe probe = (x, y, z) -> {
                if (y < 64) return SOLID;
                if (x == z) return PASSABLE;
                return y == 65 ? blocked : PASSABLE;
            };
            var next = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(skeleton(-5, -5, false)), probe);
            assertTrue(next.trapped());
            assertEquals(0, Math.hypot(next.dirX(), next.dirZ()));
        }
    }

    @Test
    void aVisibleRangedIntruderInterruptsBeforeItEntersThePlayersColumn() {
        assertTrue(CombatPlanner.shelterBreach(List.of(skeleton(3, 0.5, false)), false, false));
        assertFalse(CombatPlanner.shelterBreach(List.of(skeleton(3, 0.5, true)), false, false));
        assertFalse(CombatPlanner.shelterBreach(List.of(skeleton(8, 0.5, false)), false, false));
        assertTrue(CombatPlanner.shelterBreach(List.of(skeleton(8, 0.5, false)), true, false));
        assertTrue(CombatPlanner.shelterBreach(List.of(), true, true));
    }
}
