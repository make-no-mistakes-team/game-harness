package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.function.BooleanSupplier;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;

/** One step of the local player's plan, valid only for the current pack and survey.
 * A craft or a pickup must be followed by a fresh price before authorizing a cast. */
record PortalKit(TaskKind kind, String target, int count, PortalWorksite quarryBank) {
    static final PortalKit CAST = new PortalKit(TaskKind.CAST_PORTAL, "shore", 1, null);

    static boolean searching(Task task, boolean model, String goal) {
        if (model || !"nether_portal".equals(goal) || !"local".equals(task.source())) return false;
        if (task.kind() == TaskKind.EXPLORE_CAVE) return SurfaceSurvey.lava(task.target());
        return task.kind() == TaskKind.EXPLORE && (SurfaceSurvey.lava(task.target())
            || "seek:underground:lava approach".equals(task.target()) || "surface".equals(task.target()));
    }

    /** Don't quarry a surveyed foundation, its flank walls or the return tread. */
    static boolean outside(PortalWorksite bank, BlockPos p) {
        var site = bank.site();
        var delta = p.subtract(site.a0());
        int across = delta.getX() * site.along().getOffsetX() + delta.getZ() * site.along().getOffsetZ();
        int depth = delta.getX() * site.shore().getOffsetX() + delta.getZ() * site.shore().getOffsetZ();
        return across < -1 || across > 4 || depth < -1 || depth > 2
            || delta.getY() < -2 || delta.getY() > 3;
    }

    static PortalKit next(PortalSurvey survey, PlayerInventory pack, BooleanSupplier craft, BooleanSupplier quarry) {
        var quote = survey.quote();
        if (PortalOptions.startable(quote)) return CAST;
        var repair = survey.repair();
        if (repair == null) return null;
        int missing = quote.missingSupports();
        // Quarrying the missing blocks also consumes durability. Reserve
        // the uses priced for the mold before assigning those cuts.
        var stock = PortalSurvey.Stock.carried(pack);
        if (quote.needPick() || stock.pickUses() < repair.cuts() + missing) {
            if (!craft.getAsBoolean() || stock.supports() - 3 < repair.supports() && !quarry.getAsBoolean()) return null;
            return new PortalKit(TaskKind.CRAFT, "stone_pickaxe", pack.count(Items.STONE_PICKAXE) + 1, null);
        }
        int stone = pack.count(Items.COBBLESTONE) + pack.count(Items.COBBLED_DEEPSLATE) + pack.count(Items.BLACKSTONE);
        return missing > 0 && quarry.getAsBoolean()
            ? new PortalKit(TaskKind.MINE_STONE, "stone", stone + missing, survey.work()) : null;
    }
}
