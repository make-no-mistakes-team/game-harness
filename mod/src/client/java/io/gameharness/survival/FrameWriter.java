package io.gameharness.survival;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/** Receives the recorder's already-open FIFO and clock file from the supervisor. */
final class FrameWriter {
    record Sample(long sampledNs, ByteBuffer pixels) {}

    static Sample select(long slot, Sample current, Queue<Sample> ready, Queue<ByteBuffer> free) {
        // Only this thread consumes ready. Leave a future sample queued while
        // filling overdue slots with the image that actually existed then.
        Sample next = ready.peek();
        if (next == null || next.sampledNs() > slot) return current;
        ready.remove();
        free.add(current.pixels().clear());
        return next;
    }

    static void stream(BlockingQueue<Sample> ready, Queue<ByteBuffer> free) throws IOException, InterruptedException {
        // On Darwin /dev/fd duplicates an inherited handle. Never reopen the
        // temporary directory by name or truncate a replacement during startup.
        try (FileChannel output = FileChannel.open(Path.of("/dev/fd/3"), StandardOpenOption.WRITE);
             FileChannel marker = FileChannel.open(Path.of("/dev/fd/4"), StandardOpenOption.WRITE)) {
            Sample current = ready.take();
            RecordingClock clock = new RecordingClock(System::nanoTime);
            ByteBuffer start = StandardCharsets.US_ASCII.encode(Long.toString(clock.start));
            while (start.hasRemaining()) marker.write(start);
            while (true) {
                long delay;
                while ((delay = clock.untilNext()) > 0) TimeUnit.NANOSECONDS.sleep(delay);
                current = select(clock.slot(), current, ready, free);
                ByteBuffer pixels = current.pixels().rewind();
                while (pixels.hasRemaining()) output.write(pixels);
                clock.written();
            }
        }
    }
}
