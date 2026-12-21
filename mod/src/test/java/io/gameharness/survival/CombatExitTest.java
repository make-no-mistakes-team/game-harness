package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class CombatExitTest {
    private static final CellProbe FLAT = (x, y, z) -> y < 64 ? SOLID : PASSABLE;
    private static final EscapeAssessment EAST = new EscapeAssessment(1, 0, 10, 4, false);
    private static final EscapeAssessment WEST = new EscapeAssessment(-1, 0, 10, 4, false);

    private static ThreatInfo mob(int id, ThreatKind kind, double dist, boolean drawing, int age) {
        return new ThreatInfo(id, kind, 0.5, 64, 0.5 + dist, 0, 0, 0, dist, 0, false, drawing, age > 0, age);
    }

    private static CombatContext armed(CombatStance stance, List<ThreatInfo> threats) {
        return new CombatContext(18, 20, 19, true, 8, true, true, 0, 12, true, false, 12, stance, threats, false);
    }

    @Test
    void anIdleGalleryCannotStartOrRenewFlightOrTurnASingleRushIntoCrossfire() {
        var idle = mob(1, ThreatKind.SKELETON, 15, false, 0);
        var creeper = mob(2, ThreatKind.CREEPER, 9, false, 0);
        var shooter = mob(3, ThreatKind.SKELETON, 8, true, 0);
        var all = List.of(idle, creeper, shooter);
        var contacts = SurvivalReflexes.combatContacts(all, 0, 64, 0, false, false, 20, FLAT);
        assertEquals(List.of(shooter), contacts);
        assertEquals(TacticalAction.SHIELD_ADVANCE, decideAction(armed(CombatStance.AUTO, contacts)));
        assertEquals(3, all.size(), "meal and shelter checks must still see the wider hazards");
        assertTrue(SurvivalReflexes.combatContacts(List.of(idle, creeper), 0, 64, 0, false, false, 20, FLAT).isEmpty());
        assertTrue(SurvivalReflexes.shouldPreemptForThreat(mob(1, ThreatKind.SKELETON, 15, true, 0), false, false, 20));
    }

    @Test
    void aWallEndsAnOccludedArchersGuardButTurningAwayInTheOpenDoesNot() {
        var lost = mob(1, ThreatKind.SKELETON, 6, true, 3);
        CellProbe wall = (x, y, z) -> z == 2 ? SOLID : FLAT.probe(x, y, z);
        assertTrue(SurvivalReflexes.combatContacts(List.of(lost), 0, 64, 0, false, false, 20, wall).isEmpty());
        assertEquals(List.of(lost), SurvivalReflexes.combatContacts(List.of(lost), 0, 64, 0, false, false, 20, FLAT));
    }

    @Test
    void aGapInCrossfireAfterCoverDoesNotAuthorizeABackpackMeal() {
        var course = new RetreatCourse();
        Vec3d corner = new Vec3d(.5, 64, .5);
        course.watchPressure(30, corner, List.of(mob(1, ThreatKind.CREEPER, 4, false, 0),
            mob(2, ThreatKind.ZOMBIE, 4, false, 0)), false);
        course.watchPressure(36, corner, List.of(mob(3, ThreatKind.SKELETON, 12, true, 0)), false);
        // A cover placement or hold needn't call follow() and the next view can be empty.
        course.watchPressure(37, corner, List.of(), false);
        assertFalse(course.quietForBite(37));
        assertFalse(course.canStopForWork(37, corner));
        course.watchPressure(45, corner, List.of(), true);
        assertFalse(course.quietForBite(61), "a witnessed shot is sufficient without a visible shooter");
        assertTrue(course.quietForBite(80));
        assertFalse(course.canStopForWork(80, corner), "opening inventory must also budget for pursuit");
        assertTrue(course.canStopForWork(80, corner.add(17, 0, 0)));
        course.reset();
        assertTrue(course.canStopForWork(81, corner));
    }

    @Test
    void aPendingRecipeKeepsItsEscapeCourseUntilThereIsRoomToStop() {
        var course = new RetreatCourse();
        Vec3d start = new Vec3d(.5, 64, .5);
        course.watchPressure(0, start, List.of(mob(1, ThreatKind.CREEPER, 5, false, 0)), false);
        for (int tick = 0; tick <= 55; tick++) {
            course.follow(EAST, tick, .5 + tick * .2, .5, tick == 0);
        }
        Vec3d pos = start.add(11, 0, 0);
        assertFalse(course.active(55, Double.POSITIVE_INFINITY), "ordinary travel can take over now");
        var craft = TaskRunner.TaskKind.CRAFT;
        var idle = GuiHands.State.IDLE;
        assertTrue(SurvivalReflexes.keepMovingBeforeCraft(course, 55, pos, craft, false, idle));
        assertFalse(SurvivalReflexes.keepMovingBeforeCraft(course, 55, pos, TaskRunner.TaskKind.NAVIGATE, false, idle));
        assertFalse(SurvivalReflexes.keepMovingBeforeCraft(course, 55, pos, craft, true, idle));
        for (var state : List.of(GuiHands.State.WORKING, GuiHands.State.DONE, GuiHands.State.FAILED)) {
            assertFalse(SurvivalReflexes.keepMovingBeforeCraft(course, 55, pos, craft, false, state));
        }
        var escape = evaluateEscapeBearings(pos.x, 64, pos.z, List.of(), FLAT, course, -90);
        assertFalse(escape.trapped());
        assertTrue(escape.dirX() > .9);
        assertNotNull(escapeInput(pos.x, 64, pos.z, -90, escape, List.of(), FLAT));
        assertFalse(SurvivalReflexes.keepMovingBeforeCraft(course, 80, start.add(19, 0, 0), craft, false, idle));
        assertTrue(SurvivalReflexes.keepMovingBeforeCraft(course, 80, start.add(0, 4, 0), craft, false, idle));
        course.watchPressure(85, pos, List.of(mob(1, ThreatKind.CREEPER, 14, false, 85)), false);
        assertFalse(SurvivalReflexes.keepMovingBeforeCraft(course, 121, pos, craft, false, idle),
            "memory alone cannot renew the pursuit");
        course.watchPressure(122, pos, List.of(mob(1, ThreatKind.CREEPER, 5, false, 0)), false);
        assertTrue(SurvivalReflexes.keepMovingBeforeCraft(course, 123, pos, craft, false, idle));
        course.release(124);
        assertFalse(SurvivalReflexes.keepMovingBeforeCraft(course, 125, pos, craft, false, idle),
            "a rejected escape cannot repeatedly reclaim the next tick");
    }

    @Test
    void aShortFlightHandsOffNetSeparationNotTheLastTurnOfADogleg() {
        var course = new RetreatCourse();
        course.follow(EAST, 1, 0, 0, true);
        course.follow(WEST, 10, 2, 0, false);
        course.release(11);
        assertEquals(1, course.consumeHeading(11).x, 1e-6);
        assertNull(course.consumeHeading(12));
        course.follow(EAST, 15, 2, 0, true);
        course.follow(WEST, 16, 2.4, 0, false);
        course.release(17);
        assertNull(course.consumeHeading(17), "a bump against a wall is not an escape");
    }

    @Test
    void shortReversalsChangeKeysRatherThanSpinningTheCameraAndASustainedRunCanTurn() {
        var course = new RetreatCourse();
        float yaw = 0;
        for (int tick = 0; tick < 25; tick++) {
            course.follow(tick % 2 == 0 ? EAST : WEST, tick, 0, tick * 0.2, true);
            yaw = course.travelYaw(tick, yaw, true);
            assertEquals(0, yaw, 1e-5);
        }
        for (int tick = 25; tick < 36; tick++) {
            course.follow(EAST, tick, (tick - 25) * 0.2, 5, true);
            yaw = course.travelYaw(tick, yaw, true);
        }
        assertEquals(-90, yaw, 1e-5);
    }

    @Test
    void aShieldTracksTheFiringLineThroughImpactButDoesNotOwnTheNextEscape() {
        var course = new RetreatCourse();
        course.follow(EAST, 10, 0, 0, true);
        var shot = new Vec3d(-6, 65, 1);
        course.guard(10, shot);
        assertEquals(shot, course.guardSource(17));
        assertNull(course.guardSource(40));
        course.guard(45, shot);
        course.counter(46);
        assertNull(course.guardSource(47));
    }

    @Test
    void backingUpWithAnIndependentGazeRequiresARealKeyWithDryFooting() {
        var away = new EscapeAssessment(0, -1, 10, 4, false);
        var threat = mob(1, ThreatKind.SPIDER, 2.5, false, 0);
        CellProbe bank = (x, y, z) -> z < 0 && x <= 0 ? WATER : FLAT.probe(x, y, z);
        assertNull(escapeInput(0.5, 64, 0.5, 0, away, List.of(threat), bank));
        var step = escapeInput(0.5, 64, 0.5, 45, away, List.of(threat), FLAT);
        assertNotNull(step);
        assertTrue(step.dz() < -0.99);
        assertTrue(step.runout());
    }

    @Test
    void aClosePursuerCanBeFinishedAfterSeparationButNeverRushBackIntoAPack() {
        var spider = mob(1, ThreatKind.SPIDER, 3.8, false, 0);
        var archer = mob(2, ThreatKind.SKELETON, 8, true, 0);
        var lone = armed(CombatStance.AUTO, List.of(spider));
        assertEquals(TacticalAction.FLEE, decideAction(lone, true));
        assertEquals(TacticalAction.FIGHT, decideAction(lone, true, false, spider, true));
        assertEquals(TacticalAction.FLEE, decideAction(armed(CombatStance.FLEE, List.of(spider)), true, false, spider, true));
        assertEquals(TacticalAction.FLEE, decideAction(armed(CombatStance.AUTO, List.of(spider, archer)), true, false, spider, true));
        assertEquals(TacticalAction.EVADE_TRIDENT, decideAction(lone, true, true, spider, true));
    }

    @Test
    void sustainedPressureCanJustifyRefugeBeforeCriticalHealthButNotAnExposedDig() {
        var slow = mob(1, ThreatKind.ZOMBIE, 6, false, 0);
        var second = mob(2, ThreatKind.ZOMBIE, 6.5, false, 0);
        assertTrue(canTakeRefuge(List.of(slow, second)));
        assertFalse(canTakeRefuge(List.of(slow, mob(3, ThreatKind.SPIDER, 4.5, false, 0))));
        assertFalse(canTakeRefuge(List.of(slow, mob(4, ThreatKind.SKELETON, 9, true, 0))));
    }

    @Test
    void aLateArrowFromBehindDoesNotTurnTheRunnerAround() {
        assertFalse(turnForShot(0, -4, 0, 2, 0));
        assertTrue(turnForShot(0, -14, 0, 2, 0));
        assertTrue(turnForShot(0, 4, 0, -2, 0));
    }

    @Test
    void oneFrameOfIsolationIsNotAReasonToRushBackAtThePack() {
        var pursuit = new CombatPursuit();
        var spider = mob(1, ThreatKind.SPIDER, 4, false, 0);
        var zombie = mob(2, ThreatKind.ZOMBIE, 6, false, 0);
        for (int tick = 0; tick <= 20; tick++) {
            pursuit.focus(tick < 8 ? List.of(spider, zombie) : List.of(spider), tick);
            assertEquals(tick == 20, pursuit.isolated(tick));
        }
        pursuit.focus(List.of(spider, zombie), 21);
        assertFalse(pursuit.isolated(21));
        pursuit.reset();
        assertFalse(pursuit.isolated(40));
    }

    @Test
    void failedApproachDoesNotHideTheShooterOrVetoAnUnrelatedCounter() {
        var chase = new CombatPursuit();
        chase.observe(1, 0, 7, 20, true);
        chase.failedApproach(1, 10);
        assertFalse(chase.canCounter(1, 11));
        assertFalse(chase.disengaged(1, 11));
        assertTrue(chase.canCounter(2, 11));
        assertTrue(chase.canCounter(1, 90));
        chase.observe(1, 90, 7, 20, true);
        assertFalse(chase.stalled(1, 90, true));
    }

    @Test
    void holdStrikingDistanceAgainstAPackAndStepBackOnlyWhenCrowded() {
        var target = mob(1, ThreatKind.ZOMBIE, 2.8, false, 0);
        var pack = List.of(target, mob(2, ThreatKind.ZOMBIE, 5, false, 0));
        assertNull(meleeStep(0.5, 64, 0.5, 0, target, pack, FLAT, 2.6, 0.4f, false, 1));
        var step = meleeStep(0.5, 64, 0.5, 0, target, pack, FLAT, 1.7, 0.4f, false, 1);
        assertNotNull(step);
        assertTrue(step.dz() < 0);
    }

    @Test
    void dodgeAcrossTheShotNotAlongItOrIntoTheVoid() {
        CellProbe bank = (x, y, z) -> x < 0 ? UNKNOWN : FLAT.probe(x, y, z);
        var step = escapeInput(0.5, 64, 0.5, 0, null, List.of(), bank, 0, 2);
        assertTrue(step.dx() > 0.99);
        var running = escapeInput(0.5, 64, 0.5, 0, EAST, List.of(), FLAT, 2, 0);
        assertTrue(running.dx() > 0.6 && Math.abs(running.dz()) > 0.6);
    }

    @Test
    void rotatingTargetsDoNotBuyMoreKitingTimeButDamageDoes() {
        var chase = new CombatPursuit();
        for (int tick = 0; tick < 81; tick++) {
            chase.observe(tick % 3, tick, 3.2, 20, true);
            assertEquals(tick == 80, chase.packStalled(tick));
        }
        chase.observe(1, 81, 3.2, 11, true);
        assertFalse(chase.packStalled(81));
    }

    @Test
    void aSlightChangeInRangeDoesNotSwapAimButAnAttackerInReachWins() {
        var pursuit = new CombatPursuit();
        var target = mob(1, ThreatKind.ZOMBIE, 4, false, 0);
        var next = mob(2, ThreatKind.ZOMBIE, 3.9, false, 0);
        assertEquals(target, pursuit.focus(List.of(target), 1));
        assertEquals(target, pursuit.focus(List.of(next, target), 2));
        var biting = mob(2, ThreatKind.ZOMBIE, 2, false, 0);
        assertEquals(biting, pursuit.focus(List.of(biting, target), 3));
        assertEquals(next, pursuit.focus(List.of(next, target), 30));
    }
}
