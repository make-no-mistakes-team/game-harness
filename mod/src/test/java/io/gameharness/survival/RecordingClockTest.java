package io.gameharness.survival;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RecordingClockTest {
    @Test
    void ordinaryLateSamplesKeepTheOriginalThirtyFpsGrid() {
        AtomicLong uptime = new AtomicLong();
        var clock = new RecordingClock(uptime::get);
        var ready = new ArrayDeque<FrameWriter.Sample>();
        var free = new ArrayDeque<ByteBuffer>();
        var a = new FrameWriter.Sample(0, ByteBuffer.wrap(new byte[]{1}));
        var b = new FrameWriter.Sample(100_000_000L, ByteBuffer.wrap(new byte[]{2}));
        var current = FrameWriter.select(clock.slot(), a, ready, free);
        assertSame(a, current);
        clock.written();
        uptime.set(101_000_000L);
        ready.add(b);
        for (var expected : new FrameWriter.Sample[]{a, a, b}) {
            assertEquals(0, clock.untilNext());
            current = FrameWriter.select(clock.slot(), current, ready, free);
            assertSame(expected, current);
            clock.written();
        }
        assertSame(a.pixels(), free.remove());
        assertTrue(ready.isEmpty());
        assertEquals(32_333_333L, clock.untilNext());
        uptime.set(5_000_000_000L);
        assertThrows(IllegalStateException.class, clock::untilNext);
    }

    @Test
    void sleepAndBackwardWallClockCorrectionDoNotCreateVideoDebt() {
        class Host {
            long wall, asleep, correction;
            long uptime() { return wall - asleep - correction; }
        }
        var host = new Host();
        var clock = new RecordingClock(host::uptime);
        clock.written();
        host.wall += 10_000_000L;
        long remaining = clock.untilNext();
        host.wall += 600_000_000_000L;
        host.asleep += 600_000_000_000L;
        assertEquals(remaining, clock.untilNext());
        host.wall -= 90_000_000_000L;
        host.correction -= 90_000_000_000L;
        assertEquals(remaining, clock.untilNext());
        host.wall += remaining;
        assertEquals(0, clock.untilNext());
        clock.written();
        assertEquals(33_333_333L, clock.untilNext());
    }
}
