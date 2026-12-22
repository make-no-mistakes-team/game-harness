package io.gameharness.survival;

import io.gameharness.survival.FastWork.Option;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A small reversible walk on witnessed ground. No excavation, placement,
 * jumps, drops or guessed cells. An unknown cell can only be a look target. */
final class FastSites {
    record Needs(boolean stone, boolean wood, boolean food, boolean lava, boolean water) {
        static Needs from(Task intent, int stone, int logs, int planks, int sticks, int meals, int hunger, float health) {
            boolean rock = false, timber = false, lava = false, water = false;
            boolean food = meals == 0 && (hunger < 18 || health < 18);
            if (intent != null) switch (intent.kind()) {
                case MINE_STONE -> rock = stone < intent.count();
                case GATHER_WOOD -> timber = logs < intent.count();
                case GATHER_FOOD -> food |= meals < Math.min(3, intent.count());
                case FILL_WATER -> water = true;
                case CAST_PORTAL -> lava = !"frame".equals(intent.target());
                case EXPLORE, EXPLORE_CAVE -> lava = SurfaceSurvey.lava(intent.target());
                case CRAFT -> {
                    var recipe = TaskRunner.parseRecipe(intent.target());
                    if (recipe != null) {
                        rock = stone < TaskPolicy.ingredientCount(recipe.rows, 'r');
                        int boards = TaskPolicy.ingredientCount(recipe.rows, 'p');
                        if (TaskPolicy.ingredientCount(recipe.rows, 's') > sticks) boards += 2;
                        timber = planks + logs * 4 < boards;
                    }
                }
                default -> { }
            }
            return new Needs(rock, timber, food, lava, water);
        }
    }

    private static final int RANGE = 6;
    private final BlockPos feet;
    private final Perception sight;
    private final Map<BlockPos, BlockPos> previous = new HashMap<>();
    private final List<BlockPos> ground = new ArrayList<>();

    static boolean dry(BlockState floor, BlockState body, BlockState head) {
        return Perception.isSolidSupport(floor) && Pathfinder.dry(body) && Pathfinder.dry(head)
            && !portal(body) && !portal(head) && !portal(floor)
            && !floor.isIn(BlockTags.LEAVES) && !floor.isOf(Blocks.ICE) && !floor.isOf(Blocks.PACKED_ICE)
            && !floor.isOf(Blocks.BLUE_ICE);
    }

    private static boolean portal(BlockState state) {
        return state.isOf(Blocks.NETHER_PORTAL) || state.isOf(Blocks.END_PORTAL) || state.isOf(Blocks.END_GATEWAY);
    }

    FastSites(Perception sight, BlockPos feet, Predicate<BlockPos> allowed) {
        this.sight = sight;
        this.feet = feet;
        if (!safe(feet) || !allowed.test(feet)) return;
        ground.add(feet);
        previous.put(feet, feet);
        int start = 0;
        for (int step = 0; step < RANGE && start < ground.size(); step++) {
            int end = ground.size();
            for (; start < end; start++) {
                BlockPos from = ground.get(start);
                for (var side : Direction.Type.HORIZONTAL) {
                    BlockPos next = from.offset(side);
                    if (previous.containsKey(next) || !safe(next) || !allowed.test(next)) continue;
                    ground.add(next);
                    previous.put(next, from);
                }
            }
        }
    }

    private boolean safe(BlockPos p) {
        return dry(sight.remembered(p.down()), sight.remembered(p), sight.remembered(p.up()))
            && LavaSearch.safeColumn(sight, p);
    }

    boolean reaches(BlockPos stand) { return ground.size() > 1 && previous.containsKey(stand); }

    BlockPos step(BlockPos stand) {
        if (!reaches(stand)) return null;
        while (!previous.get(stand).equals(feet)) stand = previous.get(stand);
        return stand;
    }

