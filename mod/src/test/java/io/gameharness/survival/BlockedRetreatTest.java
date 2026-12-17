package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class BlockedRetreatTest {
    private static final CellProbe FLAT = (x, y, z) -> y < 64 ? SOLID : PASSABLE;
    private static final ThreatInfo ARCHER = new ThreatInfo(1, ThreatKind.SKELETON,
        0.5, 64, 7.5, 0, 0, 0, 7, 0, false, true, false, 0);

    private static CombatContext cornered(float health, double weapon, CombatStance stance, ThreatInfo... threats) {
        return new CombatContext(health, 20, 20, false, weapon, false, false, 0, 0, false,
            true, -100, stance, List.of(threats), false);
    }

    @Test
    void anUnarmedSwimmerPinnedByAnArcherHeadsForTheBankThroughTheJump() {
        var threats = List.of(ARCHER);
        var ctx = cornered(18, 1, CombatStance.AUTO, ARCHER);
        assertEquals(TacticalAction.FLEE, decideAction(ctx, true));
        var course = new RetreatCourse();
        ShoreExit.Probe bank = p -> {
            if (p.getY() > 63) return ShoreExit.Cell.OPEN;
            return p.getX() >= 2 ? ShoreExit.Cell.SOLID : ShoreExit.Cell.WATER;
        };
        var lip = new BlockPos(2, 64, 0);
        var first = course.bankStep(new Vec3d(0.5, 63, 0.5), true, false, 10, threats, bank);
        assertEquals(lip, first.target());
        assertTrue(first.jump());
        var airborne = course.bankStep(new Vec3d(1.8, 64.1, 0.5), false, false, 20, threats, bank);
        assertEquals(lip, airborne.target());
        var landed = course.bankStep(new Vec3d(2.4, 64, 0.5), false, true, 24, threats, bank);
        assertTrue(landed.target().getX() > lip.getX());
        course.reset();
        assertNull(course.bankStep(new Vec3d(1.8, 64.1, 0.5), false, false, 25, threats, bank));
    }

    @Test
    void anUnsafeOrOccupiedLipDoesNotPullTheRunnerThroughTheFiringLine() {
        var course = new RetreatCourse();
        var pos = new Vec3d(0.5, 63, 0.5);
        ShoreExit.Probe channel = p -> {
            if (p.getY() > 63) return ShoreExit.Cell.OPEN;
            if (p.getZ() >= 5) return ShoreExit.Cell.SOLID;
            return p.getX() < 0 || p.getZ() < 0 ? ShoreExit.Cell.BLOCKED : ShoreExit.Cell.WATER;
        };
        var step = course.bankStep(pos, true, false, 1, List.of(ARCHER), channel);
        assertTrue(step.target().getX() > 0, "follow the open water to the side of the archer");
        assertEquals(0, step.target().getZ(), "do not approach the guarded lip");
        assertTrue(ShoreExit.clearLane(pos, Vec3d.ofBottomCenter(step.target()), 63, .3, false, channel));
        ShoreExit.Probe blocked = p -> p.getX() == 1 && p.getY() == 64 ? ShoreExit.Cell.BLOCKED : channel.at(p);
        var next = course.bankStep(pos, true, false, 2, List.of(ARCHER), blocked);
        assertNull(next.target(), "recheck the entire lane when an intervening cell becomes blocked");
        assertNull(next.cut());
    }

    @Test
    void twoFailedHeadingsStillLeaveAThirdExitAndKnockbackIsNotProgress() {
        var course = new RetreatCourse();
        var east = new EscapeAssessment(1, 0, 8, 1, false);
        var south = new EscapeAssessment(0, 1, 8, 1, false);
        course.follow(east, 0, 0, 0, true);
        course.follow(east, 10, -1.9, 0, true);
        assertTrue(course.blocked(1, 0));
        course.follow(south, 11, -1.9, 0, true);
        course.follow(south, 21, -1.9, 0, true);
        assertTrue(course.blocked(1, 0));
        assertTrue(course.blocked(0, 1));
        assertFalse(course.blocked(0, -1));
        var next = evaluateEscapeBearings(-1.9, 64, 0.5, List.of(ARCHER), FLAT, course);
        assertFalse(next.trapped());
        assertTrue(next.dirZ() < -0.5);
    }

    @Test
    void aBlockedEscapePermitsOnlyAHealthyEquippedCounterAgainstOneVisibleArcher() {
        assertEquals(TacticalAction.RUSH, decideAction(cornered(18, 8, CombatStance.AUTO, ARCHER), true));
        assertEquals(TacticalAction.FLEE, decideAction(cornered(18, 8, CombatStance.FLEE, ARCHER), true));
        assertEquals(TacticalAction.FLEE, decideAction(cornered(6, 8, CombatStance.AUTO, ARCHER), true));
        var other = new ThreatInfo(2, ThreatKind.SKELETON, 5, 64, 0, 0, 0, 0, 5, 0, false, true, false, 0);
        assertEquals(TacticalAction.FLEE, decideAction(cornered(18, 8, CombatStance.AUTO, ARCHER, other), true));
        assertEquals(TacticalAction.EVADE_TRIDENT,
            decideAction(cornered(18, 8, CombatStance.AUTO, ARCHER), true, true));
    }

    @Test
    void aCounterCanRoundTheCornerButNotChargeAnIslandOrAnUnclimbablePerch() {
        CellProbe wall = (x, y, z) -> x == 0 && z == 1 ? SOLID : FLAT.probe(x, y, z);
        var step = counterApproach(0.5, 64, 0.5, 0, ARCHER, wall, false, 1);
        assertNotNull(step);
        assertTrue(Math.abs(step.dx()) > 0.95);
        for (var obstruction : List.of(WATER, UNKNOWN, HAZARD, PASSABLE)) {
            CellProbe gap = (x, y, z) -> z == 3 && y < 64 ? obstruction : FLAT.probe(x, y, z);
            assertNull(counterApproach(0.5, 64, 0.5, 0, ARCHER, gap, true, 1));
        }
        var high = new ThreatInfo(2, ThreatKind.SKELETON, 0.5, 69, 4.5, 0, 0, 0, 6.4, 0, false, true, false, 0);
        assertNull(counterApproach(0.5, 64, 0.5, 0, high, FLAT, false, 1));
    }

    @Test
    void aOneStepSidestepIsNotARunwayAndCannotBounceBackToTheSameCell() {
        var course = new RetreatCourse();
        var threats = List.of(ARCHER);
        CellProbe shelf = (x, y, z) -> (x == 0 || x == 1) && z == 0 ? FLAT.probe(x, y, z) : UNKNOWN;
        var step = escapeStep(0.5, 64, 0.5, 0, threats, shelf, course);
        assertNotNull(step);
        assertTrue(step.dirX() > 0.95);
        assertFalse(hasRunout(0.5, 64, 0.5, step, shelf));
        course.follow(step, 1, 0.5, 0.5, true);
        assertNull(escapeStep(1.5, 64, 0.5, 0, threats, shelf, course));
    }
}
