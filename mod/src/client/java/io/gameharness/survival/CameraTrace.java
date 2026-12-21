package io.gameharness.survival;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

/**
 * Agent-only world frames. monoNs uses the native pause timeline's clock,
 * wallMs uses the behavior trace's origin. Md columns are millidegrees.
 * Errors precede the steering step. Headings and deltas reflect vanilla's
 * actual response, including pitch clamps. Never difference across a gap.
 */
final class CameraTrace implements AutoCloseable {
    static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final String HEADER = "monoNs,wallMs,tick,dtUs,gap,dropped,mode,yawMd,pitchMd,dYawMd,dPitchMd,errorYawMd,errorPitchMd\n";
    private static final String LIMIT = "#limit\n";

    // One client producer and one private writer. Publish a slot only after
    // filling it and recycle it only after the writer has finished reading.
    private final Frame[] frames = new Frame[512];
    private final long startWallMs;
    private final Thread writer;
    private volatile long published, consumed;
    private volatile boolean closed;
    private boolean gap = true;
    private long previousNs;
    private int dropped;

    CameraTrace(Path directory, long startWallMs) {
        this(directory, startWallMs, MAX_BYTES);
    }

    CameraTrace(Path directory, long startWallMs, int budget) {
        this.startWallMs = startWallMs;
        for (int i = 0; i < frames.length; ++i) frames[i] = new Frame();
        writer = Thread.ofPlatform().name("camera-trace").daemon().start(
            () -> write(directory.resolve("camera-frames.csv"), budget));
    }

    void gap() {
        gap = true;
    }

    void sample(long now, int tick, Motor.LookMode mode, boolean travel, float fromYaw, float fromPitch,
                float yaw, float pitch, double yawError, double pitchError) {
        if (closed) return;
        long index = published;
        if (index - consumed == frames.length) {
            dropped++;
            gap = true;
            return;
        }
        Frame f = frames[(int) (index % frames.length)];
        f.ns = now;
        f.wallMs = System.currentTimeMillis() - startWallMs;
        f.tick = tick;
        f.dtUs = index == 0 ? 0 : (now - previousNs) / 1000;
        f.gap = gap;
        f.dropped = dropped;
        f.mode = mode == null ? "IDLE" : travel ? "TRAVEL" : mode.name();
        f.yaw = yaw;
        f.pitch = pitch;
        f.dy = yaw - fromYaw;
        f.dp = pitch - fromPitch;
        f.yawError = yawError;
        f.pitchError = pitchError;
        previousNs = now;
        gap = false;
        dropped = 0;
        published = index + 1;
    }

    private static final class Frame {
        long ns, wallMs, dtUs;
        int tick, dropped;
        boolean gap;
        String mode;
        float yaw, pitch, dy, dp;
        double yawError, pitchError;

        void format(StringBuilder line) {
            line.setLength(0);
            line.append(ns).append(',').append(wallMs).append(',').append(tick).append(',').append(dtUs)
                .append(',').append(gap ? 1 : 0).append(',').append(dropped).append(',').append(mode)
                .append(',').append(Math.round(yaw * 1000d)).append(',').append(Math.round(pitch * 1000d))
                .append(',').append(Math.round(wrap(dy) * 1000d)).append(',').append(Math.round(dp * 1000d))
                .append(',').append(Math.round(yawError * 1000)).append(',').append(Math.round(pitchError * 1000))
                .append('\n');
        }

        // Preserve the sign of a true half-turn. The controller's chosen
        // error above can intentionally exceed 180 and must not be wrapped.
        private static float wrap(float delta) {
            delta %= 360;
            return delta > 180 ? delta - 360 : delta < -180 ? delta + 360 : delta;
        }
    }

    private void write(Path file, int budget) {
        try (var channel = FileChannel.open(file, Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
             var out = new BufferedWriter(Channels.newWriter(channel, StandardCharsets.US_ASCII))) {
            var line = new StringBuilder(256);
            char[] chars = new char[256];
            out.write(HEADER);
            int bytes = HEADER.length();
            for (;;) {
                boolean done = closed;
                long end = published;
                while (consumed < end) {
                    frames[(int) (consumed % frames.length)].format(line);
                    // Reserve space for the terminal marker, including any
                    // dropped tail. Missing markers mean interrupted evidence.
                    if (bytes + line.length() + 24 > budget) {
                        out.write(LIMIT);
                        return;
                    }
                    line.getChars(0, line.length(), chars, 0);
                    out.write(chars, 0, line.length());
                    bytes += line.length();
                    ++consumed;
                }
                if (done) {
                    out.write("#end," + dropped + "\n");
                    return;
                }
                out.flush();
                LockSupport.parkNanos(250_000_000L);
            }
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            // Optional evidence must not stall or stop the player.
        } finally {
            closed = true;
        }
    }

    @Override public void close() {
        closed = true;
        LockSupport.unpark(writer);
        try {
            writer.join(500);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
