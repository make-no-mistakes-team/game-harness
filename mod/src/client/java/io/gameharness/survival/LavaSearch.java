package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;

/** A subtitle is a bearing from the listener, never a fluid coordinate or proof of a floor. */
final class LavaSearch {
    record Sound(Perception.AudioCue cue, BlockPos heardAt) implements Perception.Hearing {
        Sound nearby(BlockPos feet, int tick) {
            return tick - cue.tick() <= 360 && Math.abs(heardAt.getY() - feet.getY()) <= 5
                && heardAt.getSquaredDistance(feet) <= 10 * 10 ? this : null;
        }

        int reach() { return "close".equals(cue.proximity()) ? 6 : 9; }

        boolean explainedBy(Perception sight) {
            for (var cell : sight.observedLava()) {
                double d = Math.sqrt(cell.getSquaredDistance(heardAt));
                if (d > 48 || ("close".equals(cue.proximity()) ? d > 13
                        : "medium".equals(cue.proximity()) ? d < 11 || d > 25 : d < 23)) continue;
                double x = cell.getX() - heardAt.getX(), z = cell.getZ() - heardAt.getZ();
                if (alongBearing(cell) > .92 * Math.hypot(x, z))
                    return true;
            }
            return false;
        }
    }

    record Lead(BlockPos stand, BlockPos focus, boolean audio) {}
    record Opportunity(BlockPos stand, String method, String reason, boolean available,
                       int estimatedTicks, int tried, int sources, int alternatives) {}
    record Candidate(Lead lead, Sound sound, int sources, boolean bank, int estimate, int tried,
                     double score, String reason) {
        Opportunity describe(int others) {
            return new Opportunity(lead.stand(), lead.audio() ? "sound" : sources == 0 ? "flow" : "bank",
                reason, true, estimate, tried, sources, others);
        }
    }
    record Trial(Candidate view, boolean inspected) {}

    static final int LOOK_TICKS = 14;
    static final int BUDGET = 560;
    private final List<Trial> history = new ArrayList<>();
    private int epoch = -1;
    private Candidate selected;
    private LavaApproach approach;
    private int looked, alternatives;
    private String summary = "no local lava inspection";

    String summary() { return summary; }
    Lead active() { return selected == null ? null : selected.lead(); }

    private void sync(Perception sight) {
        if (epoch == sight.searchEpoch()) return;
        history.clear();
        selected = null;
        approach = null;
        summary = "no local lava inspection";
        epoch = sight.searchEpoch();
    }

    static int bestClusterSize(Perception sight, BlockPos feet, int radius) {
        return LavaSurvey.bestClusterSize(sight, feet, radius);
    }

    Double bearing(Perception sight, BlockPos feet, int tick) {
        sync(sight);
        for (var sound : sight.recentLavaSounds(feet, tick)) {
            if (sound.alongBearing(feet) < sound.reach() && !LavaSurvey.spent(sound, history)
                    && !sound.explainedBy(sight)) return sound.cue().bearingRad();
        }
        return null;
    }

    boolean available(Perception sight, BlockPos feet, int tick) {
        var offer = opportunity(sight, feet, tick, true);
        return offer != null && offer.available();
    }

    Opportunity opportunity(Perception sight, BlockPos feet, int tick, boolean underground) {
        sync(sight);
        if (valid(sight, feet, tick)) return selected.describe(alternatives);
        var trials = history;
        if (selected != null) {
            trials = new ArrayList<>(history);
            trials.add(new Trial(selected, false));
        }
        return new LavaSurvey(sight, feet, underground, trials).choose(null, tick);
    }

    private boolean valid(Perception sight, BlockPos feet, int tick) {
        if (selected == null || !approach.withinBudget(tick) || active().stand().getSquaredDistance(feet) > 40 * 40
                || !safeColumn(sight, active().stand()) || !approach.retreatSafe(sight)) return false;
        if (active().audio()) return !selected.sound().explainedBy(sight);
        return sight.observedLava().contains(active().focus())
            && LavaSurvey.canInspect(sight, active().stand(), active().focus())
            && LavaSurvey.source(sight, active().focus()) == (selected.sources() > 0);
    }

    Lead next(Perception sight, BlockPos feet, Sound heard, int tick, boolean underground) {
        sync(sight);
        if (selected != null && !active().audio() && feet.equals(active().stand()) && approach.withinBudget(tick))
            sight.inspectLavaRim(active().focus(), looked);
        if (valid(sight, feet, tick)) {
            approach.observe(feet);
            return active();
        }
        if (selected != null) finish(false, "approach expired or evidence changed");
        var survey = new LavaSurvey(sight, feet, underground, history);
        var offer = survey.choose(heard, tick);
        if (offer == null || !offer.available()) {
            if (offer != null) summary = offer.reason();
            return null;
        }
        selected = survey.best();
        alternatives = offer.alternatives();
        approach = new LavaApproach(feet, active().stand(), tick);
        looked = 0;
        summary = selected.reason();
        return active();
    }

    Pathfinder.Options options(boolean underground) {
        return new Pathfinder.Options(true, underground, false, underground, false, true, 1, 0);
    }

    boolean admit(Perception sight, Pathfinder.Plan plan, int tick, int remainingPickUses) {
        return selected != null && approach.admit(sight, plan, tick, remainingPickUses);
    }

    boolean arrived(BlockPos feet) {
        if (selected == null || !active().stand().equals(feet)) return false;
        if (++looked >= LOOK_TICKS) finish(true, "inspected");
        return true;
    }

    void retire() {
        if (selected != null) finish(false, approach.refusal());
    }

    private void finish(boolean inspected, String result) {
        if (selected == null) return;
        history.add(new Trial(selected, inspected));
        if (history.size() > 96) history.removeFirst();
        summary = selected.reason() + " (" + result + ")";
        selected = null;
        approach = null;
    }

    // Applied to intermediate route steps as well as the lookout. Unknown rock remains a
    // hypothesis; live cut and footing checks in the executor still have the final say.
    static boolean safeColumn(Perception sight, BlockPos stand) {
        int x = stand.getX(), y = stand.getY(), z = stand.getZ();
        for (int dy = -1; dy <= 2; dy++) {
            BlockState cell = sight.getObserved(x, y + dy, z);
            if (dy == -1 && cell != null && !Perception.isSolidSupport(cell)) return false;
            if (cell != null && (Perception.isHazardBlock(cell) || !cell.getFluidState().isEmpty())) return false;
            if (dy < 2 && sight.isNearKnownLava(x, y + dy, z)) return false;
        }
        for (int dy = 3; dy <= 8; dy++) {
            var above = sight.getObserved(x, y + dy, z);
            if (above != null && above.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.LAVA)) return false;
        }
        return true;
    }

    static boolean safeRoute(Perception sight, Pathfinder.Plan plan) {
        for (var step : plan.steps()) {
            if (!safeColumn(sight, step.to())) return false;
            for (BlockPos cut : step.toBreak()) {
                if (sight.isNearKnownFluidAboveOrSide(cut.getX(), cut.getY(), cut.getZ())) return false;
            }
        }
        return true;
    }
}
