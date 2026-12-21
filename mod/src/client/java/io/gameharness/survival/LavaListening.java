package io.gameharness.survival;

import io.gameharness.survival.LavaSearch.Sound;
import io.gameharness.survival.LavaSearch.Trial;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.math.BlockPos;

/** Compare possible directions of travel using the existing coarse listener samples.
 * No unique emitter, floor, altitude or hidden fluid cell is assumed. */
final class LavaListening {
    private LavaListening() {}

    static List<Sound> samples(Perception sight, BlockPos feet, int tick, Sound extra) {
        var samples = new ArrayList<>(sight.recentLavaSounds(feet, tick));
        if (extra != null && extra.nearby(feet, tick) != null && samples.stream().noneMatch(extra::sameSector))
            samples.addFirst(extra);
        samples.removeIf(s -> s.explainedBy(sight));
        return samples;
    }

    static Double bearing(Perception sight, BlockPos feet, int tick, List<Trial> history) {
        var samples = samples(sight, feet, tick, null);
        Sound best = null;
        int most = -1;
        for (var sound : samples) {
            if (sound.alongBearing(feet) >= sound.reach() || spent(sound, history)) continue;
            var angle = sound.cue().bearingRad();
            var view = sound.heardAt().add((int) Math.round(sound.reach() * Math.cos(angle)), 0,
                (int) Math.round(sound.reach() * Math.sin(angle)));
            int votes = overlap(sound, view, samples);
            if (votes > most) {
                best = sound;
                most = votes;
            }
        }
        return best == null ? null : best.cue().bearingRad();
    }

    // Only one vote per distinct listener position. Compare a broad sector
    // ahead of a proposed view. A conflicting sound may belong to another
    // pocket, so it never eliminates a direction. The band is a 3D distance:
    // nearby horizontal cells can still be far overhead or below the listener.
    static int overlap(Sound primary, BlockPos view, List<Sound> samples) {
        BlockPos second = null;
        for (var sample : samples) {
            var from = sample.heardAt();
            if (from.getSquaredDistance(primary.heardAt()) < 9
                    || second != null && from.getSquaredDistance(second) < 9) continue;
            double range = Math.hypot(view.getX() - from.getX(), view.getZ() - from.getZ());
            if (range < 2 || sample.alongBearing(view) < .86 * range) continue;
            if ("close".equals(sample.cue().proximity()) && range > 14
                    || "medium".equals(sample.cue().proximity()) && range > 26) continue;
            if (second != null) return 2;
            second = from;
        }
        return second == null ? 0 : 1;
    }

    static boolean spent(Sound sound, List<Trial> history) {
        int nearby = 0, matching = 0, inspected = 0, attempts = 0, views = 0, ticks = 0;
        for (var trial : history) {
            var prior = trial.view().sound();
            if (prior == null) continue;
            double distance = prior.heardAt().getSquaredDistance(sound.heardAt());
            // Walking one stair up or hearing a different pop doesn't reset
            // the entire budget. Stop locally and let ordinary travel resume.
            if (distance <= 16 * 16) {
                ticks += trial.ticks();
                if (++attempts >= 6 || ticks >= 2 * LavaSearch.BUDGET || trial.inspected() && ++views >= 4) return true;
            }
            if (sound.sameSector(prior) && (trial.inspected() || ++matching >= 3)) return true;
            if (distance <= 10 * 10 && Math.abs(prior.heardAt().getY() - sound.heardAt().getY()) <= 2
                    && Math.cos(prior.cue().bearingRad() - sound.cue().bearingRad()) > .35) {
                if (++nearby >= 4 || trial.inspected() && ++inspected >= 2) return true;
            }
        }
        return false;
    }
}
