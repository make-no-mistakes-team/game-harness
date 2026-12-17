package io.gameharness.survival;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CoPilotSurvivalTest {
    @Test
    void urgentEatingRequiresActualHungerAndARealEmergency() {
        assertFalse(CoPilotSurvival.criticalHunger(20, 20));
        assertFalse(CoPilotSurvival.criticalHunger(7, 20));
        assertFalse(CoPilotSurvival.criticalHunger(20, 12));
        assertFalse(CoPilotSurvival.criticalHunger(12, 17));
        assertTrue(CoPilotSurvival.criticalHunger(7, 18));
        assertTrue(CoPilotSurvival.criticalHunger(20, 6));
    }

    @Test
    void utilityUseDoesNotAuthorizeBlindWorldChangingActions() {
        for (String item : new String[]{"bucket", "milk_bucket", "shield", "spyglass"})
            assertTrue(CoPilotSurvival.safeUtility(item));
        for (String item : new String[]{"water_bucket", "lava_bucket", "flint_and_steel", "ender_pearl", "bow", "tnt", "/stop"})
            assertFalse(CoPilotSurvival.safeUtility(item));
    }
    @Test
    void anExplicitVictimCannotBecomeAnotherNearbyEntity() {
        assertEquals(12, CoPilotSurvival.selectedEntity(false, 12, 8, 3));
        assertEquals(12, CoPilotSurvival.selectedEntity(true, 12, 8, 3));
        assertEquals(8, CoPilotSurvival.selectedEntity(false, -1, 8, 3));
        assertEquals(3, CoPilotSurvival.selectedEntity(true, -1, 8, 3));
        assertEquals(-1, CoPilotSurvival.selectedEntity(false, -1, -1, 3));
    }

    @Test
    void shieldAndSpyglassCannotCompleteFromElapsedTimeAlone() {
        var use = new CoPilotSurvival.HeldUse(20, 3);
        assertEquals("busy", use.observe(21, false));
        assertEquals("busy", use.observe(22, true));
        assertEquals("busy", use.observe(22, true)); // duplicate frame cannot spend another tick
        assertEquals("busy", use.observe(23, true));
        assertEquals("done", use.observe(24, true));
        var gap = new CoPilotSurvival.HeldUse(20, 3);
        assertEquals("busy", gap.observe(21, true));
        assertEquals("blocked_use_interrupted", gap.observe(23, true));
        var released = new CoPilotSurvival.HeldUse(20, 3);
        assertEquals("busy", released.observe(21, true));
        assertEquals("blocked_use_interrupted", released.observe(22, false));
        assertEquals("blocked_use_interrupted", new CoPilotSurvival.HeldUse(20, 16).observe(81, true));
    }
}
