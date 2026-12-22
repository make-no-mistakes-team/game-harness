package io.gameharness.survival;

import java.util.Arrays;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class AgentGuiPointerTest {
    @Test void aLongExchangeCanMoveDuringConfirmationWithoutMovingTheClickDeadline() {
        for (int[] cadence : new int[][]{{50}, {16}, {7}, {50, 3, 28, 5, 50, 5, 35, 22, 44, 5}}) {
            var linked = new AgentGuiPointer(new SplittableRandom(33));
            var isolated = new AgentGuiPointer(new SplittableRandom(33));
            linked.plan(0, 7, 8, 126, 54, 16, 16, 2, 2, false, 0, 0, 8, 8);
            long start = 132_000_000;
            linked.prepareSwap(start);
            long now = 0;
            int frame = 0;
            boolean moving = false;
            while (!linked.ready() && now < 700_000_000) {
                long last = now;
                now += cadence[frame++ % cadence.length] * 1_000_000L;
                if (now >= start && last < start)
                    isolated.plan(now, 7, 8, 126, 54, 16, 16, 2, 2, false, 0, 0, 8, 8);
                linked.advance(now, 320, 240);
                isolated.advance(now, 320, 240);
                if (now < start && linked.x > 10) moving = true;
                assertEquals(isolated.ready(), linked.ready());
            }
            assertTrue(moving);
            assertTrue(linked.ready());
            assertTrue(linked.inside(linked.x, linked.y));
        }
    }

    @Test void aPreparedExchangeCanBeInterruptedEvenIfItNeededNoMotion() {
        var pointer = new AgentGuiPointer(new SplittableRandom(11));
        pointer.plan(0, 8, 8, 0, 0, 16, 16, 2, 2, false, 0, 0, 8, 8);
        pointer.prepareSwap(120_000_000);
        pointer.advance(100_000_000);
        assertFalse(pointer.ready());
        pointer.advance(120_000_000);
        assertTrue(pointer.ready());
        pointer.plan(130_000_000, 8, 8, 126, 54, 16, 16, 2, 2, false, 0, 0, 8, 8);
        pointer.prepareSwap(250_000_000);
        pointer.advance(180_000_000);
        pointer.interrupt();
        double at = pointer.x;
        pointer.advance(800_000_000);
        assertEquals(at, pointer.x);
        assertFalse(pointer.ready());
    }

    @Test void anOpeningArcCannotLeaveTheWindowOrChangeItsLanding() {
        for (int seed = 0; seed < 100; seed++) {
            var pointer = new AgentGuiPointer(new SplittableRandom(seed));
            pointer.planTransfer(0, 160, 119, 72, 17, 2, 2, 220, 220, AgentGuiPointer.Reach.OPEN);
            for (long now = 12_000_000; !pointer.ready() && now < 800_000_000; now += 12_000_000) {
                pointer.advance(now, 320, 240);
                assertTrue(pointer.x >= 0 && pointer.x < 320 && pointer.y >= 0 && pointer.y < 240);
            }
            assertTrue(pointer.ready());
            assertEquals(pointer.landingX, pointer.x);
            assertEquals(pointer.landingY, pointer.y);
        }
    }

    @Test void aHitchCannotTeleportAQuickSwapOrAuthorizeItsClick() {
        for (var reach : AgentGuiPointer.Reach.values()) {
            var pointer = new AgentGuiPointer(new SplittableRandom(81));
            pointer.planTransfer(0, 0, 0, 142, 48, 2, 2, 8, 8, reach);
            long now = 650_000_000;
            pointer.advance(now);
            assertFalse(pointer.ready());
            assertTrue(pointer.x < 70);
            for (int i = 0; !pointer.ready() && i < 40; i++)
                pointer.advance(now += i % 2 == 0 ? 50_000_000 : 3_000_000);
            assertTrue(pointer.ready());
            assertTrue(pointer.inside(pointer.x, pointer.y));
        }
    }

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
    void ordinaryTransfersApproachQuicklyThenCorrectAndConfirmInsideTheSlot() {
        for (int hz : new int[]{30, 60, 120}) {
            var pointer = new AgentGuiPointer(new SplittableRandom(782));
            int[] duration = new int[320], inSlot = new int[duration.length], nearby = new int[duration.length];
            double[] radius = new double[duration.length];
            int reversals = 0;
            long frame = 1_000_000_000L / hz;
            for (int i = 0; i < duration.length; i++) {
                pointer.planTransfer(0, -108, 0, -8, -8, 2, 2, i % 2 == 0 ? 18 : -18, 0);
                long time = 0, lastOutside = 0;
                double furthest = pointer.x;
                boolean corrected = false;
                while (!pointer.ready() && time < 800_000_000L) {
                    pointer.advance(time += frame);
                    pointer.observe(time, pointer.x, pointer.y);
                    if (Math.max(Math.abs(pointer.x), Math.abs(pointer.y)) > 8) lastOutside = time;
                    if (pointer.x < furthest - 1) corrected = true;
                    furthest = Math.max(furthest, pointer.x);
                }
                assertTrue(pointer.ready() && pointer.inside(pointer.x, pointer.y));
                assertTrue(pointer.settled, "A pass through a slot is not the final press");
                if (corrected) reversals++;
                duration[i] = (int) (time / 1_000_000L);
                inSlot[i] = (int) ((time - lastOutside - frame) / 1_000_000L);
                radius[i] = Math.hypot(pointer.x, pointer.y);

                pointer.planTransfer(0, 0, 18, -8, -8, 2, 2, 0, 0);
                time = 0;
                while (!pointer.ready() && time < 800_000_000L) pointer.advance(time += frame);
                assertTrue(pointer.ready());
                nearby[i] = (int) (time / 1_000_000L);
            }
            Arrays.sort(duration);
            Arrays.sort(inSlot);
            Arrays.sort(radius);
            Arrays.sort(nearby);
            int mid = duration.length / 2;
            assertTrue(radius[mid] > 3 && radius[mid] < 5.5, "Use the slot interior beyond its center");
            assertTrue(reversals > duration.length / 4 && reversals < duration.length * .85);
            assertTrue(inSlot[mid] > 85 && inSlot[mid] < 275, "Allow time to confirm a landing");
            assertTrue(duration[mid] > 360 && duration[mid] < 610);
            assertTrue(nearby[mid] + 120 < duration[mid], "An adjacent cell should need less time");
        }
    }

    @Test
    void interruptedConfirmationCannotMoveOrCommitAndAnInPlaceTapDoesNotWander() {
        var pointer = new AgentGuiPointer(new SplittableRandom(23));
        pointer.planTransfer(0, 8, 8, 54, 18, 2, 2, 62, 26);
        long now = 0;
        while (!pointer.settled && now < 800_000_000L) pointer.advance(now += 5_000_000L);
        assertTrue(pointer.settled);
        assertFalse(pointer.ready());
        double x = pointer.x, y = pointer.y;
        pointer.interrupt();
        pointer.advance(now + 2_000_000_000L);
        assertFalse(pointer.ready());
        assertFalse(pointer.matches(54, 18, 16, 16, 2, 2));
        assertEquals(x, pointer.x);
        assertEquals(y, pointer.y);
        pointer.planTransfer(now, x, y, 54, 18, 2, 2, 8, 8);
        assertTrue(pointer.ready());
        assertEquals(x, pointer.x);
        assertEquals(y, pointer.y);
        assertFalse(pointer.matches(54, 18, 16, 16, 3, 3));
    }

    @Test
    void aRenderHitchCannotSpendAnUnseenSlotPress() {
        var pointer = new AgentGuiPointer(new SplittableRandom(207));
        pointer.planTransfer(0, 0, 0, 100, -8, 2, 2, 126, 0);
        pointer.advance(900_000_000L);
        assertFalse(pointer.ready());
        assertFalse(pointer.inside(pointer.x, pointer.y));
        double x = pointer.x, y = pointer.y;
        pointer.interrupt();
        pointer.advance(2_000_000_000L);
        assertFalse(pointer.ready());
        assertEquals(x, pointer.x);
        assertEquals(y, pointer.y);
    }

    @Test
    void resamplingAReachPreservesItsCorrectionsAndContact() {
        for (var reach : AgentGuiPointer.Reach.values()) {
            var slow = new AgentGuiPointer(new SplittableRandom(15));
            var fast = new AgentGuiPointer(new SplittableRandom(15));
            for (var pointer : new AgentGuiPointer[]{slow, fast}) {
                pointer.planTransfer(0, 14, 53, 108, 72, 1.5, 1.5, 116, 62, reach);
            }
            for (long time = 32_000_000L; !slow.ready() && time < 800_000_000L; time += 32_000_000L) {
                slow.advance(time);
                fast.advance(time - 16_000_000L);
                fast.advance(time);
                assertEquals(slow.x, fast.x, 1e-8);
                assertEquals(slow.y, fast.y, 1e-8);
                assertEquals(slow.ready(), fast.ready());
            }
            assertTrue(slow.ready());
            assertTrue(slow.inside(slow.x, slow.y));
        }
    }

    @Test
    void anOpeningReachAndAQueuedQuickMoveUseDifferentTimingForTheSameSlot() {
        int open = medianPress(AgentGuiPointer.Reach.OPEN);
        int normal = medianPress(AgentGuiPointer.Reach.NORMAL);
        int quickMove = medianPress(AgentGuiPointer.Reach.QUICK_MOVE);
        assertTrue(open > normal + 90);
        assertTrue(normal > quickMove + 25);
    }

    private static int medianPress(AgentGuiPointer.Reach reach) {
        var pointer = new AgentGuiPointer(new SplittableRandom(93));
        int[] elapsed = new int[160];
        for (int i = 0; i < elapsed.length; i++) {
            pointer.planTransfer(0, 0, 8, 46, 0, 2, 2, 36, 8, reach);
            int ms = 0;
            while (!pointer.ready() && ms < 800) pointer.advance((ms += 10) * 1_000_000L);
            assertTrue(pointer.ready() && pointer.inside(pointer.x, pointer.y));
            elapsed[i] = ms;
        }
        Arrays.sort(elapsed);
        return elapsed[elapsed.length / 2];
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
        assertFalse(pointer.ready());
        for (long t = 520_000_000; !pointer.ready() && t <= 720_000_000; t += 20_000_000)
            pointer.advance(t);
        assertTrue(pointer.ready());
        assertTrue(pointer.inside(pointer.x, pointer.y));
    }
}
