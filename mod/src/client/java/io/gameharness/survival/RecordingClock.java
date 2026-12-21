package io.gameharness.survival;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One rawvideo packet per 1/30 second on the same uptime clock as the runner. */
final class RecordingClock {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private final LongSupplier uptime;
    final long start;
    private long index;

    RecordingClock(LongSupplier uptime) {
        this.uptime = uptime;
        start = uptime.getAsLong();
    }

    long untilNext() {
        long remaining = start + index * SECOND / 30 - uptime.getAsLong();
        // A blocked encoder must not build an unbounded stale preview backlog.
        if (remaining < -2 * SECOND || remaining > SECOND)
            throw new IllegalStateException("Recording clock discontinuity");
        return Math.max(0, remaining);
    }

    void written() {
        index++;
    }
}
