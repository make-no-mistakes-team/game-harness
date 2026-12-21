package io.gameharness.survival;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;

/** Gate initialization so the test can displace the directory after JVM launch. */
public final class FrameWriterProbe {
    public static void main(String[] args) throws Exception {
        System.out.println("ready");
        if (System.in.read() < 0) return;
        var ready = new ArrayBlockingQueue<FrameWriter.Sample>(2);
        ready.add(new FrameWriter.Sample(System.nanoTime(), ByteBuffer.allocateDirect(1280 * 720 * 4)));
        Thread.ofPlatform().daemon().start(() -> {
            try {
                FrameWriter.stream(ready, new ArrayBlockingQueue<>(2));
            } catch (Exception failure) {
                System.exit(2);
            }
        });
        System.in.read();
    }
}
