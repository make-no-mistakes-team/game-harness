package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

final class CombatPlannerTest {

    private static CombatPlanner.ThreatInfo threat(
        int id, CombatPlanner.ThreatKind kind, double x, double z, double dist,
        float fuse, boolean swelling, boolean drawing, boolean occluded, int age
    ) {
        return new CombatPlanner.ThreatInfo(id, kind, x, 64, z, 0, 0, 0, dist, fuse, swelling, drawing, occluded, age);
    }

    @Test
    void threatScoringPrioritizesSwellingCreeperOverBabyZombieOverSkeletonAndZombie() {
        var creeper = threat(1, CombatPlanner.ThreatKind.CREEPER, 0, 3.2, 3.2, 0.45f, true, false, false, 0);
        var baby = threat(2, CombatPlanner.ThreatKind.BABY_ZOMBIE, 2, 2, 2.8, 0f, false, false, false, 0);
        var skel = threat(3, CombatPlanner.ThreatKind.SKELETON, 6, 0, 6.0, 0f, false, true, false, 0);
        var zombie = threat(4, CombatPlanner.ThreatKind.ZOMBIE, -4, 0, 4.0, 0f, false, false, false, 0);
        var occludedZombie = threat(5, CombatPlanner.ThreatKind.ZOMBIE, -4, 0, 4.0, 0f, false, false, true, 30);

        assertTrue(CombatPlanner.scoreThreat(creeper) > CombatPlanner.scoreThreat(baby));
        assertTrue(CombatPlanner.scoreThreat(baby) > CombatPlanner.scoreThreat(skel));
        assertTrue(CombatPlanner.scoreThreat(zombie) > CombatPlanner.scoreThreat(occludedZombie));
        assertEquals(creeper, CombatPlanner.pickPrimaryThreat(List.of(zombie, skel, baby, creeper)));
    }

    @Test
    void creeperCornersWithShieldTriggersBlockOtherwiseKiteOrFlee() {
        var swellingCreeper = threat(1, CombatPlanner.ThreatKind.CREEPER, 0, 3.2, 3.2, 0.55f, true, false, false, 0);
        var corneredCtx = new CombatPlanner.CombatContext(
            18f, 20f, 20, true, 9.0, true, true, 0, 16, true, true, -10.0,
            CombatPlanner.CombatStance.AUTO, List.of(swellingCreeper), false
        );
        assertEquals(CombatPlanner.TacticalAction.CREEPER_BLOCK, CombatPlanner.decideAction(corneredCtx));

        var calmCreeper = threat(1, CombatPlanner.ThreatKind.CREEPER, 0, 3.5, 3.5, 0.0f, false, false, false, 0);
        var openCtx = new CombatPlanner.CombatContext(
            18f, 20f, 20, true, 9.0, true, true, 0, 16, true, false, 15.0,
            CombatPlanner.CombatStance.AUTO, List.of(calmCreeper), false
        );
        assertEquals(CombatPlanner.TacticalAction.CREEPER_KITE, CombatPlanner.decideAction(openCtx));

        var unshieldedSwelling = new CombatPlanner.CombatContext(
            18f, 20f, 20, true, 9.0, false, false, 0, 16, true, false, 15.0,
            CombatPlanner.CombatStance.AUTO, List.of(swellingCreeper), false
        );
        assertEquals(CombatPlanner.TacticalAction.FLEE, CombatPlanner.decideAction(unshieldedSwelling));
    }

    @Test
    void skeletonWithShieldUsesShieldAdvanceAndIncomingArrowTriggersHold() {
        var skel = threat(1, CombatPlanner.ThreatKind.SKELETON, 0, 9.0, 9.0, 0f, false, true, false, 0);
        var advCtx = new CombatPlanner.CombatContext(
            20f, 20f, 20, true, 9.0, true, true, 0, 12, true, false, 12.0,
            CombatPlanner.CombatStance.AUTO, List.of(skel), false
        );
        assertEquals(CombatPlanner.TacticalAction.SHIELD_ADVANCE, CombatPlanner.decideAction(advCtx));

        var arrowCtx = new CombatPlanner.CombatContext(
            20f, 20f, 20, true, 9.0, true, true, 0, 12, true, false, 12.0,
            CombatPlanner.CombatStance.AUTO, List.of(skel), true
        );
        assertEquals(CombatPlanner.TacticalAction.SHIELD_HOLD, CombatPlanner.decideAction(arrowCtx));
    }

