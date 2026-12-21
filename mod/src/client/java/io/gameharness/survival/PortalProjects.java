package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;

/** Per-visit records of unfinished work. A price and its evidence always
 * belong to one physical frame, including after changing methods twice. */
final class PortalProjects {
    /** A lost coolant source can be replaced only by the original placement
     * skill, after its containment, inventory and live face checks. */
    static Stage restoreWater(ShoreSite site, Stage next, BlockPos missing) {
        return switch (next) {
            case MINE_TRENCH, WATER_TRENCH, CAST_BASE ->
                site.waterTrench().equals(missing) ? Stage.WATER_TRENCH : null;
            case FEED_WATERFALL, CAST_WATERFALL -> new ShoreWaterfall(site).source().equals(missing)
                ? Stage.FEED_WATERFALL : null;
            default -> null;
        };
    }

    record Saved(PortalWorksite work, Stage stage, Set<BlockPos> supports,
                 Set<BlockPos> placed, Set<BlockPos> passive, Set<BlockPos> poured,
                 Set<BlockPos> spent, BlockPos water, BlockPos reclaimed, String obstruction,
                 int intact, boolean lit) {
        Saved {
            supports = Set.copyOf(supports);
            placed = Set.copyOf(placed);
            passive = Collections.unmodifiableSet(new LinkedHashSet<>(passive));
            poured = Collections.unmodifiableSet(new LinkedHashSet<>(poured));
            spent = Set.copyOf(spent);
            if (stage == Stage.IDLE || stage == Stage.SCAN_SITE) throw new IllegalArgumentException("missing portal step");
            boolean frame = work.method() == Method.FRAME;
            boolean converted = frame && work.dockOverride() != null;
            if (frame && !converted && (!passive.isEmpty() || !poured.isEmpty()) || !frame && !placed.isEmpty()
                    || converted && (passive.isEmpty() && poured.isEmpty()
                        || !placed.containsAll(passive) || !placed.containsAll(poured))
                    || work.method() == Method.MOLD && !passive.isEmpty()
                    || !work.site().allFrameCells().containsAll(placed)
                    || !work.site().allFrameCells().containsAll(poured)
                    || !work.site().passiveCells().containsAll(passive)
                    || !Collections.disjoint(passive, poured)) throw new IllegalArgumentException("mixed portal receipts");
        }

        boolean frame() { return work.method() == Method.FRAME; }
        int paid() { return frame() ? placed.size() : passive.size() + poured.size(); }

        /** The shore-side exit crosses our own waterfall. A new travel order
         * can retrieve that exact source, never reopen the old lava job. */
        boolean atWetExit(BlockPos feet) {
            if (work.method() != Method.SHORE || stage != Stage.CAST_WATERFALL
                    || obstruction != null || paid() < 4 || intact != paid() || paid() == 10) return false;
            var fall = new ShoreWaterfall(work.site());
            return fall.source().equals(water) && (fall.pad().equals(feet) || fall.alternate().equals(feet));
        }

        Saved afterExit(PortalExchange.Result result) {
            if (result == PortalExchange.Result.CONFIRMED)
                return new Saved(work, Stage.FEED_WATERFALL, supports, placed, passive, poured, spent,
                    null, null, null, intact, false);
            if (result == PortalExchange.Result.UNRESOLVED)
                return new Saved(work, stage, supports, placed, passive, poured, spent, water, reclaimed,
                    "unconfirmed water pickup on leaving the portal", intact, false);
            return this;
        }

        Saved inspected(int count, boolean ignited) {
            return new Saved(work, stage, supports, placed, passive, poured, spent, water, reclaimed,
                obstruction, count, ignited);
        }

        Saved withoutPlacement(BlockPos cell) {
            var remaining = new LinkedHashSet<>(placed);
            remaining.remove(cell);
            var next = water == null ? Stage.PLACE_FRAME : Stage.RECOVER_FRAME_WATER;
            return new Saved(work, next, supports, remaining, passive, poured, spent, water, reclaimed,
                obstruction, Math.min(intact, remaining.size()), false);
        }

        /** A projection for the strategist. Keep the casting job unchanged until
         * a funded, explicit hand-placement order selects the very same site. */
        Saved handFinish() {
            if (frame() || paid() == 0 || paid() >= 10 || lit || intact != paid()
                    || obstruction != null || work.method() == Method.SHORE && passive.isEmpty()) return null;
            Set<BlockPos> receipts = new LinkedHashSet<>(passive);
            receipts.addAll(poured);
            return new Saved(work.asFrame(), water == null ? Stage.PLACE_FRAME : Stage.RECOVER_FRAME_WATER,
                supports, receipts, passive, poured, spent, water, reclaimed, null, intact, false);
        }
        boolean near(BlockPos feet) { return work.dock().getSquaredDistance(feet) <= 24 * 24; }

        boolean protects(BlockPos cell) {
            return supports.contains(cell) || placed.contains(cell) || poured.contains(cell) || passive.contains(cell)
                || cell.equals(water) || work.fill().contains(cell) || work.site().isFrameOrInterior(cell);
        }

        PortalSurvey.Progress progress() {
            return new PortalSurvey.Progress(placed.size(), poured.size(), supports.size(), water != null, lit,
                stage.ordinal() < Stage.WATERFALL_SUPPORTS.ordinal());
        }

        String problem() {
            if (obstruction != null) return obstruction;
            return intact == paid() ? null : "inspect damaged paid frame";
        }

        String problem(PortalCaster.CellProbe probe) {
            var known = problem();
            if (known != null) return known;
            for (var p : work.site().allFrameCells()) {
                if (!placed.contains(p) && !passive.contains(p) && !poured.contains(p)) continue;
                var state = probe.observed(p);
                if (state != null && !state.isOf(Blocks.OBSIDIAN)) return "recheck changed paid frame at " + p.toShortString();
            }
            return null;
        }

        String obstacle(BlockPos feet) {
            var known = problem();
            if (known != null || near(feet)) return known;
            return "return to the paid portal worksite and recheck access";
        }
    }