    static boolean usableTool(ItemStack tool, BlockState block) {
        if (tool.isDamageable() && tool.getMaxDamage() - tool.getDamage() <= 3) return false;
        if (block.isOf(Blocks.STONE)) return tool.isIn(ItemTags.PICKAXES) && tool.isSuitableFor(block);
        return block.isIn(BlockTags.LOGS) && (!tool.isDamageable() || tool.isIn(ItemTags.AXES));
    }

    static boolean equipped(Inventory pack, int selected, BlockState block) {
        int slot = Motor.miningSlot(pack, selected, block, block.getHardness(null, BlockPos.ORIGIN), false);
        return slot >= 0 && usableTool(pack.getStack(slot), block);
    }

    // Only the lowest exposed face beside a dry stance, with a known
    // floor for the drop. Never remove the player's tread or a ceiling.
    Option resource(Needs need, BlockPos stand, BlockPos p) {
        if (!reaches(stand) || stand.getY() != p.getY() || stand.getSquaredDistance(p) != 1) return null;
        var block = sight.remembered(p);
        var below = sight.remembered(p.down());
        var above = sight.remembered(p.up());
        if (block == null || !Perception.isSolidSupport(below) || above == null
                || sight.isNearKnownFluidAboveOrSide(p.getX(), p.getY(), p.getZ())) return null;
        if (need.food && block.isOf(Blocks.SWEET_BERRY_BUSH) && Perception.ripeForage(block))
            return new Option(TaskKind.GATHER_FOOD, "sweet_berries", p, stand, null, null, block,
                Items.SWEET_BERRIES, -1, "Ripe berries beside dry ground", 70);
        if (need.stone && block.isOf(Blocks.STONE) && (above.isOf(Blocks.STONE) || Pathfinder.dry(above)))
            return new Option(TaskKind.MINE_STONE, "stone", p, stand, null, null, block,
                Items.COBBLESTONE, -1, "Exposed stone for a recent shortfall", 95);
        if (need.wood && block.isIn(BlockTags.LOGS) && below.isIn(BlockTags.DIRT)
                && above.isOf(block.getBlock()) && block.getFluidState().isEmpty())
            return new Option(TaskKind.GATHER_WOOD, "logs", p, stand, null, null, block,
                block.getBlock().asItem(), -1, "Grounded trunk for a recent shortfall", 110);
        return null;
    }

    void resources(Needs need, List<Option> options, Predicate<Option> approved) {
        if (!need.food && !need.stone && !need.wood) return;
        for (var stand : ground) {
            if (stand.getSquaredDistance(feet) > 16) continue;
            for (var side : Direction.Type.HORIZONTAL) {
                Option candidate = resource(need, stand, stand.offset(side));
                if (candidate == null || options.stream().anyMatch(o -> o.kind() == candidate.kind())) continue;
                if (approved.test(candidate)) options.add(candidate);
            }
        }
    }

    private BlockPos unknown(BlockPos stand, Direction side) {
        for (int n = 1; n <= 6; n++) {
            var point = stand.up().offset(side, n);
            var state = sight.remembered(point);
            if (state == null) return point;
            if (!Pathfinder.dry(state)) return null;
        }
        return null;
    }

    // A sight line still has to be acquired from the intended stance.
    // Avoid walking toward an old point whose missing cells are now known.
    boolean visibleGap(Option o) {
        if (!reaches(o.stand()) || sight.getObserved(o.focus()) != null) return false;
        for (var side : Direction.Type.HORIZONTAL)
            if (o.focus().equals(unknown(o.stand(), side))) return true;
        return false;
    }