    @Test
    void lowHpTrappedUnderEquippedTriggersEmergencyShelterAndStrategistStanceOverrides() {
        var z1 = threat(1, CombatPlanner.ThreatKind.ZOMBIE, 0, 4.0, 4.0, 0f, false, false, false, 0);
        var z2 = threat(2, CombatPlanner.ThreatKind.SKELETON, 1, 6.0, 6.1, 0f, false, true, false, 0);
        var trappedLowHp = new CombatPlanner.CombatContext(
            8f, 20f, 14, true, 3.5, false, false, 0, 20, true, true, -5.0,
            CombatPlanner.CombatStance.AUTO, List.of(z1, z2), false
        );
        assertEquals(CombatPlanner.TacticalAction.EMERGENCY_SHELTER, CombatPlanner.decideAction(trappedLowHp));

        // Strategist explicitly issuing SHELTER overrides even healthy armed state!
        var strategistShelter = new CombatPlanner.CombatContext(
            18f, 20f, 18, true, 9.0, true, true, 0, 12, true, false, 15.0,
            CombatPlanner.CombatStance.SHELTER, List.of(z1), false
        );
        assertEquals(CombatPlanner.TacticalAction.EMERGENCY_SHELTER, CombatPlanner.decideAction(strategistShelter));
    }

    @Test
    void occludedOnlyThreatsTriggerCautiousPeekInsteadOfDroppingGuard() {
        var occ = threat(1, CombatPlanner.ThreatKind.ZOMBIE, 4, 2, 4.5, 0f, false, false, true, 20);
        var ctx = new CombatPlanner.CombatContext(
            20f, 20f, 20, true, 9.0, true, true, 0, 12, true, false, 12.0,
            CombatPlanner.CombatStance.AUTO, List.of(occ), false
        );
        assertEquals(CombatPlanner.TacticalAction.CAUTIOUS_PEEK, CombatPlanner.decideAction(ctx));
    }

    @Test
    void escapeEvaluationAvoidsCliffDropOffBehindPlayer() {
        // Threat is south (z=+5); directly north (z <= -1) is a steep cliff drop-off!
        // East and West are safe flat ground.
        CombatPlanner.CellProbe cliffNorth = (x, y, z) -> {
            if (z <= -1) return CombatPlanner.CellKind.PASSABLE; // cliff chasm!
            if (y <= 63) return CombatPlanner.CellKind.SOLID;
            return CombatPlanner.CellKind.PASSABLE;
        };
        var creeper = threat(1, CombatPlanner.ThreatKind.CREEPER, 0.5, 5.5, 5.0, 0.3f, true, false, false, 0);
        var esc = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(creeper), cliffNorth);

