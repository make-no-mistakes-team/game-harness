package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.Arrays;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;

/** A short-lived record of the view from one stance. Long sight lines
 * through a narrow shaft do not establish that a room opens ahead. */
final class Outlook {
    static boolean safeToLook(java.util.List<CombatPlanner.ThreatInfo> threats, boolean incoming) {
        if (incoming) return false;
        for (var t : threats) {
            if (t.occluded() || t.rangedDrawing() || t.dist() <= 24
                    || t.kind().isRanged() && t.dist() <= 32
                    || t.kind() == CombatPlanner.ThreatKind.BLAZE && t.dist() <= BlazeVolley.RANGE) return false;
        }
        return true;
    }

    @FunctionalInterface interface Sample { void ray(float yaw, float pitch); }

    // Cover a long, low silhouette between the ordinary fan's pitch
    // rows. Stagger columns as well as rows so a held gaze fills holes.
    void horizon(BlockPos feet, float yaw, float pitch, Sample sample) {
        if (openHere(feet)) sweep(now, yaw, pitch, sample);
    }

    static void sweep(int now, float yaw, float pitch, Sample sample) {
        if (Math.abs(pitch) >= 43) return;
        int col = now & 3;
        int row = ((now >> 2) + 3 * col) & 3;
        for (int j = 0; j < 4; j++) {
            float elevation = (j * 4 + row - 7.5f) * 1.5f;
            if (Math.abs(elevation - pitch) > 31) continue;
            for (int i = 0; i < 8; i++) {
                float azimuth = yaw + (i * 4 + col - 15.5f) * 2.875f;
                sample.ray(azimuth, elevation);
            }
        }
    }

    private static final String[] COMPASS = {"E", "SE", "S", "SW", "W", "NW", "N", "NE"};
    private final int[] range = new int[24];
    private final int[] seen = new int[24];
    // Keep the stance, not an inferred landing at the far end of a ray.
    private final BlockPos[] viewpoints = new BlockPos[8];
    private final int[] distances = new int[8], sampled = new int[8];
    private BlockPos origin, lastOpening;
    private int now, turned, settled, began, attempts;
    private float baseYaw, aim;
    private boolean turning;

    void reset() {
        origin = lastOpening = null;
        Arrays.fill(viewpoints, null);
        turning = false;
    }

    void begin(BlockPos feet, int tick, float yaw) {
        now = tick;
        if (origin != null && origin.getSquaredDistance(feet) < 16) return;
        Arrays.fill(range, 0);
        Arrays.fill(seen, -1000);
        origin = feet.toImmutable();
        baseYaw = yaw;
        attempts = 0;
        turning = false;
    }

    void ray(float yaw, float pitch, double radius) {
        if (Math.abs(pitch) > 22 || radius <= 0) return;
        int cell = Math.floorMod(Math.round((yaw + 90) / 15), 24);
        int blocks = (int) Math.floor(radius * Math.cos(Math.toRadians(pitch)));
        // A single sliver will be discarded by the sector median below.
        if (seen[cell] != now) range[cell] = 0;
        range[cell] = Math.max(range[cell], blocks);
        seen[cell] = now;
    }

    private int extent(int cell) {
        int i = Math.floorMod(cell, 24);
        return now - seen[i] <= 160 ? range[i] : -1;
    }

    int width(int sector) {
        int c = 3 * sector;
        int a = extent(c - 1), b = extent(c), d = extent(c + 1);
        return Math.max(Math.min(a, b), Math.min(d, Math.max(a, b)));
    }

    double course(double fallback) {
        double best = 0, chosen = fallback;
        for (int i = 0; i < 8; i++) {
            double bearing = Math.PI * i / 4;
            int reach = width(i);
            if (reach < 6) continue;
            double score = Math.min(24, reach) + 4 * Math.cos(bearing - fallback)
                + Math.min(12, Math.max(0, width((i + 1) & 7)))
                + Math.min(12, Math.max(0, width((i + 7) & 7)));
            if (score > best) {
                best = score;
                chosen = bearing;
            }
        }
        return chosen;
    }

    boolean openHere(BlockPos feet) {
        return lastOpening != null && feet.getSquaredDistance(lastOpening) <= 9;
    }

    void finish(BlockPos feet) {
        for (int i = 0; i < 8; i++) {
            int reach = width(i);
            if (reach >= 16) {
                lastOpening = feet.toImmutable();
                if (viewpoints[i] == null || now - sampled[i] > 6000 || reach >= distances[i]) {
                    viewpoints[i] = lastOpening;
                    distances[i] = reach;
                    sampled[i] = now;
                }
            }
        }
    }

    BlockPos returnPoint(BlockPos feet) {
        if (lastOpening == null) return null;
        double d = feet.getSquaredDistance(lastOpening);
        return d > 16 && d <= 48 * 48 ? lastOpening : null;
    }

    JsonObject summary(BlockPos feet) {
        var summary = new JsonObject();
        summary.addProperty("canRetrace", returnPoint(feet) != null);
        var views = new JsonObject();
        for (int i = 0; i < 8; i++) {
            int width = width(i);
            if (width >= 0) views.addProperty(COMPASS[i], width);
        }
        summary.add("sightLines", views);
        var remembered = new JsonObject();
        for (int i = 0; i < viewpoints.length; i++) {
            var pos = viewpoints[i];
            if (pos == null || now - sampled[i] > 6000 || pos.getSquaredDistance(feet) > 160 * 160) continue;
            var view = new JsonObject();
            view.addProperty("x", pos.getX());
            view.addProperty("y", pos.getY());
            view.addProperty("z", pos.getZ());
            view.addProperty("range", distances[i]);
            view.addProperty("ageTicks", now - sampled[i]);
            remembered.add(COMPASS[i], view);
        }
        if (remembered.size() > 0) summary.add("viewpoints", remembered);
        if (lastOpening != null) {
            summary.addProperty("lastOpenX", lastOpening.getX());
            summary.addProperty("lastOpenY", lastOpening.getY());
            summary.addProperty("lastOpenZ", lastOpening.getZ());
            summary.addProperty("blocksFromView", (int) Math.sqrt(lastOpening.getSquaredDistance(feet)));
        }
        return summary;
    }

    /** Inspect missing sectors while safely stationary. A cooking timer or
     * slow reply cannot authorize any walking or a recurring idle animation. */
    Float survey(float yaw, float pitch, boolean free) {
        if (origin == null || !free) {
            turning = false;
            return null;
        }
        if (turning) {
            if (Math.abs(MathHelper.wrapDegrees(yaw - aim)) <= 9 && Math.abs(pitch - 6) <= 8) settled++;
            if (settled < 4 && now - began < 22) return aim;
            turning = false;
            turned = now;
        }
        if (attempts >= 3 || attempts > 0 && now - turned < 6) return null;
        int best = 0, missing = 0;
        double score = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < 8; i++) {
            if (width(i) >= 0) continue;
            missing++;
            float sector = i * 45 - 90;
            float relative = MathHelper.wrapDegrees(sector - baseYaw);
            double merit = -Math.abs(MathHelper.wrapDegrees(sector - yaw));
            if (width((i + 1) & 7) < 0) merit += 35;
            if (width((i + 7) & 7) < 0) merit += 35;
            if (Math.abs(relative) > 150) merit -= 30;
            if (merit > score) {
                score = merit;
                best = i;
            }
        }
        if (missing == 0) return null;
        attempts++;
        began = now;
        settled = 0;
        turning = true;
        aim = baseYaw + MathHelper.clamp(MathHelper.wrapDegrees(best * 45 - 90 - baseYaw), -148, 148);
        return aim;
    }
}
