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

    long slot() {
        return start + index * SECOND / 30;
    }

    long untilNext() {
        long remaining = slot() - uptime.getAsLong();
        // The supervisor also checks FFmpeg progress while a write is blocked.
        if (remaining < -2 * SECOND || remaining > SECOND)
            throw new IllegalStateException("Recording clock discontinuity");
        return Math.max(0, remaining);
    }

    void written() {
        index++;
    }
}
