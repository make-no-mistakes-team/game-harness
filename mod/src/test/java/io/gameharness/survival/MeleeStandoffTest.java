package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static io.gameharness.survival.MeleeStandoff.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class MeleeStandoffTest {
    private static final BlockPos FEET = new BlockPos(0, 64, 0);
    private static final Vec3d POS = Vec3d.ofBottomCenter(FEET);
    private static final ThreatInfo BELOW = mob(1, ThreatKind.ZOMBIE, 5, false, 0);
    private final MeleeStandoff standoff = new MeleeStandoff();

    private static ThreatInfo mob(int id, ThreatKind kind, double dist, boolean drawing, int age) {
        return new ThreatInfo(id, kind, .5, 61, .5 + Math.sqrt(Math.max(0, dist * dist - 9)),
            0, 0, 0, dist, 0, false, drawing, age > 0, age);
    }

    /** Two retaining walls under a shallow roof, a side tread and a lower bank. */
    private static CellProbe bank(CellKind side, CellKind lower) {
        return (x, y, z) -> {
            if (x == 0 && z == 0) return y < 64 || y >= 66 ? SOLID : PASSABLE;
            if (z == 0 && x == 1) return y == 63 ? side : PASSABLE;
            if (x == 0 && z == 1) return y == 62 ? lower : PASSABLE;
            if (x == -1 && z == 0 || z == -1 && x == 0) return SOLID;
            return UNKNOWN;
        };
    }

    private boolean ready(int tick, Vec3d pos, ThreatInfo contact) {
        return standoff.ready(tick, pos, true, false, contact, List.of(contact));
    }

    @Test void aStableMeleeContactBelowTheSillLeadsToCoverWhileTheSideTreadStaysOpen() {
        var terrain = bank(SOLID, SOLID);
        var contacts = SurvivalReflexes.combatContacts(List.of(BELOW), 0, 64, 0, true, false, 20, terrain);
        assertEquals(List.of(BELOW), contacts);
        var course = new RetreatCourse();
        var east = new EscapeAssessment(1, 0, 0, 1, true);
        course.follow(east, 0, .5, .5, true);
        course.follow(east, 10, .5, .5, true);
        assertTrue(evaluateEscapeBearings(.5, 64, .5, contacts, terrain, course, 0).trapped());
        assertNull(escapeStep(.5, 64, .5, 0, contacts, terrain, course));
        for (int tick = 0; tick < 24; tick++) {
            var bobbing = mob(1, ThreatKind.ZOMBIE, tick % 2 == 0 ? 5.2 : 4.9, false, 0);
            assertFalse(ready(tick, POS, bobbing));
        }
        assertTrue(ready(24, POS, BELOW));
        var action = standoff.next(24, POS, BELOW, terrain, true);
        assertEquals(BARRIER, action.kind());
        assertEquals(FEET.south(), action.target());
        assertFalse(breaksSight(0, 64, 0, BELOW, terrain), "intent alone provides no cover");
        CellProbe secured = (x, y, z) -> x == 0 && z == 1 && y >= 64 ? SOLID : terrain.probe(x, y, z);
        assertTrue(breaksSight(0, 64, 0, BELOW, secured));
        assertNull(MeleeStandoff.barrier(FEET, BELOW, secured));
        assertEquals(contacts, SurvivalReflexes.combatContacts(contacts, 0, 64, 0, true, false, 20, secured),
            "a still-visible threat remains actionable even after a placement");
    }

    @Test void aBlockedFaceOrMissingStockLeadsToAnActualDryStepAndNeverSealsTheOnlyExit() {
        var terrain = bank(SOLID, SOLID);
        var barrier = standoff.next(1, POS, BELOW, terrain, true);
        assertEquals(BARRIER, barrier.kind());
        standoff.reject(barrier);
        var side = standoff.next(2, POS, BELOW, terrain, true);
        assertEquals(STEP, side.kind());
        assertEquals(FEET.east(), side.target());
        assertEquals(side, standoff.next(3, POS, BELOW, terrain, false));
        var changed = bank(WATER, SOLID);
        assertNull(MeleeStandoff.barrier(FEET, BELOW, changed));
        var recess = standoff.next(4, POS, BELOW, changed, true);
        assertEquals(CUT, recess.kind());
        assertEquals(FEET.north().up(), recess.target());
    }

    @Test void aimingAtUnknownGroundCannotRenewAnExitWithoutEvidence() {
        var terrain = bank(WATER, UNKNOWN);
        var inspect = standoff.next(0, POS, BELOW, terrain, false);
        assertEquals(INSPECT, inspect.kind());
        assertEquals(FEET.south().down(2), inspect.target());
        assertEquals(CUT, standoff.next(15, POS, BELOW, terrain, false).kind());
        assertEquals(FEET.west().up(), standoff.next(60, POS, BELOW, terrain, false).target(),
            "a protected rear wall leaves a second supported side pocket");
        assertNull(standoff.next(103, POS, BELOW, terrain, false));
        assertEquals(STEP, standoff.next(104, POS, BELOW, bank(SOLID, WATER), false).kind());
    }

    @Test void unchangedFootingDoesNotRestartAStalledStepOrRepeatTheSameCut() {
        var terrain = bank(SOLID, SOLID);
        int barriers = 0, steps = 0, rear = 0, side = 0, views = 0, surveys = 0;
        for (int tick = 0; tick < 1100; tick++) {
            Vec3d here = POS.add(.02 * (tick % 2), 0, 0);
            if (!ready(tick, here, BELOW) || !standoff.due(tick)) continue;
            surveys++;
            var plan = standoff.next(tick, here, BELOW, terrain, true);
            if (plan == null) continue;
            switch (plan.kind()) {
                case BARRIER -> barriers++;
                case STEP -> steps++;
                case CUT -> {
                    if (plan.target().equals(FEET.north().up())) rear++;
                    else {
                        assertEquals(FEET.west().up(), plan.target());
                        side++;
                    }
                }
                case INSPECT -> {
                    assertEquals(FEET.east(2).down(), plan.target());
                    views++;
                }
            }
        }
        assertEquals(24, barriers);
        assertEquals(24, steps);
        assertTrue(MeleeStandoff.canSeal(FEET, terrain, 6), "the roof and two walls allow a short enclosure");
        assertFalse(MeleeStandoff.canSeal(FEET, terrain, 3));
        assertFalse(MeleeStandoff.canSeal(FEET, (x, y, z) -> y == 66 ? PASSABLE : terrain.probe(x, y, z), 6));
        assertFalse(MeleeStandoff.canSeal(FEET, (x, y, z) -> x == 1 ? WATER : terrain.probe(x, y, z), 6));
        assertEquals(42, rear);
        assertEquals(42, side);
        assertEquals(14, views);
        assertTrue(standoff.waiting(1099));
        assertTrue(surveys < 300, "no full survey every tick after exhausting the local options");
        var east = new EscapeAssessment(1, 0, 0, 1, true);
        assertTrue(standoff.failedStep(1099, POS, east, BELOW), "the generic sidestep must not reissue the blocked move");
        assertFalse(ready(1100, POS.add(1, 0, 0), BELOW));
    }

    @Test void closureKnockbackNewAttackersAndActualThreatsInterruptTheResponse() {
        for (int tick = 0; tick < 25; tick++) ready(tick, POS, BELOW);
        assertTrue(ready(25, POS, BELOW));
        assertFalse(ready(26, POS, mob(1, ThreatKind.ZOMBIE, 4.3, false, 0)));
        assertFalse(ready(27, POS, mob(1, ThreatKind.ZOMBIE, 3.2, false, 0)));
        assertFalse(standoff.ready(30, POS, false, false, BELOW, List.of(BELOW)));
        assertFalse(standoff.ready(31, POS, true, true, BELOW, List.of(BELOW)));
        for (var kind : List.of(ThreatKind.CREEPER, ThreatKind.SKELETON, ThreatKind.TRIDENT_DROWNED,
                ThreatKind.SPIDER, ThreatKind.BABY_ZOMBIE)) {
            var other = mob(2, kind, 6, false, 0);
            for (int tick = 0; tick <= 40; tick++) assertFalse(ready(tick, POS, other));
            assertFalse(standoff.ready(45, POS, true, false, BELOW, List.of(other, BELOW)));
        }
        for (int tick = 50; tick <= 80; tick++) ready(tick, POS, BELOW);
        assertFalse(ready(81, POS.add(1, 0, 0), BELOW));
        standoff.reset();
        assertFalse(ready(82, POS, BELOW));
    }

    @Test void aFourBlockContactOutsideRealReachCanPromptAnUnequippedEscape() {
        var opponent = mob(1, ThreatKind.ZOMBIE, 4, false, 0);
        assertFalse(SurvivalReflexes.shouldFightInsteadOfBlockedFlee(true, true, 3.1, false));
        assertTrue(SurvivalReflexes.shouldFightInsteadOfBlockedFlee(true, true, 2.9, false));
        for (int tick = 0; tick <= 24; tick++) assertEquals(tick == 24, ready(tick, POS, opponent));
        var plan = standoff.next(24, POS, opponent, bank(SOLID, SOLID), false);
        assertEquals(STEP, plan.kind());
        assertEquals(FEET.east(), plan.target());
        assertEquals(List.of(opponent), SurvivalReflexes.combatContacts(List.of(opponent), 0, 64, 0,
            true, false, 20, bank(SOLID, SOLID)), "an escape does not dismiss a visible mob");
    }

    @Test void aSecondStationaryMobVetoesStepsTowardItWithoutFreezingTheOtherExits() {
        var east = new ThreatInfo(2, ThreatKind.ZOMBIE, 8.5, 64, .5, 0, 0, 0, 8, 0, false, false, false, 0);
        var pair = List.of(BELOW, east);
        for (int tick = 0; tick <= 24; tick++) {
            assertEquals(tick == 24, standoff.ready(tick, POS, true, false, tick % 2 == 0 ? BELOW : east, pair));
        }
        var plan = standoff.next(24, POS, BELOW, bank(SOLID, SOLID), false);
        assertEquals(CUT, plan.kind());
        assertEquals(FEET.north().up(), plan.target(), "the eastern tread would close on the second contact");
        var approaching = new ThreatInfo(2, ThreatKind.ZOMBIE, 7.5, 64, .5, 0, 0, 0, 7, 0, false, false, false, 0);
        assertFalse(standoff.ready(25, POS, true, false, BELOW, List.of(BELOW, approaching)));
        assertFalse(standoff.ready(26, POS, true, false, BELOW, List.of(BELOW, east,
            mob(3, ThreatKind.ZOMBIE, 6, false, 0))));
        assertFalse(standoff.ready(27, POS, true, false, BELOW, List.of(BELOW,
            mob(2, ThreatKind.TRIDENT_DROWNED, 8, true, 0))));
    }

    @Test void onlyNewGroundEvidenceReopensTheFailedTread() {
        var terrain = bank(SOLID, SOLID);
        var step = standoff.next(0, POS, BELOW, terrain, false);
        assertEquals(STEP, step.kind());
        standoff.reject(step);
        assertEquals(INSPECT, standoff.next(1, POS, BELOW, terrain, false).kind());
        CellProbe onward = (x, y, z) -> x == 2 && z == 0 ? y == 63 ? SOLID : PASSABLE : terrain.probe(x, y, z);
        assertEquals(step, standoff.next(2, POS, BELOW, onward, false));
        standoff.reject(step);
        for (int tick = 3; tick < 50; tick++) {
            var next = standoff.next(tick, POS, BELOW, tick % 2 == 0 ? onward : terrain, false);
            assertNotEquals(step, next, "flickering the same witness cannot buy another attempt");
        }
    }

    @Test void aShallowSwimmerCanTakeAWitnessedSideStrokeOrLearnAboutAnUnknownBank() {
        ShoreExit.Probe water = p -> {
            if (p.getZ() != 0 || p.getX() < 0 || p.getX() > 1) return ShoreExit.Cell.BLOCKED;
            return p.getY() == 64 ? ShoreExit.Cell.WATER : ShoreExit.Cell.OPEN;
        };
        CellProbe seen = (x, y, z) -> x == 2 && z == 0 ? UNKNOWN : SOLID;
        var stroke = standoff.wet(1, POS, BELOW, water, seen);
        assertEquals(STEP, stroke.kind());
        assertEquals(FEET.east(), stroke.target());
        var inspect = standoff.wet(26, POS, BELOW, water, seen);
        assertEquals(INSPECT, inspect.kind());
        assertEquals(FEET.east(2), inspect.target());
        assertNull(standoff.wet(42, POS, BELOW, water, seen));
        ShoreExit.Probe shore = p -> p.equals(FEET.east()) ? ShoreExit.Cell.SOLID : water.at(p);
        var land = standoff.wet(43, POS, BELOW, shore, seen);
        assertEquals(STEP, land.kind());
        assertEquals(FEET.east().up(), land.target());
        ShoreExit.Probe low = p -> p.equals(FEET.east().up(2)) ? ShoreExit.Cell.BLOCKED : shore.at(p);
        assertNull(standoff.wet(44, POS, BELOW, low, seen), "no blind ascent into a ceiling");
    }

    @Test void aWitnessedStepDownMustGainRatherThanLoseSeparationInHeight() {
        CellProbe lower = (x, y, z) -> x == 0 && z == 0 ? y < 64 ? SOLID : PASSABLE
            : x == 1 && z == 0 ? y < 63 ? SOLID : PASSABLE : HAZARD;
        var away = new ThreatInfo(1, ThreatKind.ZOMBIE, -4.5, 64, .5, 0, 0, 0, 5, 0, false, false, false, 0);
        var step = standoff.next(1, POS, away, lower, false);
        assertEquals(STEP, step.kind());
        assertEquals(FEET.east().down(), step.target());
        var dangerous = standoff.next(2, POS, BELOW, lower, false);
        assertTrue(dangerous == null || dangerous.kind() != STEP);
    }

    @Test void aHandClearedSideNotchOpensAGearlessEscape() {
        var terrain = bank(WATER, WATER);
        var rear = standoff.next(1, POS, BELOW, terrain, false);
        assertEquals(FEET.north().up(), rear.target());
        standoff.reject(rear);
        var side = standoff.next(2, POS, BELOW, terrain, false);
        assertEquals(FEET.west().up(), side.target());
        CellProbe openedHead = (x, y, z) -> x == -1 && z == 0 && y == 65 ? PASSABLE : terrain.probe(x, y, z);
        assertEquals(FEET.west(), standoff.next(3, POS, BELOW, openedHead, false).target());
        CellProbe opened = (x, y, z) -> x == -1 && z == 0 && y == 64 ? PASSABLE : openedHead.probe(x, y, z);
        var step = standoff.next(4, POS, BELOW, opened, false);
        assertEquals(STEP, step.kind());
        assertEquals(FEET.west(), step.target());
    }

    @Test void aRecentlyDrawingArcherCanStillReachAnExposedBiteAfterSteeringExpires() {
        CellProbe level = (x, y, z) -> y < 64 ? SOLID : PASSABLE;
        var shooter = mob(7, ThreatKind.SKELETON, 12, true, 55);
        assertFalse(SurvivalReflexes.shouldPreemptForThreat(shooter, true, false, 4));
        assertTrue(SurvivalReflexes.exposedArcher(FEET, List.of(shooter), level));
        CellProbe cover = (x, y, z) -> z == 1 ? SOLID : level.probe(x, y, z);
        assertFalse(SurvivalReflexes.exposedArcher(FEET, List.of(shooter), cover));
        assertFalse(SurvivalReflexes.exposedArcher(FEET, List.of(), level));
        assertFalse(SurvivalReflexes.exposedArcher(FEET, List.of(mob(8, ThreatKind.SKELETON, 24, true, 25)), level));
    }
}
