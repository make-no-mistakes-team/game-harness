package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.CombatPlanner.ThreatInfo;
import io.gameharness.survival.CombatPlanner.ThreatKind;
import java.util.List;
import org.junit.jupiter.api.Test;

final class MeleeGuardTest {
    private final MeleeGuard guard = new MeleeGuard();
    private static ThreatInfo mob(int id, ThreatKind kind, double distance, boolean occluded) {
        return new ThreatInfo(id, kind, distance, 60, 0, -.2, 0, 0, distance, 0, false, false, occluded, 0);
    }

    @Test void guardEarlyAndStayFacingTheAttackerPastTheOldReleaseAtTwelveTicks() {
        for (int tick = 0; tick <= 43; tick++) {
            var enemy = mob(1, ThreatKind.MELEE_OTHER, Math.max(2, 5 - tick * .3), false);
            assertTrue(MeleeGuard.approaching(enemy));
            guard.observe(tick, enemy, List.of(enemy), false, tick == 10);
            assertEquals(tick >= 10 && tick <= 42, guard.underAttack(tick, enemy));
            if (tick == 11) {
                assertTrue(guard.canAnswer(tick, enemy));
                guard.answered();
            }
            if (tick >= 11) assertFalse(guard.canAnswer(tick, enemy));
        }
    }

    @Test void anIncomingShotOrAChangedTargetCannotCreateACounterWindow() {
        var enemy = mob(1, ThreatKind.MELEE_OTHER, 2.3, false);
        var other = mob(2, ThreatKind.ZOMBIE, 2.2, false);
        for (var replacement : List.of(other, mob(1, ThreatKind.SKELETON, 2, false),
                mob(1, ThreatKind.MELEE_OTHER, 2, true), mob(1, ThreatKind.CREEPER, 2, false),
                mob(1, ThreatKind.MELEE_OTHER, 7, false))) {
            guard.observe(1, enemy, List.of(enemy), false, true);
            guard.observe(2, replacement, List.of(replacement), false, false);
            assertFalse(guard.underAttack(2, replacement));
            assertFalse(guard.canAnswer(2, enemy));
        }
        guard.observe(4, enemy, List.of(enemy), true, true);
        assertFalse(guard.canAnswer(4, enemy));
        guard.observe(5, enemy, List.of(enemy, other), false, true);
        assertFalse(guard.canAnswer(5, enemy));
        guard.observe(6, enemy, List.of(enemy), false, true);
        assertTrue(guard.canAnswer(6, enemy));
        guard.observe(8, enemy, List.of(enemy), false, false);
        assertFalse(guard.canAnswer(8, enemy));
    }
}