        // Must NOT retreat straight north into the cliff (dirZ should not strongly point negative)!
        assertTrue(esc.dirZ() > -0.45, "Retreat bearing should avoid northern cliff, got dir=(" + esc.dirX() + ", " + esc.dirZ() + ")");
        assertFalse(esc.trapped());
    }

    @Test
    void escapeEvaluationDetectsTrappedDeadEndRavine() {
        // Canyon walls at x <= -2, x >= 2, z <= -2 (solid up to y=68); hostiles blocking south at z=+3!
        CombatPlanner.CellProbe ravine = (x, y, z) -> {
            if (y <= 63) return CombatPlanner.CellKind.SOLID;
            if (x <= -2 || x >= 2 || z <= -2) return CombatPlanner.CellKind.SOLID;
            return CombatPlanner.CellKind.PASSABLE;
        };
        var z1 = threat(1, CombatPlanner.ThreatKind.ZOMBIE, 0.5, 3.0, 2.5, 0f, false, false, false, 0);
        var z2 = threat(2, CombatPlanner.ThreatKind.ZOMBIE, -0.5, 3.5, 3.2, 0f, false, false, false, 0);
        var esc = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(z1, z2), ravine);

        assertTrue(esc.trapped(), "Dead-end ravine with hostiles at mouth should be classified as trapped");
    }

    @Test
    void shelterModePrefersFastCornerBoxOrBurrowOverSlowTenBlockOpenBox() {
        CombatPlanner.CellProbe openFlat = (x, y, z) -> y <= 63 ? CombatPlanner.CellKind.SOLID : CombatPlanner.CellKind.PASSABLE;
        // On open flat ground with a dig tool, fast 2-block BURROW_DOWN beats slow 10-block box!
        assertEquals(
            CombatPlanner.ShelterMode.BURROW_DOWN,
            CombatPlanner.chooseShelterMode(0, 64, 0, 16, true, true, openFlat)
        );
        assertEquals(
            CombatPlanner.ShelterMode.BURROW_DOWN,
            CombatPlanner.chooseShelterMode(0, 64, 0, 3, true, true, openFlat)
        );
        // When floor is undiggable (e.g. tree canopy/obsidian) in completely open air (10 blocks needed), skip slow box!
        assertEquals(
            CombatPlanner.ShelterMode.NONE,
            CombatPlanner.chooseShelterMode(0, 64, 0, 16, true, false, openFlat)
        );

        // Ravine corner (3 walls already solid up to y+2): only needs 3 blocks -> BOX_OR_CORNER!
        CombatPlanner.CellProbe corner = (x, y, z) -> {
            if (y <= 63) return CombatPlanner.CellKind.SOLID;
            if (x == -1 || x == 1 || z == -1) return CombatPlanner.CellKind.SOLID;
            return CombatPlanner.CellKind.PASSABLE;
        };
        assertEquals(
            CombatPlanner.ShelterMode.BOX_OR_CORNER,
            CombatPlanner.chooseShelterMode(0, 64, 0, 4, true, true, corner)
        );
    }

    @Test
    void injuredArmedPlayerWithFoodUsesRetreatEatAndKiteBearingSteersIntoOpenSpace() {
        var z1 = threat(1, CombatPlanner.ThreatKind.ZOMBIE, 0.5, 4.5, 4.0, 0f, false, false, false, 0);
        var z2 = threat(2, CombatPlanner.ThreatKind.ZOMBIE, 3.5, 2.5, 3.6, 0f, false, false, false, 0);
        var hurtWithFood = new CombatPlanner.CombatContext(
            11f, 20f, 15, true, 8.0, true, true, 0, 16, true, false, 12.0,
            CombatPlanner.CombatStance.AUTO, List.of(z1, z2), false
        );
        assertEquals(CombatPlanner.TacticalAction.RETREAT_EAT, CombatPlanner.decideAction(hurtWithFood));

        // Same hurt armed+shielded player with full food (20) keeps kite-fighting instead of turning back to flee!
        var hurtFullFood = new CombatPlanner.CombatContext(
            10f, 20f, 20, true, 8.0, true, true, 0, 16, true, false, 12.0,
            CombatPlanner.CombatStance.AUTO, List.of(z1, z2), false
        );
        assertEquals(CombatPlanner.TacticalAction.FIGHT, CombatPlanner.decideAction(hurtFullFood));

        // Kite bearing steers into open NW space away from mobs to the S and E
        CombatPlanner.CellProbe flat = (x, y, z) -> y <= 63 ? CombatPlanner.CellKind.SOLID : CombatPlanner.CellKind.PASSABLE;
        var kite = CombatPlanner.computeCombatKiteBearing(0.5, 64, 0.5, z1, List.of(z1, z2), flat);
        assertFalse(kite.trapped());
        assertTrue(kite.dirX() < 0.25 && kite.dirZ() < 0.25,
            "Kite bearing should steer away from S+E mobs toward open NW space, got (" + kite.dirX() + "," + kite.dirZ() + ")");

        // Close melee zombie (2.4m) MUST outscore distant drawing skeleton (9m) and stay in FIGHT (not SHIELD_ADVANCE!)
        var closeZombie = threat(3, CombatPlanner.ThreatKind.ZOMBIE, 2.4, 0.0, 2.4, 0f, false, false, false, 0);
        var farSkel = threat(4, CombatPlanner.ThreatKind.SKELETON, 0.0, 9.0, 9.0, 0f, false, true, false, 0);
        assertTrue(CombatPlanner.scoreThreat(closeZombie) > CombatPlanner.scoreThreat(farSkel));
        var mixedCtx = new CombatPlanner.CombatContext(
            18f, 20f, 20, true, 9.0, true, true, 0, 16, true, false, 12.0,
            CombatPlanner.CombatStance.AUTO, List.of(closeZombie, farSkel), false
        );
        assertEquals(CombatPlanner.TacticalAction.FIGHT, CombatPlanner.decideAction(mixedCtx));

        // Anti-pincer check: flanked by two skeletons on opposite sides (W and E),
        // kite/escape bearing MUST break out perpendicular (N or S) so both end up in front of shield!
        var skelWest = threat(5, CombatPlanner.ThreatKind.SKELETON, -4.5, 0.5, 5.0, 0f, false, true, false, 0);
        var skelEast = threat(6, CombatPlanner.ThreatKind.SKELETON, 5.5, 0.5, 5.0, 0f, false, true, false, 0);
        var antiPincer = CombatPlanner.computeCombatKiteBearing(0.5, 64, 0.5, skelWest, List.of(skelWest, skelEast), flat);
        assertFalse(antiPincer.trapped());
        assertTrue(Math.abs(antiPincer.dirZ()) > 0.7,
            "Should break perpendicular out of E/W skeleton crossfire, got (" + antiPincer.dirX() + "," + antiPincer.dirZ() + ")");
    }

    @Test
    void escapeEvaluationFindsNarrowOneWideStaircaseUpward() {
        // 1-wide staircase ascending North (z = -1, -2, -3, -4 at x = 0, step up +1 Y per Z step);
        // solid rock walls on x != 0 and ahead south (z >= 1) blocked by an off-axis creeper!
        CombatPlanner.CellProbe stairNorth = (x, y, z) -> {
            if (x == 0 && z <= 0 && z >= -5) {
                int floorY = 54 + (-z) - 1;
                if (y <= floorY) return CombatPlanner.CellKind.SOLID;
                if (y <= floorY + 3) return CombatPlanner.CellKind.PASSABLE; // headroom to jump onto the next step
                return CombatPlanner.CellKind.SOLID;
            }
            return CombatPlanner.CellKind.SOLID;
        };
        // Creeper slightly off-axis south-east so relative rays miss exact North (-pi/2)
        var creeper = threat(1, CombatPlanner.ThreatKind.CREEPER, 0.9, 2.2, 2.3, 0.0f, false, false, false, 0);
        var esc = CombatPlanner.evaluateEscapeBearings(0.5, 54, 0.5, List.of(creeper), stairNorth);

        assertFalse(esc.trapped(), "1-wide cardinal staircase upward should be detected as an open escape route");
        assertTrue(esc.dirZ() < -0.8, "Escape direction should go straight North up the staircase, got dir=(" + esc.dirX() + ", " + esc.dirZ() + ")");
    }

    @Test
    void trappedUnshieldedCreeperNeverStartsAMultiBlockShelter() {
        var calmCreeper = threat(1, CombatPlanner.ThreatKind.CREEPER, 0.5, 2.5, 2.1, 0.0f, false, false, false, 0);
        var trappedNoShield = new CombatPlanner.CombatContext(
            20f, 20f, 20, false, 4.0, false, false, 0, 27, true, true, -20.0,
            CombatPlanner.CombatStance.DEFENSIVE, List.of(calmCreeper), false
        );
        assertEquals(CombatPlanner.TacticalAction.FLEE, CombatPlanner.decideAction(trappedNoShield));
    }

    @Test
    void aFreshFuseOwnsTheShieldEvenWithAnArrowAndCloserTargets() {
        var baby = threat(1, CombatPlanner.ThreatKind.BABY_ZOMBIE, -1, 0, 1, 0, false, false, false, 0);
        var closer = threat(2, CombatPlanner.ThreatKind.CREEPER, 0, -2, 2, 0, false, false, false, 0);
        for (int age : List.of(0, 4, 12)) {
            var fuse = threat(3, CombatPlanner.ThreatKind.CREEPER, 4, 0, 4, 0.04f, true, false, age > 0, age);
            var pack = List.of(baby, closer, fuse);
            assertEquals(fuse, CombatPlanner.pickPrimaryThreat(pack));
            assertTrue(SurvivalReflexes.shouldPreemptForThreat(fuse, true, false, 20));
            assertTrue(CombatPlanner.shelterBreach(List.of(fuse), false, false, 64));
            for (boolean ready : List.of(false, true)) {
                var context = new CombatPlanner.CombatContext(8, 20, 15, true, 9, true, ready, 0, 16, true,
                    false, 12, CombatPlanner.CombatStance.SHELTER, pack, true);
                assertEquals(ready ? CombatPlanner.TacticalAction.CREEPER_BLOCK : CombatPlanner.TacticalAction.FLEE,
                    CombatPlanner.decideAction(context, true));
            }
        }
    }

    @Test
    void anUnshieldedRunnerDoesNotChargeBackIntoACreeperOrDigUnderPressure() {
        var close = threat(1, CombatPlanner.ThreatKind.CREEPER, 3.5, 0, 3.5, 0, false, false, false, 0);
        var context = new CombatPlanner.CombatContext(18, 20, 18, true, 9, false, false, 0, 16, true,
            false, 12, CombatPlanner.CombatStance.AUTO, List.of(close), false);
        assertEquals(CombatPlanner.TacticalAction.FLEE, CombatPlanner.decideAction(context, true));
        assertTrue(CombatPlanner.shelterBreach(List.of(close), false, false));
        assertTrue(CombatPlanner.shelterBreach(List.of(), false, true));
        var fast = threat(2, CombatPlanner.ThreatKind.BABY_ZOMBIE, 8, 0, 8, 0, false, false, false, 0);
        var shooter = threat(3, CombatPlanner.ThreatKind.SKELETON, 12, 0, 12, 0, false, true, false, 0);
        assertFalse(CombatPlanner.safeToBurrow(List.of(fast), false));
        assertFalse(CombatPlanner.safeToBurrow(List.of(shooter), false));
        assertFalse(CombatPlanner.safeToBurrow(List.of(), true));
        assertTrue(CombatPlanner.safeToBurrow(List.of(), false));
    }

    @Test
    void aBiteNeedsTimeToFinishNotJustOneTickOfLostSight() {
        var archer = threat(1, CombatPlanner.ThreatKind.SKELETON, 8.5, 0.5, 8, 0, false, true, true, 4);
        var zombie = threat(2, CombatPlanner.ThreatKind.ZOMBIE, 4.5, 0.5, 4, 0, false, false, false, 0);
        var fuse = threat(3, CombatPlanner.ThreatKind.CREEPER, 4.5, 0.5, 4, 0.6f, true, false, false, 0);
        CombatPlanner.CellProbe flat = (x, y, z) -> y < 64 ? CombatPlanner.CellKind.SOLID : CombatPlanner.CellKind.PASSABLE;
        CombatPlanner.CellProbe wall = (x, y, z) -> x == 1 ? CombatPlanner.CellKind.SOLID : flat.probe(x, y, z);
        assertFalse(CombatPlanner.canFinishBite(0.5, 64, 0.5, List.of(archer), flat, 32, false));
        assertTrue(CombatPlanner.canFinishBite(0.5, 64, 0.5, List.of(archer), wall, 32, false));
        assertFalse(CombatPlanner.canFinishBite(0.5, 64, 0.5, List.of(zombie), flat, 32, false));
        assertTrue(CombatPlanner.canFinishBite(0.5, 64, 0.5, List.of(zombie), flat, 4, false));
        assertTrue(CombatPlanner.canFinishBite(0.5, 64, 0.5, List.of(), flat, 1, false));
        assertFalse(CombatPlanner.canFinishBite(0.5, 64, 0.5, List.of(fuse), wall, 1, false));
        assertFalse(CombatPlanner.canFinishBite(0.5, 64, 0.5, List.of(archer), wall, 5, true));
    }

    @Test
    void shelterColumnIntruderDetectsMobInPitAndOnBurrowRoof() {
        // Zombie dropped into 1x1 burrow at (-186, 14, 176)
        assertTrue(SurvivalReflexes.isIntruderInShelterColumn(
            -185.8, 14.0, 176.2, -185.2, 15.95, 176.8, -186, 14, 176, false));
        // Skeleton standing across burrow roof opening feet.up(2)
        assertTrue(SurvivalReflexes.isIntruderInShelterColumn(
            -233.9, 78.0, 295.2, -233.3, 79.99, 295.8, -234, 76, 295, true));
        assertFalse(SurvivalReflexes.isIntruderInShelterColumn(
            -233.9, 78.0, 295.2, -233.3, 79.99, 295.8, -234, 76, 295, false));
        // Distant mob outside shelter column
        assertFalse(SurvivalReflexes.isIntruderInShelterColumn(
            -183.0, 14.0, 176.2, -182.4, 15.95, 176.8, -186, 14, 176, true));
    }

    @Test
    void trappedInPitWithInReachHostileFightsInsteadOfBlockedFlee() {
        assertTrue(SurvivalReflexes.shouldFightInsteadOfBlockedFlee(true, true, 1.4, false));
        assertFalse(SurvivalReflexes.shouldFightInsteadOfBlockedFlee(true, true, 1.4, true));
        assertFalse(SurvivalReflexes.shouldFightInsteadOfBlockedFlee(false, true, 1.4, false));
        assertFalse(SurvivalReflexes.shouldFightInsteadOfBlockedFlee(true, true, 5.2, false));
    }

    @Test
    void burrowUnsealWaitsForRoofDropAndOpenGroundPrefersFleeOverBunkering() {
        assertTrue(SurvivalReflexes.shouldWaitForUnsealedRoofDrop(-1, 0));
        assertTrue(SurvivalReflexes.shouldWaitForUnsealedRoofDrop(-1, 15));
        assertFalse(SurvivalReflexes.shouldWaitForUnsealedRoofDrop(-1, 16));
        assertFalse(SurvivalReflexes.shouldWaitForUnsealedRoofDrop(3, 0));

        // Open terrain at 9 HP with clear escape route (bestRetreatScore=12) -> FLEE instead of boxing up in a field!
        var z1 = threat(1, CombatPlanner.ThreatKind.ZOMBIE, 0, 5.0, 5.0, 0f, false, false, false, 0);
        var z2 = threat(2, CombatPlanner.ThreatKind.ZOMBIE, 2, 5.0, 5.4, 0f, false, false, false, 0);
        var openFieldHurt = new CombatPlanner.CombatContext(
            9f, 20f, 16, false, 3.5, false, false, 0, 20, true, false, 12.0,
            CombatPlanner.CombatStance.AUTO, List.of(z1, z2), false
        );
        assertEquals(CombatPlanner.TacticalAction.FLEE, CombatPlanner.decideAction(openFieldHurt));

        // Calm distant outdoor zombie (11m away) does not hijack tasks when healthy & not recently hurt
        var distantZombie = threat(3, CombatPlanner.ThreatKind.ZOMBIE, 0, 11.0, 11.0, 0f, false, false, false, 0);
        assertFalse(SurvivalReflexes.shouldPreemptForThreat(distantZombie, true, false, 18.0f));
        // Close zombie (6m) or drawing skeleton (14m) DOES preempt
        var closeZombie = threat(4, CombatPlanner.ThreatKind.ZOMBIE, 0, 6.0, 6.0, 0f, false, false, false, 0);
        var drawingSkel = threat(5, CombatPlanner.ThreatKind.SKELETON, 0, 14.0, 14.0, 0f, false, true, false, 0);
        assertTrue(SurvivalReflexes.shouldPreemptForThreat(closeZombie, true, false, 18.0f));
        assertTrue(SurvivalReflexes.shouldPreemptForThreat(drawingSkel, true, false, 18.0f));

        // Escape bearing avoids retreating into deep water/ocean when dry inland bearings exist
        CombatPlanner.CellProbe oceanNorth = (x, y, z) -> {
            if (z <= -1 && y <= 63) return CombatPlanner.CellKind.WATER;
            if (y <= 63) return CombatPlanner.CellKind.SOLID;
            return CombatPlanner.CellKind.PASSABLE;
        };
        var zombieSouth = threat(6, CombatPlanner.ThreatKind.ZOMBIE, 0.5, 4.5, 4.0, 0f, false, false, false, 0);
        var esc = CombatPlanner.evaluateEscapeBearings(0.5, 64, 0.5, List.of(zombieSouth), oceanNorth);
        assertTrue(esc.dirZ() > -0.5, "Should avoid retreating straight north into ocean, got dir=(" + esc.dirX() + "," + esc.dirZ() + ")");
    }
}
