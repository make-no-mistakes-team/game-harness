package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class ArcherDefenseTest {
    private static final CellProbe FLAT = (x, y, z) -> y < 0 ? SOLID : PASSABLE;
    private static final Vec3d HERE = new Vec3d(.5, 0, .5);

    private static ThreatInfo archer(int id, ThreatKind kind, double x, double z, boolean drawing) {
        return new ThreatInfo(id, kind, .5 + x, 0, .5 + z, 0, 0, 0,
            Math.hypot(x, z), 0, false, drawing, false, 0);
    }

    private static CombatContext runner(float hp, double weapon, boolean shield, CombatStance stance,
                                        List<ThreatInfo> threats) {
        return new CombatContext(hp, 20, 20, false, weapon, shield, shield, 11, 0, true,
            true, -100, stance, threats, false);
    }

    @Test
    void anIsolatedCounterNeedsAWeaponAndFootingNotJustArmorOrAnAggressiveOrder() {
        var skeleton = archer(1, ThreatKind.SKELETON, 0, 11.5, true);
        var alone = List.of(skeleton);
        assertEquals(TacticalAction.SHIELD_ADVANCE,
            decideAction(runner(20, 8, true, CombatStance.AUTO, alone), true, false, skeleton, true));
        assertNotNull(counterApproach(.5, 0, .5, 0, skeleton, FLAT, false, 1));
        for (var hole : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe ledge = (x, y, z) -> z == 4 && y < 0 ? hole : FLAT.probe(x, y, z);
            assertNull(counterApproach(.5, 0, .5, 0, skeleton, ledge, false, 1));
        }
        assertEquals(TacticalAction.FLEE, decideAction(runner(20, 8, false, CombatStance.AUTO, alone), true));
        assertEquals(TacticalAction.FLEE, decideAction(runner(20, 5, true, CombatStance.AGGRESSIVE, alone)));
        assertEquals(TacticalAction.FLEE, decideAction(runner(20, 8, true, CombatStance.FLEE, alone), true));
        assertEquals(TacticalAction.FLEE, decideAction(runner(6, 8, true, CombatStance.AUTO, alone)));
        var close = archer(2, ThreatKind.RANGED_OTHER, 1, 2, false);
        assertEquals(TacticalAction.FLEE, decideAction(runner(20, 8, true, CombatStance.AUTO, List.of(close, skeleton))));
    }

    @Test
    void aBlockedShotBuysAShortOpeningOnlyAgainstThatOneShooter() {
        var fire = new CombatPursuit();
        var first = archer(1, ThreatKind.SKELETON, 0, 10, true);
        var second = archer(2, ThreatKind.RANGED_OTHER, 1, 5, false);
        var shot = HERE.add(0, 1, 7);
        fire.watchFire(10, HERE, List.of(first), shot);
        assertFalse(fire.opening(11));
        fire.watchFire(13, HERE, List.of(first), null);
        assertTrue(fire.opening(13));
        assertTrue(fire.opening(13, 24));
        assertFalse(fire.opening(35, 24), "do not open the inventory on the tail of a reload");
        assertTrue(fire.opening(35), "there is time for a full bow draw");
        assertFalse(fire.opening(44), "warm up before the next flight");
        fire.watchFire(50, HERE, List.of(first), shot);
        fire.watchFire(53, HERE, List.of(first, second), null);
        assertFalse(fire.opening(53), "the second crossbow need not be drawing when it fires");
        fire.watchFire(54, HERE, List.of(second), null);
        assertFalse(fire.opening(54));
        fire.watchFire(60, HERE, List.of(first), HERE.add(6, 1, 0));
        assertFalse(fire.opening(64), "do not infer a reload from fire on another bearing");
    }

    @Test
    void withoutAnEscapeCourseOrAnyHitsRepeatedVolleysStillDemandABreakout() {
        var fire = new CombatPursuit();
        var first = archer(1, ThreatKind.SKELETON, 0, 11.5, true);
        for (int tick = 0; tick <= 150; tick++) {
            var pos = HERE.add(tick % 2 * .18, tick % 5 * .25, 0);
            fire.watchFire(tick, pos, List.of(first), tick % 60 < 6 ? HERE.add(0, 1, 6) : null);
            if (tick >= 40) assertTrue(fire.pinned(tick));
            if (tick == 135) assertTrue(fire.opening(tick));
        }
        fire.watchFire(151, HERE.add(3, 0, 0), List.of(first), null);
        assertFalse(fire.pinned(151));
        fire.reset();
        assertFalse(fire.opening(152));
        assertFalse(fire.pinned(250));
    }

    @Test
    void aCommonGuardFacesBothCrossbowsAndDoesNotSpinWhenTheNearestChanges() {
        var left = archer(1, ThreatKind.RANGED_OTHER, 5, 2, false);
        var right = archer(2, ThreatKind.RANGED_OTHER, -5, 2, true);
        for (var main : List.of(left, right)) {
            var center = RetreatCourse.shieldAim(HERE, main, List.of(left, right), null).subtract(HERE);
            assertTrue(center.z > 0 && Math.abs(center.x) < .1);
        }
        var flight = HERE.add(0, 1, -6);
        assertTrue(RetreatCourse.shieldAim(HERE, left, List.of(left, right), flight).z < HERE.z);
        assertFalse(turnForShot(12, -8, -.25, 2, 0), "a crossing shot cannot buy a full turn");
    }

    @Test
    void anImpossiblePincerKeepsTheFacingUntilANewShotCallsForATurn() {
        var east = archer(1, ThreatKind.RANGED_OTHER, 5, 0, true);
        var west = archer(2, ThreatKind.RANGED_OTHER, -5, 0, true);
        var pack = List.of(east, west);
        var course = new RetreatCourse();
        course.guardLine(1, HERE, east, pack, null);
        course.guardLine(2, HERE, west, pack, null);
        assertTrue(course.guardSource(2).x > HERE.x);
        course.guardLine(3, HERE, east, pack, HERE.add(-6, 1, 0));
        assertTrue(course.guardSource(3).x < HERE.x);
        course.guardLine(4, HERE, east, List.of(east), null);
        assertTrue(course.guardSource(4).x > HERE.x);
    }

    @Test
    void avoidLaunchingOffASingleLipAndPreferTheRimToAOneWayDescent() {
        var away = new EscapeAssessment(0, -1, 10, 1, false);
        CellProbe lip = (x, y, z) -> x != 0 || z < -1 ? PASSABLE : z == -1 && y <= 0 ? SOLID : FLAT.probe(x, y, z);
        assertNull(escapeInput(.5, 0, .5, 0, away, List.of(), lip));
        CellProbe rise = (x, y, z) -> z < 0 && y <= 0 ? SOLID : FLAT.probe(x, y, z);
        assertTrue(escapeInput(.5, 0, .5, 0, away, List.of(), rise).jump());
        CellProbe lowCeiling = (x, y, z) -> z == 0 && y == 2 ? SOLID : rise.probe(x, y, z);
        assertNull(escapeInput(.5, 0, .5, 0, away, List.of(), lowCeiling));
        var skeleton = archer(1, ThreatKind.SKELETON, 0, 8, true);
        CellProbe slope = (x, y, z) -> y < Math.min(0, z) ? SOLID : PASSABLE;
        var lateral = evaluateEscapeBearings(.5, 0, .5, List.of(skeleton), slope);
        assertFalse(lateral.trapped());
        assertTrue(Math.abs(lateral.dirX()) > .8, "stay along the rim rather than descending every step");
    }

    @Test
    void brakeInTheAirBeforeOvershootingTheTreadAndForgetItAfterLanding() {
        var course = new RetreatCourse();
        course.expectLanding(HERE, new Approach(1, 0, true, true), 1);
        assertTrue(course.airControl(HERE.add(.15, .5, 0), Vec3d.ZERO, 3).x > 0);
        var knockback = new Vec3d(.35, .1, 0);
        assertTrue(course.airControl(HERE.add(.8, 1, 0), knockback, 7).x < 0);
        assertNull(course.airControl(HERE.add(.8, -2, 0), knockback, 9));
        assertNull(course.airControl(HERE, knockback, 20));
    }

    @Test
    void aFullSwingStillWaitsOutAReadiedVolleyButCanHitBetweenShots() {
        assertTrue(guardMelee(true, false, false, true, false));
        assertTrue(guardMelee(false, true, true, true, true));
        assertTrue(guardMelee(false, false, true, false, false));
        assertFalse(guardMelee(false, false, true, true, true));
        assertFalse(guardMelee(false, false, false, false, false));
    }

    @Test
    void aDeliberateAttackGetsABoundedOpeningButCannotOverrideImmediateDefense() {
        var fire = new CombatPursuit();
        var target = archer(1, ThreatKind.SKELETON, 0, 9, true);
        assertTrue(SurvivalReflexes.attackAllowed(target, true, 16, true, true, false));
        assertFalse(SurvivalReflexes.attackAllowed(target, true, 16, false, false, false));
        assertFalse(SurvivalReflexes.attackAllowed(target, true, 7, false, true, false));
        var resting = archer(3, ThreatKind.RANGED_OTHER, 0, 8, false);
        assertTrue(SurvivalReflexes.attackAllowed(resting, true, 16, false, false, false));
        var melee = archer(2, ThreatKind.MELEE_OTHER, 0, 6, false);
        assertTrue(SurvivalReflexes.attackAllowed(melee, false, 16, false, false, false));
        assertFalse(SurvivalReflexes.attackAllowed(melee, false, 16, true, false, false));
        var biting = archer(2, ThreatKind.MELEE_OTHER, 0, 2, false);
        assertFalse(SurvivalReflexes.attackAllowed(biting, true, 16, false, true, false));
        assertTrue(SurvivalReflexes.attackAllowed(biting, true, 16, false, false, true));
        assertFalse(SurvivalReflexes.attackAllowed(biting, false, 16, false, false, true));
        var unseen = new ThreatInfo(1, ThreatKind.SKELETON, 1, 0, 9, 0, 0, 0, 9, 0, false, true, true, 1);
        assertFalse(SurvivalReflexes.attackAllowed(unseen, true, 16, false, true, false));
        for (int tick = 0; tick <= 30; tick++) assertTrue(fire.attackWindow(tick, target, 20, true));
        assertFalse(fire.attackWindow(75, target, 20, true));
        assertTrue(fire.attackWindow(76, target, 14, true));
        assertTrue(fire.attackWindow(76, melee, 20, false));
        assertFalse(fire.attackWindow(125, melee, 20, false));
    }

    @Test
    void clearOnlyAnObservedObstructionNotTheRetainingWallOrAnUnsupportedExit() {
        var shooter = archer(1, ThreatKind.SKELETON, 0, 9, true);
        CellProbe wall = (x, y, z) -> y == 1 && (x == 1 || z == 1) ? SOLID : FLAT.probe(x, y, z);
        assertEquals(1, exitObstruction(0, 0, 0, 1, 0, shooter, wall));
        assertEquals(Integer.MIN_VALUE, exitObstruction(0, 0, 0, 0, 1, shooter, wall));
        for (var forbidden : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe unsafe = (x, y, z) -> x >= 2 && y < 0 ? forbidden : wall.probe(x, y, z);
            assertEquals(Integer.MIN_VALUE, exitObstruction(0, 0, 0, 1, 0, shooter, unsafe));
        }
    }

    @Test
    void anUnseenShooterProvidesAnEscapeDirectionButNeverAnAttackTarget() {
        var away = evaluateEscapeBearings(.5, 0, .5, List.of(), FLAT, null, 0, 0, -2);
        assertTrue(away.dirZ() < -.95);
        CellProbe drop = (x, y, z) -> z < 0 ? PASSABLE : FLAT.probe(x, y, z);
        var alongRim = evaluateEscapeBearings(.5, 0, .5, List.of(), drop, null, 0, 0, -2);
        assertTrue(Math.abs(alongRim.dirX()) > .9);
    }

    @Test void aGuardedFlankRequiresTheWholeWalkAroundABrokenEdge() {
        for (var kind : List.of(ThreatKind.SKELETON, ThreatKind.BLAZE)) {
            var shooter = archer(2, kind, 0, 9, true);
            var lone = List.of(shooter);
            CellProbe lane = (x, y, z) -> x < 0 || z == 1 && x < 2 ? PASSABLE : FLAT.probe(x, y, z);
            assertEquals(TacticalAction.SHIELD_ADVANCE, decideAction(
                runner(20, 8, true, CombatStance.DEFENSIVE, lone), true, false, shooter, true));
            assertNull(counterApproach(.5, 0, .5, 0, shooter, lane, false, 1));
            var step = guardedFlank(.5, 0, .5, 0, shooter, lone, lane, 1);
            assertNotNull(step);
            assertTrue(step.dx() > .99 && !step.jump());
            assertNull(guardedFlank(.5, 0, .5, 0, shooter, List.of(shooter, archer(3, kind, 3, 5, true)), lane, 1));
            for (var obstruction : List.of(HAZARD, UNKNOWN, WATER, PASSABLE)) {
                for (int blocked : List.of(0, 1, 4)) {
                    CellProbe broken = (x, y, z) -> z == blocked && (blocked != 0 || x == 2) && y < 0
                        ? obstruction : lane.probe(x, y, z);
                    assertNull(guardedFlank(.5, 0, .5, 0, shooter, lone, broken, 1));
                }
            }

            // Re-evaluate the ordinary counter after each landing until melee range.
            double x = .5, z = .5;
            for (int tread = 0; tread < 14; tread++) {
                int bx = (int) Math.floor(x + step.dx()), bz = (int) Math.floor(z + step.dz());
                assertEquals(0, dryStep(lane, (int) Math.floor(x), 0, (int) Math.floor(z), bx, bz));
                x = bx + .5;
                z = bz + .5;
                if (Math.hypot(x - shooter.x(), z - shooter.z()) < 3) break;
                float yaw = (float) Math.toDegrees(Math.atan2(x - shooter.x(), shooter.z() - z));
                step = counterApproach(x, 0, z, yaw, shooter, lane, false, 1);
                assertNotNull(step);
            }
            assertTrue(Math.hypot(x - shooter.x(), z - shooter.z()) < 3);
            var close = archer(2, kind, .5 - x, 9.5 - z, false);
            assertEquals(TacticalAction.FIGHT, decideAction(
                runner(20, 8, true, CombatStance.DEFENSIVE, List.of(close)), true, false, close, true));
            assertTrue(guardMelee(true, false, true, true, false));
            assertFalse(guardMelee(false, false, false, true, false));
        }
    }
}