    boolean stillUseful(Option o, Needs need, int tick) {
        if (!visibleGap(o)) return false;
        if (o.anchor() == null) return true;
        if ("lava_bank".equals(o.target())) return need.lava && sight.observedLava().contains(o.anchor())
            && sight.witnessedSince(o.anchor(), tick - 240);
        if ("opening".equals(o.target())) return Pathfinder.dry(sight.remembered(o.anchor()))
            && sight.observedCaveSights().stream().anyMatch(c -> c.pos().equals(o.anchor()) && tick - c.tick() <= 240);
        List<? extends Perception.Hearing> cues = need.lava && "lava_bearing".equals(o.target())
            ? sight.recentLavaSounds(feet, tick) : need.water && "water_bearing".equals(o.target())
                ? sight.recentWaterSounds(feet, tick) : List.of();
        return cues.stream().anyMatch(c -> tick - c.cue().tick() <= 120 && c.heardAt().equals(o.anchor())
            && c.alongBearing(o.focus()) > c.alongBearing(o.stand()) && (!(c instanceof LavaSearch.Sound s) || !s.explainedBy(sight)));
    }

    Option view(Needs need, int tick, Vec3d look, Predicate<Option> approved) {
        if (ground.size() < 2) return null;
        var lava = need.lava ? sight.recentLavaSound(feet, tick) : null;
        var water = need.water ? sight.recentWaterSounds(feet, tick) : List.<Perception.WaterSound>of();
        Perception.Hearing cue = lava != null && !lava.explainedBy(sight) ? lava : water.isEmpty() ? null : water.getFirst();
        if (cue != null && tick - cue.cue().tick() > 120) cue = null;
        var bank = need.lava ? sight.nearestObserved(sight.observedLava(), feet, 12, null) : null;
        if (bank != null && !sight.witnessedSince(bank, tick - 240)) bank = null;
        BlockPos passage = null;
        for (var opening : sight.observedCaveSights()) {
            if (tick - opening.tick() > 240 || opening.pos().getSquaredDistance(feet) > 144
                    || !Pathfinder.dry(sight.remembered(opening.pos()))) continue;
            if (passage == null || opening.pos().getSquaredDistance(feet) < passage.getSquaredDistance(feet))
                passage = opening.pos();
        }
        Option best = null;
        double score = Double.NEGATIVE_INFINITY;
        for (var stand : ground) {
            double range = Math.sqrt(stand.getSquaredDistance(feet));
            for (var side : Direction.Type.HORIZONTAL) {
                double east = side.getOffsetX(), south = side.getOffsetZ();
                double facing = east * look.x + south * look.z;
                double forward = (stand.getX() - feet.getX()) * east + (stand.getZ() - feet.getZ()) * south;
                boolean sound = cue != null && east * Math.cos(cue.cue().bearingRad()) + south * Math.sin(cue.cue().bearingRad()) > .7;
                if (range == 0 ? !sound || facing > .88 : range < 3 || forward < range * .55) continue;
                BlockPos gap = unknown(stand, side);
                if (gap == null || sight.getObserved(gap) != null) continue;
                boolean opening = passage != null && passage.getSquaredDistance(gap) <= 16
                    && passage.getSquaredDistance(stand) < passage.getSquaredDistance(feet);
                boolean rim = bank != null && bank.getSquaredDistance(gap) <= 16
                    && bank.getSquaredDistance(stand) < bank.getSquaredDistance(feet)
                    && Math.hypot(bank.getX() - stand.getX(), bank.getZ() - stand.getZ()) >= 3;
                double value = (sound ? 20 : 0) + (rim ? 15 : 0) + (opening ? 12 : 0) + range + facing;
                if (value <= score) continue;
                String target = sound ? cue == lava ? "lava_bearing" : "water_bearing" : rim ? "lava_bank"
                    : opening ? "opening" : "viewpoint";
                BlockPos anchor = sound ? cue.heardAt() : rim ? bank : opening ? passage : null;
                String reason = sound ? "Fresh view along a recent fluid sound" : rim ? "Inspect a bank from dry ground" : opening
                    ? "Check beyond a witnessed opening" : "Look beyond the observed dry approach";
                var option = new Option(TaskKind.EXPLORE, target, stand, stand, gap, anchor, null, null, -1, reason, 70);
                if (approved.test(option)) {
                    score = value;
                    best = option;
                }
            }
        }
        return best;
    }
}
