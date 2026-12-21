package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.math.Vec3d;

/** Rotate between witnessed tower leads when a ground survey yields no crystal. */
final class TowerSurvey {
    private record Tried(Vec3d point, int until) {}
    private final List<Tried> tried = new ArrayList<>();
    private Vec3d selected;
    private int nearTicks, travelTicks, lastTick = -1;

    static boolean uncleared(Vec3d point, Iterable<Vec3d> cleared) {
        for (Vec3d crystal : cleared) if (ArenaSearch.horizontal(point, crystal) < 7) return false;
        return true;
    }

    Vec3d choose(Vec3d here, List<TowerSight.Face> landmarks, List<Vec3d> cleared, int tick) {
        if (tick < lastTick) { tried.clear(); selected = null; }
        tried.removeIf(t -> tick >= t.until);
        if (selected != null && landmarks.stream().noneMatch(face -> ArenaSearch.horizontal(selected, Vec3d.ofCenter(face.pos())) < 10))
            selected = null;
        if (selected != null && !uncleared(selected, cleared)) selected = null;
        if (selected != null) {
            // Count only time actually spent searching. A successful climb owns its own time.
            if (tick - lastTick <= 2) {
                travelTicks++;
                if (ArenaSearch.horizontal(here, selected) < 26) nearTicks++;
            }
            if (nearTicks >= 180 || travelTicks >= 600) {
                tried.add(new Tried(selected, tick + 1200));
                if (tried.size() > 24) tried.removeFirst();
                selected = null;
            }
        }
        lastTick = tick;
        if (selected != null) return selected;
        double best = Double.NEGATIVE_INFINITY;
        for (var face : landmarks) {
            Vec3d point = Vec3d.ofCenter(face.pos());
            if (!uncleared(point, cleared) || tried.stream().anyMatch(t -> ArenaSearch.horizontal(t.point, point) < 10)) continue;
            double height = Math.max(0, point.y - here.y);
            // A high witnessed surface is useful even when its unseen top is out of shooting range.
            double value = .4 * Math.min(height, 48) - .25 * ArenaSearch.horizontal(here, point);
            if (value > best) { best = value; selected = point; }
        }
        nearTicks = travelTicks = 0;
        return selected;
    }
}