    private final Map<ShoreSite, Saved> saved = new LinkedHashMap<>();
    private final LinkedHashMap<Integer, ShoreSite> quotedCasts = new LinkedHashMap<>();
    private int expiredThrough = -1;

    // The model replies to a published observation, not to the current
    // distance ordering. Retain only the site, never the old spending quote.
    void published(int tick, ShoreSite cast) {
        if (cast == null) return;
        quotedCasts.put(tick, cast);
        if (quotedCasts.size() > 128) expiredThrough = quotedCasts.pollFirstEntry().getKey();
    }

    ShoreSite quoted(int tick) { return quotedCasts.get(tick); }
    boolean expired(int tick) { return tick <= expiredThrough; }

    void clear() {
        saved.clear();
        quotedCasts.clear();
        expiredThrough = -1;
    }
    void save(Saved record) { saved.put(record.work().site(), record); }
    Saved at(ShoreSite site) { return saved.get(site); }
    Iterable<Saved> suspended() { return saved.values(); }
    Saved take(ShoreSite site) { return saved.remove(site); }

    boolean has(boolean frame) {
        for (Saved project : saved.values()) if (project.frame() == frame) return true;
        return false;
    }

    boolean canFinishByHand() {
        return saved.values().stream().anyMatch(p -> p.handFinish() != null);
    }

    List<Saved> options(boolean frame, BlockPos feet) {
        var choices = candidates(frame, feet);
        if (frame) for (Saved p : saved.values()) {
            Saved converted = p.handFinish();
            if (converted != null) choices.add(converted);
        }
        // Ready candidates need the fewest additional hand placements first.
        if (frame) choices.sort(Comparator.comparingInt(Saved::paid).reversed()
            .thenComparingDouble(p -> p.work().dock().getSquaredDistance(feet)));
        return choices;
    }

    boolean hasWaterNear(BlockPos feet) {
        for (var project : saved.values()) {
            if (project.water() != null && project.water().getSquaredDistance(feet) <= 8 * 8) return true;
        }
        return false;
    }

    boolean protects(BlockPos position) {
        for (var project : saved.values()) if (project.protects(position)) return true;
        return false;
    }

    boolean separate(PortalWorksite plan) {
        if (saved.isEmpty()) return true;
        for (var p : plan.clear()) if (protects(p)) return false;
        for (var p : plan.fill()) if (protects(p)) return false;
        for (var p : PortalSupply.reserved(plan)) if (protects(p)) return false;
        return true;
    }

    List<Saved> candidates(boolean frame, BlockPos feet) {
        var result = new ArrayList<Saved>();
        for (var project : saved.values()) if (project.frame() == frame) result.add(project);
        result.sort(Comparator.comparingDouble(p -> p.work().dock().getSquaredDistance(feet)));
        return result;
    }

    /** Prefer a viable partial frame. A different, fully supplied local bank
     * needn't wait on returning to a remote or damaged old project. */
    static PortalSurvey choose(PortalSurvey paid, PortalSurvey fresh, BlockPos feet) {
        if (paid == null) return fresh;
        if (paid.quote().ready()) return paid;
        if (PortalOptions.startable(fresh.quote())) return fresh;
        if (fresh.work() == null || feet.getSquaredDistance(paid.work().dock()) <= 24 * 24) return paid;
        // Distance alone cannot turn a fresh ten-block bill into a better
        // material estimate. A remote estimate never authorizes a return.
        return paid.quote().missingObsidian() < fresh.quote().missingObsidian()
            || paid.quote().missingSources() < fresh.quote().missingSources() ? paid : fresh;
    }
}
