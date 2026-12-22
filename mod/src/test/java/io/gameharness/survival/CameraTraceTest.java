package io.gameharness.survival;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class CameraTraceTest {
    @TempDir Path directory;

    @Test
    void framesUseRealIntervalsAndSeparateUnclaimedGazeFromAStillActiveTarget() throws IOException {
        long start = 1_234_567_890_000L;
        try (var trace = new CameraTrace(directory, System.currentTimeMillis())) {
            trace.sample(start, 15, null, false, 179, 80, 179, 80, 0, 0);
            trace.sample(start + 16_666_667, 15, Motor.LookMode.COMBAT, false,
                179, 80, -178.5f, 90, 180, 15);
            trace.sample(start + 100_000_000, 17, Motor.LookMode.FINE, false,
                -178.5f, 90, -178.5f, 90, .02, -.03);
            trace.gap();
            trace.sample(start + 3_100_000_000L, 77, Motor.LookMode.NORMAL, true,
                42, -4, 41, -4, -182, 0);
            trace.sample(start + 3_104_000_000L, 77, Motor.LookMode.SCAN, false,
                41, -4, -139, -4, -180, 0);
        }
        var file = directory.resolve("camera-frames.csv");
        var rows = Files.readAllLines(file);
        assertEquals(7, rows.size());
        assertTrue(rows.getFirst().startsWith("monoNs,wallMs,tick,dtUs,gap,dropped,mode"));
        assertTrue(rows.get(1).startsWith(start + ","));
        assertTrue(rows.get(1).endsWith(",15,0,1,0,IDLE,179000,80000,0,0,0,0"));
        assertTrue(rows.get(2).endsWith(",15,16666,0,0,COMBAT,-178500,90000,2500,10000,180000,15000"));
        assertTrue(rows.get(3).endsWith(",17,83333,0,0,FINE,-178500,90000,0,0,20,-30"));
        assertTrue(rows.get(4).endsWith(",77,3000000,1,0,TRAVEL,41000,-4000,-1000,0,-182000,0"));
        assertTrue(rows.get(5).endsWith(",77,4000,0,0,SCAN,-139000,-4000,-180000,0,-180000,0"));
        assertEquals("#end,0", rows.getLast());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    void budgetFitsNinetyMinutesAtTheManagedFrameRateAndOnlyEndsOnWholeRows() throws IOException {
        var file = directory.resolve("camera-frames.csv");
        int budget = 1024;
        try (var trace = new CameraTrace(directory, System.currentTimeMillis() - 5_400_000, budget)) {
            for (int i = 0; i < 80; ++i) {
                trace.sample(9_000_000_000_000_000L + i * 16_666_667L, 108_000, Motor.LookMode.COMBAT,
                    false, -1000, 90, -1040, -90, -185, -180);
            }
        }
        var rows = Files.readAllLines(file);
        assertTrue(Files.size(file) <= budget);
        assertEquals("#limit", rows.getLast());
        assertTrue(rows.size() > 3);
        assertTrue((rows.get(2).length() + 1L) * 90 * 60 * 60 + 256 < CameraTrace.MAX_BYTES);
        for (String line : rows.subList(1, rows.size() - 1)) assertEquals(13, line.split(",").length);
    }

    @Test
    void unavailableOutputLeavesAnExistingAttemptUntouched() throws IOException {
        var file = directory.resolve("camera-frames.csv");
        Files.writeString(file, "previous attempt");
        try (var trace = new CameraTrace(directory, System.currentTimeMillis())) {
            trace.sample(0, 0, null, false, 0, 0, 0, 0, 0, 0);
        }
        assertEquals("previous attempt", Files.readString(file));
    }
}
