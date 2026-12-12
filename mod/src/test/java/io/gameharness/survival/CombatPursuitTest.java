package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

final class CombatPursuitTest {
    private static final CellProbe FLAT = (x, y, z) -> y < 64 ? SOLID : PASSABLE;

    private static ThreatInfo archer(int id, int dy) {
        return new ThreatInfo(id, ThreatKind.SKELETON, 0.5, 64 + dy, 7.5, 0, 0, 0,
            Math.hypot(7, dy), 0, false, true, false, 0);
    }

    private static CombatContext unshielded(float hp, ThreatInfo... enemies) {
        return new CombatContext(hp, 20, 17, true, 8.3, false, false, 0, 12, true,
            false, 12, CombatStance.AUTO, List.of(enemies), false);
    }

    @Test
    void armedRunnerCommitsThroughFirstArrowButNotCrossfireOrCriticalHealth() {
        var skeleton = archer(1, 0);
        assertEquals(TacticalAction.RUSH, decideAction(unshielded(14, skeleton)));
        assertEquals(TacticalAction.RUSH, decideAction(unshielded(11, skeleton)));
        assertEquals(TacticalAction.FLEE, decideAction(unshielded(14, skeleton, archer(2, 1))));
        assertEquals(TacticalAction.FLEE, decideAction(unshielded(14, skeleton), true));
        assertEquals(TacticalAction.RETREAT_EAT, decideAction(unshielded(7, skeleton)));
        var step = approach(0.5, 64, 0.5, 0, skeleton, List.of(skeleton), FLAT, false, 1);
        assertNotNull(step);
        assertTrue(step.dz() > 0.95 && step.runout());
    }

    @Test
    void nearbyArcherDoesNotGetAFreeShotDuringAnUnnecessaryMeal() {
        var close = new ThreatInfo(1, ThreatKind.SKELETON, 0.5, 64, 3.4, 0, 0, 0, 2.9, 0, false, true, false, 0);
        assertEquals(TacticalAction.FIGHT, decideAction(unshielded(11, close)));
    }

    @Test
    void anObservedWallCanBreakSightInsteadOfRunningStraightDownTheShootingLane() {
        CellProbe wall = (x, y, z) -> x >= 1 && z == 0 ? SOLID : FLAT.probe(x, y, z);
        var route = evaluateEscapeBearings(0.5, 64, 0.5, List.of(archer(1, 0)), wall);
        assertFalse(route.trapped());
        assertTrue(route.dirX() > 0.3 && route.dirZ() < -0.5);
    }

    @Test
    void staleShelterCannotPreemptAHealthyRushOrImmediateBlastDefence() {
        var stale = new CombatContext(20, 20, 20, true, 8.3, false, false, 0, 12, true,
            false, 12, CombatStance.SHELTER, List.of(archer(1, 0)), false);
        assertEquals(TacticalAction.RUSH, decideAction(stale));
        var fuse = new ThreatInfo(2, ThreatKind.CREEPER, 0, 64, 3, 0, 0, 0, 3, 0.7f, true, false, false, 0);
        var urgent = new CombatContext(10, 20, 20, true, 8.3, true, true, 0, 12, true,
            true, -100, CombatStance.SHELTER, List.of(fuse), false);
        assertEquals(TacticalAction.CREEPER_BLOCK, decideAction(urgent));
    }

    @Test
    void noRushAcrossGapLiquidOrUnknownHeadroomEvenWithADryFarBank() {
        var skeleton = archer(1, 0);
        for (var blocked : List.of(PASSABLE, WATER, UNKNOWN, HAZARD)) {
            CellProbe gap = (x, y, z) -> z == 1 && y <= 63 ? blocked : FLAT.probe(x, y, z);
            assertNull(approach(0.5, 64, 0.5, 0, skeleton, List.of(skeleton), gap, false, 1));
        }
        CellProbe blind = (x, y, z) -> z == 1 && y == 65 ? UNKNOWN : FLAT.probe(x, y, z);
        assertNull(approach(0.5, 64, 0.5, 0, skeleton, List.of(skeleton), blind, false, 1));
    }

    @Test
    void stepTowardHighGroundAndFlankACliffWithoutCuttingACorner() {
        var skeleton = archer(1, 3);
        CellProbe stair = (x, y, z) -> y < 64 + Math.min(Math.max(z, 0), 2) ? SOLID : PASSABLE;
        var up = approach(0.5, 64, 0.5, 0, skeleton, List.of(skeleton), stair, false, 1);
        assertNotNull(up);
        assertTrue(up.jump() && up.dz() > 0.95);
        CellProbe flank = (x, y, z) -> x < 0 || (x == 0 && z > 0) || (x > 0 && y <= 64)
            ? SOLID : FLAT.probe(x, y, z);
        var side = approach(0.5, 64, 0.5, 0, skeleton, List.of(skeleton), flank, true, 1);
        assertNotNull(side);
        assertTrue(side.jump() && side.dx() > 0.95, "take the stair to the right, not a diagonal into the wall");
    }

    @Test
    void repeatedBlocksJumpsAndTargetSwitchesCannotRenewPursuit() {
        var chase = new CombatPursuit();
        for (int tick = 0; tick < 70; tick++) {
            int id = tick % 5 == 0 ? 2 : 1;
            boolean grounded = tick % 3 != 0;
            chase.observe(id, tick, grounded ? 8 + (tick % 2) * 0.15 : 7, 20, grounded);
        }
        assertTrue(chase.stalled(1, 70, true));
        chase.retire(1, 70);
        assertTrue(chase.disengaged(1, 135));
        assertFalse(chase.disengaged(2, 135));
        assertFalse(chase.disengaged(1, 400));
    }

    @Test
    void trueClosureAndDamageToTargetBuyTimeButNoHitAtMeleeDistanceIsBounded() {
        var chase = new CombatPursuit();
        chase.observe(1, 0, 8, 20, true);
        chase.observe(1, 18, 6, 20, true);
        chase.observe(1, 36, 3, 20, true);
        chase.observe(1, 54, 2.4, 11, true);
        assertFalse(chase.stalled(1, 62, false));
        chase.observe(1, 114, 2.4, 11, true);
        assertTrue(chase.stalled(1, 114, false));
        chase.retire(1, 114);
        assertTrue(chase.ignore(1, 115, 2.4, false));
        assertFalse(chase.ignore(1, 120, 1.6, false));
        chase.retire(1, 122);
        assertFalse(chase.ignore(1, 123, 2.4, true));
    }

    @Test
    void aPursuerClosingAgainAfterSeparationIsNotHiddenByAnOldMeleeRange() {
        var chase = new CombatPursuit();
        chase.observe(1, 0, 1.5, 20, true);
        chase.observe(1, 40, 7, 20, true);
        chase.observe(1, 41, 5, 20, false);
        chase.retire(1, 41);
        assertTrue(chase.ignore(1, 42, 6.9, false));
        assertFalse(chase.ignore(1, 44, 6.1, false));
        assertFalse(chase.stalled(1, 45, false));
    }

    @Test
    void staleCreeperMemoryDoesNotDisplaceALiveTargetOrTriggerAnotherPeek() {
        var memory = new ThreatInfo(2, ThreatKind.CREEPER, 0, 64, 3, 0, 0, 0, 3, 0.7f, true, false, true, 20);
        assertFalse(SurvivalReflexes.shouldPreemptForThreat(memory, false, false, 20));
        assertEquals(archer(1, 0), pickPrimaryThreat(List.of(memory, archer(1, 0))));
        assertFalse(SurvivalReflexes.isShelterUseful(0, false, 16, 20, 2));
    }
}
