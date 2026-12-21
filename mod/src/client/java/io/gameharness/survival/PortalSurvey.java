package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.CellProbe;
import io.gameharness.survival.PortalCaster.Quote;
import io.gameharness.survival.PortalCaster.ScanReport;
import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** Compare the cost of finishing a specific build with reachable stock. No live world reads. */
record PortalSurvey(PortalWorksite work, Quote quote, ScanReport report, int cost, PortalOpening.Step opening,
                    PortalMaterials.Demand repair) {
    PortalSurvey(PortalWorksite work, Quote quote, ScanReport report, int cost, PortalOpening.Step opening) {
        this(work, quote, report, cost, opening, null);
    }

    PortalSurvey(PortalWorksite work, Quote quote, ScanReport report, int cost) {
        this(work, quote, report, cost, null);
    }

    record Stock(int supports, int obsidian, int lava, int water, int empty, boolean igniter, int pickUses,
                 List<PortalMaterials.Pick> picks) {
        Stock(int supports, int obsidian, int lava, int water, int empty, boolean igniter, int pickUses) {
            this(supports, obsidian, lava, water, empty, igniter, pickUses, List.of());
        }

        static Stock carried(ClientPlayerEntity player) { return carried(player.getInventory()); }

        static Stock carried(Inventory inv) {
            var picks = new ArrayList<PortalMaterials.Pick>();
            int supports = 0, obsidian = 0, lava = 0, water = 0, empty = 0, uses = 0;
            boolean igniter = false;
            for (int i = 0; i < Math.min(36, inv.size()); i++) {
                var stack = inv.getStack(i);
                if (stack.isEmpty()) continue;
                if (stack.isOf(Items.OBSIDIAN)) obsidian += stack.getCount();
                else if (stack.isOf(Items.LAVA_BUCKET)) lava++;
                else if (stack.isOf(Items.WATER_BUCKET)) water++;
                else if (stack.isOf(Items.BUCKET)) empty += stack.getCount();
                else if (stack.isOf(Items.FLINT_AND_STEEL)) igniter = true;
                else if (TaskRunner.pickaxeTier(stack.getItem()) > 0) {
                    int remaining = stack.getMaxDamage() - stack.getDamage();
                    uses += remaining;
                    picks.add(new PortalMaterials.Pick(stack.getItem(), remaining));
                } else if (Motor.isNonFlammableScaffoldItem(stack.getItem())) supports += stack.getCount();
            }
            return new Stock(supports, obsidian, lava, water, empty, igniter, uses, List.copyOf(picks));
        }
    }

    record Progress(int placed, int poured, int supports, boolean wet, boolean lit, boolean needsCuts) {
        static final Progress NEW = new Progress(0, 0, 0, false, false, true);
    }

    /** A player can fetch buckets from separate pools. Count distinct
     * witnessed sources only to justify looking for a workable site. */
    static boolean worthInspecting(CellProbe probe, Set<BlockPos> lava, BlockPos feet, int carried) {
        int stock = carried;
        if (stock >= 10) return true;
        for (var p : lava) {
            if (p.getSquaredDistance(feet) <= 30 * 30 && probe.isStillLava(p) && ++stock >= 10) return true;
        }
        return false;
    }

    static PortalSurvey unavailable(String reason, ScanReport report) {
        return new PortalSurvey(null, new Quote(false, false, false, "none", reason, 0, 0,
            0, 0, 0, false, false, false, null, false), report, Integer.MAX_VALUE);
    }

    static PortalSurvey price(PortalWorksite work, Stock stock, PortalSupply supply, ScanReport report,
                              Progress progress, String obstacle) {
        int cuts = progress == Progress.NEW ? switch (work.method()) {
            case SHORE -> 8;
            case MOLD -> 6 + work.clear().size();
            case FRAME -> 2 + work.clear().size();
        } : progress.needsCuts() ? 1 : 0;
        var problem = stock.pickUses() < cuts ? "need a pickaxe with at least " + cuts + " uses" : null;
        return price(work, stock, supply, report, progress, obstacle, 0,
            new PortalMaterials.Demand(Math.max(0, work.supports() - progress.supports()), cuts, problem, false));
    }

    static PortalSurvey price(PortalWorksite work, Stock stock, PortalSupply supply, ScanReport report,
                              Progress progress, String obstacle, int steps, CellProbe probe, Stage stage,
                              Set<BlockPos> paid) {
        return price(work, stock, supply, report, progress, obstacle, steps,
            PortalMaterials.remaining(work, probe, stage, paid, stock, progress));
    }

    private static PortalSurvey price(PortalWorksite work, Stock stock, PortalSupply supply, ScanReport report,
                                      Progress progress, String obstacle, int steps, PortalMaterials.Demand demand) {
        boolean frame = work.method() == Method.FRAME;
        boolean shore = work.method() == Method.SHORE;
        int supports = demand.supports();
        int missingSupports = Math.max(0, supports - stock.supports());
        int missingObsidian = frame ? Math.max(0, 10 - progress.placed() - stock.obsidian()) : 0;
        int pours = frame ? 0 : (shore ? 8 : 10) - progress.poured();
        int carries = Math.max(0, pours - stock.lava());
        int sources = supply.total();
        int missingSources = supply.missing(carries, shore);
        boolean needWater = pours > 0 && !progress.wet() && stock.water() == 0;
        boolean needIgniter = !progress.lit() && !stock.igniter();
        boolean needPick = demand.toolProblem() != null;
        List<String> reasons = new ArrayList<>();
        if (obstacle != null) reasons.add(obstacle);
        if (missingSources > 0) reasons.add("need " + missingSources + (shore && supply.fromPlatform().size() < Math.min(carries, 6)
            ? " more lava sources accessible from the cooled platform" : " more reachable lava sources"));
        if (missingSupports > 0) reasons.add("need " + missingSupports + " more nonflammable supports");
        if (missingObsidian > 0) reasons.add("need " + missingObsidian + " more obsidian");
        if (needWater) reasons.add("need water bucket");
        boolean needEmpty = progress.wet() && stock.empty() == 0 && (frame || stock.lava() == 0);
        if (needEmpty) reasons.add("need empty bucket to recover water");
        if (needIgniter) reasons.add("need flint and steel");
        if (needPick) reasons.add(demand.toolProblem());
        boolean valid = obstacle == null && missingSources == 0;
        String reason = reasons.isEmpty() ? "funded, verify live stance and aim" : String.join(", ", reasons);
        Quote quote = new Quote(valid, reasons.isEmpty(), progress != Progress.NEW,
            work.method().name().toLowerCase(Locale.ROOT), reason, supports, missingSupports,
            sources, missingSources, missingObsidian, needWater, needIgniter, needPick, work.dock(), steps > 0);
        // Shore clearance cost is included by the shore ranker, whose list covers the whole air volume.
        int cost = steps + supports * 2 + supply.tripsCost(shore ? Math.max(0, carries - 6) : carries)
            + (shore ? 0 : work.clear().size());
        boolean repairable = valid && !frame && !needWater && !needEmpty && !needIgniter
            && (missingSupports > 0 || needPick) && (!needPick || demand.stoneSpare());
        return new PortalSurvey(work, quote, report, cost, null, repairable ? demand : null);
    }

    boolean betterThan(PortalSurvey other) {
        if (other.work == null) return true;
        if (quote.ready() != other.quote.ready()) return quote.ready();
        if (quote.missingObsidian() != other.quote.missingObsidian())
            return quote.missingObsidian() < other.quote.missingObsidian();
        if (quote.validSite() != other.quote.validSite()) return quote.validSite();
        if (quote.missingSources() != other.quote.missingSources())
            return quote.missingSources() < other.quote.missingSources();
        if (quote.missingSupports() != other.quote.missingSupports())
            return quote.missingSupports() < other.quote.missingSupports();
        return cost < other.cost;
    }

    static PortalSurvey find(CellProbe probe, Collection<BlockPos> lava, BlockPos feet, Stock stock,
                             boolean frame, Set<ShoreSite> rejected, Set<BlockPos> blocked,
                             Set<BlockPos> spent, Set<PortalSupply.Approach> failed) {
        return find(probe, lava, feet, stock, frame, rejected, blocked, spent, failed, plan -> true);
    }

    static PortalSurvey find(CellProbe probe, Collection<BlockPos> lava, BlockPos feet, Stock stock,
                             boolean frame, Set<ShoreSite> rejected, Set<BlockPos> blocked,
                             Set<BlockPos> spent, Set<PortalSupply.Approach> failed,
                             java.util.function.Predicate<PortalWorksite> separate) {
        return find(probe, lava, feet, stock, frame, rejected, blocked, spent, failed, separate, new PortalOpening());
    }

    static PortalSurvey find(CellProbe probe, Collection<BlockPos> lava, BlockPos feet, Stock stock,
                             boolean frame, Set<ShoreSite> rejected, Set<BlockPos> blocked,
                             Set<BlockPos> spent, Set<PortalSupply.Approach> failed,
                             java.util.function.Predicate<PortalWorksite> separate, PortalOpening openings) {
        var local = new ArrayList<BlockPos>();
        if (!frame) for (BlockPos p : lava) if (p.getSquaredDistance(feet) <= 30 * 30) local.add(p);
        var shores = new ArrayList<PortalWorksite>();
        ScanReport report = ScanReport.EMPTY;
        if (!frame) {
            var scan = PortalCaster.findBestShoreSiteDetailed(probe, local, feet, candidate -> {
                if (rejected.contains(candidate)) return false;
                var plan = PortalWorksite.shore(probe, candidate);
                if (!plan.canPrepare(probe, blocked) || !plan.sealable(probe)) return false;
                shores.add(plan);
                return true;
            });
            report = scan.report();
            if (report.stillLavaCount() == 0 && stock.lava() < 10) return unavailable(report.summary(), report);
            shores.sort(Comparator.comparingDouble(work -> work.site().equals(scan.site()) ? -1
                : work.supports() + work.dock().getSquaredDistance(feet)));
        }
        var reachable = PortalWorksite.walks(probe, feet, 10);
        var best = unavailable(frame ? "need a dry pad with room for a recessed threshold and stair"
            : report.summary(), report);
        var tested = new HashSet<ShoreSite>(rejected);
        var dryMethod = frame ? Method.FRAME : Method.MOLD;
        for (var candidates : List.of(shores, PortalWorksite.dryCandidates(probe, feet, dryMethod, rejected, blocked))) {
            int count = 0;
            for (PortalWorksite plan : candidates) {
                var approach = reachable.get(plan.dock());
                if (approach == null || !tested.add(plan.site()) || !separate.test(plan)) continue;
                PortalSupply supply = PortalSupply.from(plan, probe, local, spent, failed);
                var priced = price(plan, stock, supply, report, Progress.NEW, null,
                    approach.distance(), probe, Stage.SCAN_SITE, Set.of());
                if (priced.betterThan(best)) best = priced;
                if (priced.quote.ready() && plan.method() == Method.SHORE
                        && plan.supports() <= ShoreWaterfall.GUIDE_BLOCKS + 1) return priced;
                if (++count == 4) break;
            }
        }
        // A cramped bank may lead to a usable pad around the corner. Price the same destination
        // now and on arrival, including the path back out after each fill or scoop.
        if (best.quote.ready() || !frame && report.stillLavaCount() + stock.lava() < 10) return best;
        int tried = 0;
        for (var entry : reachable.entrySet()) {
            if (entry.getValue().distance() < 2 || entry.getValue().distance() > 6) continue;
            var stand = entry.getKey();
            int neighbors = 0;
            for (var side : Direction.Type.HORIZONTAL)
                if (reachable.containsKey(stand.offset(side))) neighbors++;
            if (neighbors < 3) continue;
            var plans = PortalWorksite.dryCandidates(probe, stand, dryMethod, tested, blocked);
            for (var plan : plans) {
                var approach = reachable.get(plan.dock());
                if (approach == null || !tested.add(plan.site()) || !separate.test(plan)) continue;
                PortalSupply supply = PortalSupply.from(plan, probe, local, spent, failed);
                var priced = price(plan, stock, supply, report, Progress.NEW, null,
                    approach.distance(), probe, Stage.SCAN_SITE, Set.of());
                if (priced.betterThan(best)) best = priced;
                if (best.quote.ready()) return best;
                break;
            }
            if (++tried == 6) break;
        }
        if (!frame && !best.quote.validSite()) {
            var alternative = openings.near(feet).find(probe, local, reachable, stock, report,
                rejected, blocked, spent, failed, separate);
            if (alternative != null) return alternative;
        }
        return best;
    }
}
