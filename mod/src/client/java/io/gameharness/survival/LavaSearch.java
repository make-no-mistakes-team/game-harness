package io.gameharness.survival;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A subtitle is a bearing from the listener, never a fluid coordinate or proof of a floor. */
final class LavaSearch {
    record Sound(Perception.AudioCue cue, BlockPos heardAt) implements Perception.Hearing {
        Sound nearby(BlockPos feet, int tick) {
            return tick - cue.tick() <= 360 && Math.abs(heardAt.getY() - feet.getY()) <= 5
                && heardAt.getSquaredDistance(feet) <= 10 * 10 ? this : null;
        }

        boolean sameBin(Perception.Hearing prior) {
            BlockPos p = prior.heardAt();
            return cue.direction().equals(prior.cue().direction())
                && Math.floorDiv(p.getX(), 3) == Math.floorDiv(heardAt.getX(), 3)
                && Math.floorDiv(p.getZ(), 3) == Math.floorDiv(heardAt.getZ(), 3)
                && Math.floorDiv(p.getY(), 2) == Math.floorDiv(heardAt.getY(), 2);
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

    record Lead(BlockPos stand, BlockPos focus, boolean audio, boolean approach) {
        Lead(BlockPos stand, BlockPos focus, boolean audio) { this(stand, focus, audio, false); }
    }
    record Opportunity(BlockPos stand, String method, String reason, boolean available,
                       int estimatedTicks, int tried, int sources, int alternatives) {}
    record Candidate(Lead lead, Sound sound, int sources, boolean bank, int estimate, int tried,
                     double score, String reason) {
        Opportunity describe(int others) {
            return new Opportunity(lead.stand(), lead.audio() ? "sound" : sources == 0 ? "flow" : "bank",
                reason, true, estimate, tried, sources, others);
        }
    }
    record Trial(Candidate view, BlockPos from, boolean inspected, int ticks) {}

    static final int LOOK_TICKS = 14;
    static final int BUDGET = 560;
    private List<Trial> history = List.of();
    private final LinkedHashSet<BlockPos> walked = new LinkedHashSet<>();
    final BankWindow window = new BankWindow();
    private int started, lastTick;
    private int epoch = -1;
    private Candidate selected;
    private LavaApproach approach;
    private Pathfinder.Plan witnessedWalk;
    private int looked, turning, alternatives;
    private String summary = "no local lava inspection";

    String summary() { return summary; }
    Lead active() { return selected == null ? null : selected.lead(); }

    private void sync(Perception sight) {
        if (epoch == sight.searchEpoch() && history == sight.lavaTrials()) return;
        history = sight.lavaTrials();
        walked.clear();
        window.clear();
        selected = null;
        approach = null;
        witnessedWalk = null;
        summary = "no local lava inspection";
        epoch = sight.searchEpoch();
    }

    void recordTread(Perception sight, BlockPos feet) {
        sync(sight);
        if (!walked.isEmpty() && walked.getLast().equals(feet)) return;
        walked.remove(feet);
        walked.add(feet.toImmutable());
        if (walked.size() > 160) walked.removeFirst();
    }

    static int bestClusterSize(Perception sight, BlockPos feet, int radius) {
        return LavaSurvey.bestClusterSize(sight, feet, radius);
    }

    Double bearing(Perception sight, BlockPos feet, int tick) {
        sync(sight);
        return LavaListening.bearing(sight, feet, tick, history);
    }

    boolean available(Perception sight, BlockPos feet, int tick) {
        var offer = opportunity(sight, feet, tick, true);
        return offer != null && offer.available();
    }

    Opportunity opportunity(Perception sight, BlockPos feet, int tick, boolean underground) {
        sync(sight);
        if (underground && window.find(sight, feet) != null)
            return new Opportunity(feet, "bank", "check the rock above a covered source", true,
                120, 0, bestClusterSize(sight, feet, 4), 0);
        if (valid(sight, feet, tick)) return selected.describe(alternatives);
        var trials = history;
        if (selected != null) {
            trials = new ArrayList<>(history);
            trials.add(trial(false, tick));
        }
        return new LavaSurvey(sight, feet, underground, trials, walked).choose(null, tick);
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
        lastTick = tick;
        if (valid(sight, feet, tick)) {
            approach.observe(feet);
            return active();
        }
        if (selected != null) finish(false, "approach expired or evidence changed");
        var survey = new LavaSurvey(sight, feet, underground, history, walked);
        var offer = survey.choose(heard, tick);
        if (offer == null || !offer.available()) {
            if (offer != null) summary = offer.reason();
            return null;
        }
        selected = survey.best();
        witnessedWalk = survey.witnessedWalk();
        alternatives = offer.alternatives();
        started = tick;
        approach = new LavaApproach(feet, active().stand(), tick, walked);
        looked = turning = 0;
        summary = selected.reason();
        return active();
    }

    Pathfinder.Plan takeWalk(BlockPos from) {
        var plan = witnessedWalk;
        witnessedWalk = null;
        return plan != null && !plan.isEmpty() && from.equals(plan.steps().getFirst().from()) ? plan : null;
    }

    Pathfinder.Options options(boolean underground) {
        if (selected != null && (selected.lead().approach() || selected.sources() >= 4
                && approach.origin().getY() - active().stand().getY() > 1))
            return new Pathfinder.Options(false, false, false, false, false, true, 1, 0);
        return new Pathfinder.Options(true, underground, false, underground, false, true, 1, 0);
    }

    boolean admit(Perception sight, Pathfinder.Plan plan, int tick, int remainingPickUses) {
        if (selected != null && active().approach() && plan != null && plan.steps().stream()
                .anyMatch(step -> !step.toBreak().isEmpty() || !step.toPlace().isEmpty())) return false;
        return selected != null && approach.admit(sight, plan, tick, remainingPickUses);
    }

    // Foot-cell equality can happen in midair or while facing away from the bank.
    // Charge a view only while the normal first-hit rays can sample the requested area.
    boolean inspect(Perception sight, BlockPos feet, boolean grounded, Vec3d eye, Vec3d facing) {
        if (selected == null || !active().stand().equals(feet)) return false;
        Vec3d target = Vec3d.ofCenter(active().focus());
        if (!grounded || facing.dotProduct(target.subtract(eye).normalize()) < .84) {
            if (++turning >= 36) finish(false, "could not settle on the view");
            return true;
        }
        if (active().audio()) {
            // A sound gives no height. Sample high and low inside the actual view.
            sight.inspectChannelPoint(target.add(0, looked % 3 - 1, 0));
        } else {
            sight.inspectLavaRim(active().focus(), looked);
            if (active().approach()) sight.inspectBankApproach(active().focus(), looked);
        }
        return arrived(feet);
    }

    boolean arrived(BlockPos feet) {
        if (selected == null || !active().stand().equals(feet)) return false;
        if (++looked >= LOOK_TICKS) finish(true, "inspected");
        return true;
    }

    void retire() {
        if (selected != null) finish(false, approach.refusal());
    }

    private Trial trial(boolean inspected, int tick) {
        return new Trial(selected, approach.origin(), inspected, Math.clamp(tick - started, LOOK_TICKS, BUDGET));
    }

    private void finish(boolean inspected, String result) {
        if (selected == null) return;
        history.add(trial(inspected, lastTick));
        if (history.size() > 96) history.removeFirst();
        summary = selected.reason() + " (" + result + ")";
        selected = null;
        approach = null;
        witnessedWalk = null;
    }

    // Light near a witnessed spill does not justify another visit to the
    // same wall. A new fluid observation is ranked separately by the survey.
    static boolean explainedGlow(Perception sight, BlockPos light) {
        return sight.nearestObserved(sight.observedLava(), light, 8, null) != null;
    }

    // Applied to intermediate route steps as well as the lookout. Unknown rock remains a
    // hypothesis; live cut and footing checks in the executor still have the final say.
    static boolean safeColumn(Perception sight, BlockPos stand) {
        return safeColumn(sight, stand, false);
    }

    static boolean canLeaveRim(Perception sight, BlockPos stand) {
        return LavaSurvey.tread(sight, stand) && safeColumn(sight, stand, true);
    }

    private static boolean safeColumn(Perception sight, BlockPos stand, boolean departing) {
        int x = stand.getX(), y = stand.getY(), z = stand.getZ();
        for (int dy = -1; dy <= 2; dy++) {
            BlockState cell = sight.getObserved(x, y + dy, z);
            if (dy == -1 && cell != null && !Perception.isSolidSupport(cell)) return false;
            if (cell != null && (Perception.isHazardBlock(cell) || !cell.getFluidState().isEmpty())) return false;
            if (dy < 2 && (!departing || dy >= 0) && sight.isNearKnownLava(x, y + dy, z)) return false;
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
