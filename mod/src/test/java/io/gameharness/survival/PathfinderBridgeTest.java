package io.gameharness.survival;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathfinderBridgeTest {
    @Test
    void doesNotBridgeOverOneOrTwoBlockDryDrops() {
        assertFalse(Pathfinder.shouldBridgeOverDrop(false, true, false, false),
            "Should step down onto dry solid ground 1 block below instead of bridging");
        assertFalse(Pathfinder.shouldBridgeOverDrop(false, false, true, true),
            "Should step down onto dry solid ground 2 blocks below instead of bridging");
    }

    @Test
    void bridgesOverWaterDeepDropsAndUnknownAbyss() {
        assertTrue(Pathfinder.shouldBridgeOverDrop(true, true, false, false),
            "Should allow bridging over water/fluid even if shallow");
        assertTrue(Pathfinder.shouldBridgeOverDrop(false, false, true, false),
            "Should allow bridging over >=3-block dry drops");
        assertTrue(Pathfinder.shouldBridgeOverDrop(false, false, false, false),
            "Should allow bridging over unobserved or hazard drops");
    }
}
