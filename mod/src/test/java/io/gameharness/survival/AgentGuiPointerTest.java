package io.gameharness.survival;

import java.util.Arrays;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class AgentGuiPointerTest {
    @Test
    void briskLinkedContactsUseBothSidesOfTheInteriorAtDifferentFrameRates() {
        for (int hz : new int[]{30, 60, 120}) {
            var pointer = new AgentGuiPointer(new SplittableRandom(782));
            int[] elapsed = new int[900];
            double[] offsets = new double[elapsed.length];
            int moving = 0;
            for (int i = 0; i < elapsed.length; i++) {
                double dx = 18 * (i % 9 - 4), dy = 18 * (i / 9 % 5 - 2);
                if (dx == 0 && dy == 0) dx = 18;
                int next = i / 45 % 3 - 1;
                pointer.plan(0, -dx, -dy, -8, -8, 16, 16, 2, 2, false,
                    pointer.vx * .35, pointer.vy * .35, dx * next, dy * next);
                long time = 0;
                while (!pointer.ready() && time < 800_000_000L) {
                    time += 1_000_000_000L / hz;
                    pointer.advance(time);
                    pointer.observe(time, pointer.x, pointer.y);
                }
                assertTrue(pointer.ready());
                assertTrue(Math.max(Math.abs(pointer.x), Math.abs(pointer.y)) <= 6);
                if (!pointer.settled) moving++;
                elapsed[i] = (int) (time / 1_000_000);
                offsets[i] = (dx * pointer.x + dy * pointer.y) / Math.hypot(dx, dy);
            }
            Arrays.sort(elapsed);
            Arrays.sort(offsets);
            assertTrue(moving > elapsed.length / 2, "Most links can continue through contact");
            assertTrue(elapsed[elapsed.length / 2] < 180, "Avoid waiting for a full stop");
            assertTrue(offsets[offsets.length / 4] < -.25);
            assertTrue(offsets[offsets.length * 3 / 4] > .25);
            assertTrue(Math.abs(offsets[offsets.length / 2]) < 1.5);
        }
    }

    @Test
    void repeatedTapsNeedNoMotionAndAResizedSlotNeedsANewApproach() {
        var pointer = new AgentGuiPointer(new SplittableRandom(3));
        pointer.plan(0, 3, 10, 0, 0, 16, 16, 2, 2, false, 0, 0, 8, 8);
        assertTrue(pointer.ready());
        assertEquals(3, pointer.x);
        assertEquals(10, pointer.y);
        assertFalse(pointer.matches(0, 0, 16, 16, 3, 3));
        pointer.reset();
        assertFalse(pointer.ready());
        pointer.plan(0, 3, 10, 36, 0, 16, 16, 3, 3, true, 0, 0, 8, 8);
        assertFalse(pointer.ready());
        pointer.advance(500_000_000);
        assertTrue(pointer.ready());
        assertTrue(pointer.inside(pointer.x, pointer.y));
    }
}
