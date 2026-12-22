package io.gameharness.survival;

import com.google.gson.JsonObject;

/** Evidence only. A change of order, camera, shield or keys never resets
 * either clock. A stalled region can include useful combat or cooking:
 * keep the samples so an observer can distinguish those from a loop. */
final class ContinuityWatch {
    private int life = -1, visit = -1;
    private long idle, region, lastWrite;
    private int previous;
    private boolean empty;

    record Reading(long idleMs, long regionMs, boolean changed, boolean due, int level) {}

    Reading sample(long now, int life, int visit, boolean uncovered, boolean progress, boolean changedArea) {
        boolean reset = life != this.life || visit != this.visit;
        if (reset) {
            this.life = life;
            this.visit = visit;
            idle = region = lastWrite = now;
            empty = false;
            previous = 0;
        }
        boolean changed = uncovered != empty;
        if (changed || !uncovered || progress) idle = now;
        if (changedArea) region = now;
        empty = uncovered;
        long age = now - idle;
        int level = age > 10_000_000_000L ? 10 : age >= 3_000_000_000L ? 3 : age >= 1_000_000_000L ? 1 : 0;
        boolean due = reset || changed || level != previous || now - lastWrite >= 500_000_000L;
        previous = level;
        if (due) lastWrite = now;
        return new Reading(age / 1_000_000, (now - region) / 1_000_000, changed, due, level);
    }

    private String previousState = "";

    JsonObject inspect(long now, int life, int visit, WorkEffort work, boolean safety, String status,
                       boolean mining, boolean gui, boolean smelting, boolean pendingLanding) {
        boolean uncovered = !safety && !mining && !gui && !smelting && !pendingLanding && "idle".equals(work.owner());
        var reading = sample(now, life, visit, uncovered, work.bodyAdvanced(), work.regionAdvanced());
        var state = work.owner() + "/" + work.workId() + "/" + status;
        if (!reading.due && state.equals(previousState)) return null;
        previousState = state;
        var out = work.snapshot();
        out.addProperty("monoNs", Long.toString(now));
        out.addProperty("life", life);
        out.addProperty("visit", visit);
        out.addProperty("status", status);
        out.addProperty("safety", safety);
        out.addProperty("mining", mining);
        out.addProperty("gui", gui);
        out.addProperty("smeltWait", smelting);
        out.addProperty("landing", pendingLanding);
        out.addProperty("uncovered", uncovered);
        out.addProperty("uncoveredMs", reading.idleMs);
        out.addProperty("sameRegionMs", reading.regionMs);
        out.addProperty("alertSeconds", reading.level);
        return out;
    }
}
