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
        assertNull(standoff.next(60, POS, BELOW, terrain, false));
        assertEquals(STEP, standoff.next(61, POS, BELOW, bank(SOLID, WATER), false).kind());
    }

    @Test void unchangedFootingDoesNotRestartAStalledStepOrRepeatTheSameCut() {
        var terrain = bank(SOLID, SOLID);
        int barriers = 0, steps = 0, cuts = 0;
        for (int tick = 0; tick < 1100; tick++) {
            Vec3d here = POS.add(.02 * (tick % 2), 0, 0);
            if (!ready(tick, here, BELOW)) continue;
            var plan = standoff.next(tick, here, BELOW, terrain, true);
            if (plan == null) continue;
            switch (plan.kind()) {
                case BARRIER -> barriers++;
                case STEP -> steps++;
                case CUT -> {
                    assertEquals(FEET.north().up(), plan.target());
                    cuts++;
                }
                case INSPECT -> fail("all surrounding cells are witnessed");
            }
        }
        assertEquals(24, barriers);
        assertEquals(24, steps);
        assertTrue(MeleeStandoff.canSeal(FEET, terrain, 6), "the roof and two walls allow a short enclosure");
        assertFalse(MeleeStandoff.canSeal(FEET, terrain, 3));
        assertFalse(MeleeStandoff.canSeal(FEET, (x, y, z) -> y == 66 ? PASSABLE : terrain.probe(x, y, z), 6));
        assertFalse(MeleeStandoff.canSeal(FEET, (x, y, z) -> x == 1 ? WATER : terrain.probe(x, y, z), 6));
        assertEquals(42, cuts);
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
