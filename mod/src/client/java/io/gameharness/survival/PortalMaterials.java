package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.CellProbe;
import io.gameharness.survival.PortalCaster.Stage;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.block.BlockState;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;

/** Remaining physical work. Temporary placements are not permanent credits. */
final class PortalMaterials {
    record Pick(Item item, int uses) {}
    record Demand(int supports, int cuts, String toolProblem, boolean stoneSpare) {}

    private final List<BlockState> hard = new ArrayList<>();
    private int cuts;

    private void cut(CellProbe probe, BlockPos p) {
        BlockState state = probe.observed(p);
        if (state == null) {
            // Reserve a basic use for a covered threshold until it is exposed.
            if (probe.unknown(p) || probe.isSolid(p)) cuts++;
        } else if (state.isToolRequired()) {
            cuts++;
            hard.add(state);
        }
    }

    /** Vanilla pickaxes have nested harvest tiers. Assign the least capable
     * suitable pick first so a stricter cut cannot borrow its last use twice. */
    private String shortage(PortalSurvey.Stock stock) {
        if (stock.pickUses() < cuts) return "need a pickaxe with at least " + cuts + " uses";
        if (stock.picks().isEmpty()) return null;
        if (hard.isEmpty()) return null;
        int[] left = stock.picks().stream().mapToInt(Pick::uses).toArray();
        var tools = stock.picks().stream().map(p -> new ItemStack(p.item())).toList();
        for (var state : hard) {
            int best = -1;
            for (int i = 0; i < left.length; i++) {
                var item = stock.picks().get(i).item();
                if (left[i] <= 0 || !tools.get(i).isSuitableFor(state)) continue;
                if (best < 0 || TaskRunner.pickaxeTier(item) < TaskRunner.pickaxeTier(stock.picks().get(best).item()))
                    best = i;
            }
            if (best < 0) return "need a suitable pickaxe for "
                + net.minecraft.registry.Registries.BLOCK.getId(state.getBlock()).getPath();
            left[best]--;
        }
        return null;
    }

    static Demand remaining(PortalWorksite work, CellProbe probe, Stage stage, Set<BlockPos> paid,
                            PortalSurvey.Stock stock, PortalSurvey.Progress progress) {
        var site = work.site();
        var estimate = new PortalMaterials();
        boolean preparing = stage.ordinal() <= Stage.CLEAR_BANK.ordinal();
        if (preparing) for (var cell : work.clear()) {
            if (probe.isClearableDryBlock(cell)) estimate.cut(probe, cell);
        }
        int supports = Math.max(0, work.supports() - progress.supports());
        if (work.method() == Method.FRAME) {
            for (var p : site.allFrameCells()) {
                if (!paid.contains(p) && (p.getY() < site.a0().getY() || work.dockOverride() != null && probe.isSolid(p)))
                    estimate.cut(probe, p);
            }
        } else if (stage.ordinal() >= Stage.WATERFALL_SUPPORTS.ordinal()) {
            supports = 0;
            var fall = new ShoreWaterfall(site);
            if (stage.ordinal() <= Stage.CAST_WATERFALL.ordinal()
                    || stage == Stage.RECOVER_WATERFALL && PortalGuide.afterWater(fall, paid) == Stage.WATERFALL_SUPPORTS) {
                for (var p : fall.supports()) if (!probe.isGuideSupport(p)) supports++;
                for (var lip : List.of(site.waterFoot0(), site.waterFoot1())) if (!probe.isGuideSupport(lip)) supports++;
            }
        } else if (work.method() == Method.MOLD) {
            // Four surface caps and the two blocks below the central caps.
            for (var p : List.of(site.a0(), site.a1(), site.a2(), site.a3(), site.a1().down(), site.a2().down())) {
                if (!paid.contains(p)) estimate.cut(probe, p);
            }
        } else {
            // Retain the shore reserve for divider, pit and trench operations.
            if (preparing) estimate.cuts += 8;
            else if (progress.needsCuts() && stage != Stage.RECLAIM_TRENCH) estimate.cuts++;
        }
        var problem = estimate.shortage(stock);
        boolean spare = false;
        if (problem != null && work.method() != Method.FRAME) {
            // Extra durability alone cannot fund a cut that needs a higher tool tier.
            var picks = new ArrayList<>(stock.picks());
            int uses = new ItemStack(Items.STONE_PICKAXE).getMaxDamage();
            picks.add(new Pick(Items.STONE_PICKAXE, uses));
            var added = new PortalSurvey.Stock(stock.supports(), stock.obsidian(), stock.lava(),
                stock.water(), stock.empty(), stock.igniter(), stock.pickUses() + uses, picks);
            spare = estimate.shortage(added) == null;
        }
        return new Demand(supports, estimate.cuts, problem, spare);
    }
}
