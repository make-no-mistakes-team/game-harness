package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class HuntPursuitTest {
    @Test
    void shortOcclusionRetainsThePigInsteadOfAlternatingWithAChickenOrLeaving() {
        HuntPursuit hunt = new HuntPursuit();
        Vec3d pig = new Vec3d(4, 70, 5);
        hunt.sight(3, pig, 100, true);
        assertTrue(hunt.committed(111));
        assertEquals(pig, hunt.lastSeen());
        assertFalse(hunt.accepts(4, 111));
        assertTrue(hunt.accepts(3, 111));
        hunt.sight(3, pig, 114, true);
        assertTrue(hunt.committed(120));
        assertFalse(hunt.committed(150));
    }

    @Test
    void timeoutRetiresOnlyThatQuarryAndNewSightDoesNotRestartTheClock() {
        HuntPursuit hunt = new HuntPursuit();
        for (int t = 0; t < 110; t++) hunt.sight(5, Vec3d.ZERO, t, true);
        assertFalse(hunt.committed(130));
        hunt.retire(130);
        assertFalse(hunt.accepts(5, 135));
        assertTrue(hunt.accepts(6, 135));
        assertTrue(hunt.accepts(5, 400));
    }

    @Test
    void carryingOnlyTwoPorkchopsDoesNotEndForagingButCookingBeatsExcessHunting() {
        assertTrue(HuntPursuit.needsFood(0, 6, 15, 20, false));
        assertFalse(HuntPursuit.needsFood(6, 0, 20, 20, false));
        assertTrue(HuntPursuit.needsFood(1, 2, 15, 20, false));
        assertFalse(HuntPursuit.needsFood(0, 6, 10, 20, false));
        assertFalse(HuntPursuit.needsFood(0, 10, 10, 20, false));
        assertFalse(HuntPursuit.needsFood(0, 3, 15, 14, false));
        assertFalse(HuntPursuit.needsFood(0, 2, 15, 14, true));
        assertTrue(HuntPursuit.needsFood(0, 0, 15, 14, true));
        assertTrue(HuntPursuit.score(7, 1, true) < HuntPursuit.score(6, 1, false));
        assertTrue(HuntPursuit.score(6, 1, false) < HuntPursuit.score(7, 5, true));
    }
}
