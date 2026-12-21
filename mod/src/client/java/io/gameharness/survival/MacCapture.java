package io.gameharness.survival;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.lwjgl.opengl.GL11;

/** Only the dedicated macOS client exports frames. Never read a desktop surface. */
public final class MacCapture {
    public static final int WIDTH = 1280, HEIGHT = 720;
    private static final String PIPE = System.getProperty("gh.agent.framePipe");
    private static final long PERIOD_NS = 1_000_000_000L / 30;
    private static MacCapture active;

    private final ArrayBlockingQueue<ByteBuffer> free = new ArrayBlockingQueue<>(2);
    private final ArrayBlockingQueue<ByteBuffer> ready = new ArrayBlockingQueue<>(2);
    private long next;
    private volatile boolean failed;

    private MacCapture() {
        for (int i = 0; i < 2; i++) free.add(ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4));
        Thread.ofPlatform().daemon().name("GameHarness frame writer").start(this::write);
    }

    public static boolean enabled() {
        return PIPE != null;
    }

    private void write() {
        Path pipe = Path.of(PIPE);
        try (FileChannel output = FileChannel.open(pipe, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer frame = ready.take();
            RecordingClock clock = new RecordingClock(System::nanoTime);
            Files.writeString(pipe.resolveSibling("start"), Long.toString(clock.start),
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            while (true) {
                long delay;
                while ((delay = clock.untilNext()) > 0) TimeUnit.NANOSECONDS.sleep(delay);
                // Reuse the last frame for a missed sample. Wall time, including
                // laptop sleep, never controls how many packets are written.
                ByteBuffer newer = ready.poll();
                if (newer != null) {
                    free.add(frame.clear());
                    frame = newer;
                }
                frame.rewind();
                while (frame.hasRemaining()) output.write(frame);
                clock.written();
            }
        } catch (IOException | InterruptedException | IllegalStateException ex) {
            failed = true;
        }
    }

    public static void capture(int texture, int width, int height) {
        if (!enabled()) return;
        if (active == null) active = new MacCapture();
        active.sample(texture, width, height);
    }

    private void sample(int texture, int width, int height) {
        if (failed || width != WIDTH || height != HEIGHT)
            throw new IllegalStateException("Minecraft frame capture unavailable");
        long now = System.nanoTime();
        if (now < next) return;
        next = Math.max(next + PERIOD_NS, now + PERIOD_NS / 2);
        // Never block the render thread on the encoder.
        ByteBuffer frame = free.poll();
        if (frame == null) return;
        int previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        try {
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, frame);
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, previous);
        }
        ready.add(frame);
    }
}
