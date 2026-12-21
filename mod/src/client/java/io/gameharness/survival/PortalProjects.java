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
import net.minecraft.util.math.BlockPos;

/** Per-visit records of unfinished work. A price and its evidence always
 * belong to one physical frame, including after changing methods twice. */
final class PortalProjects {
    /** A lost coolant source can be replaced only by the original placement
     * skill, after its containment, inventory and live face checks. */
    static Stage restoreWater(ShoreSite site, Stage next, BlockPos missing) {
        return switch (next) {
            case MINE_TRENCH, WATER_TRENCH, POUR_BOTTOM1, POUR_BOTTOM2 ->
                site.waterTrench().equals(missing) ? Stage.WATER_TRENCH : null;
            case FEED_WATERFALL, CAST_WATERFALL -> new ShoreWaterfall(site).source().equals(missing)
                ? Stage.FEED_WATERFALL : null;
            default -> null;
        };
    }

    record Saved(PortalWorksite work, Stage stage, int nextPlacement, Set<BlockPos> supports,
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
            if (frame && (!passive.isEmpty() || !poured.isEmpty()) || !frame && !placed.isEmpty()
                    || work.method() == Method.MOLD && !passive.isEmpty()
                    || !work.site().allFrameCells().containsAll(placed)
                    || !work.site().allFrameCells().containsAll(poured)
                    || !work.site().passiveCells().containsAll(passive)
                    || !Collections.disjoint(passive, poured)) throw new IllegalArgumentException("mixed portal receipts");
        }

        boolean frame() { return work.method() == Method.FRAME; }
        int paid() { return placed.size() + passive.size() + poured.size(); }
        boolean near(BlockPos feet) { return work.dock().getSquaredDistance(feet) <= 24 * 24; }

        boolean protects(BlockPos cell) {
            return supports.contains(cell) || placed.contains(cell) || poured.contains(cell) || passive.contains(cell)
                || cell.equals(water) || work.fill().contains(cell) || work.site().isFrameOrInterior(cell);
        }

        PortalSurvey.Progress progress() {
            return new PortalSurvey.Progress(placed.size(), poured.size(), supports.size(), water != null, lit,
                stage.ordinal() < Stage.WATERFALL_SUPPORTS.ordinal());
        }

        String obstacle(BlockPos feet) {
            if (!near(feet)) return "return to the paid portal worksite";
            if (obstruction != null) return obstruction;
            return intact == paid() ? null : "inspect damaged paid frame";
        }
    }

    private final Map<ShoreSite, Saved> saved = new LinkedHashMap<>();

    void clear() { saved.clear(); }
    void save(Saved record) { saved.put(record.work().site(), record); }
    Saved take(ShoreSite site) { return saved.remove(site); }

    boolean has(boolean frame) {
        for (Saved project : saved.values()) if (project.frame() == frame) return true;
        return false;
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
        if (fresh.quote().ready()) return fresh;
        return fresh.work() != null && feet.getSquaredDistance(paid.work().dock()) > 24 * 24 ? fresh : paid;
    }
}
