package io.gameharness.survival;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RecordingClockTest {
    @Test
    void ordinaryLateSamplesKeepTheOriginalThirtyFpsGrid() {
        AtomicLong uptime = new AtomicLong();
        var clock = new RecordingClock(uptime::get);
        clock.written();
        uptime.set(101_000_000L);
        for (int i = 0; i < 3; i++) {
            assertEquals(0, clock.untilNext());
            clock.written();
        }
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
