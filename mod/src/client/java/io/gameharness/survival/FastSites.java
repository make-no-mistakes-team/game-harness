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
    private final boolean canInspect;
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
        // On a resumed visit the player can already be standing in a
        // portal. Looking out is possible, but it is never a route tile.
        boolean permitted = allowed.test(feet);
        boolean walk = permitted && safe(feet);
        var body = sight.remembered(feet);
        var head = sight.remembered(feet.up());
        var floor = sight.remembered(feet.down());
        canInspect = walk || permitted && shallow(floor, body, head) || body != null && body.isOf(Blocks.NETHER_PORTAL)
            && head != null && head.isOf(Blocks.NETHER_PORTAL)
            && floor != null && floor.isOf(Blocks.OBSIDIAN) && permitted
            && LavaSearch.safeColumn(sight, feet);
        if (!walk) return;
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

    // Supported still water permits a look only. Never include a wet
    // cell in the walk graph or assume that the water beside it is shallow.
    static boolean shallow(BlockState floor, BlockState body, BlockState head) {
        return Perception.isSolidSupport(floor) && body != null && body.isOf(Blocks.WATER)
            && body.getFluidState().isStill() && head != null && head.isAir();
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

    // At the end of a retreat a shooter can still be closing from
    // outside combat range. Only a witnessed wall across both rays is
    // worth moving to. Never walk closer to gain a firing angle.
    boolean screened(Vec3d pos, CombatPlanner.ThreatInfo shooter) {
        return ShieldRetreat.screened(pos, shooter, p -> SurvivalReflexes.isSolidWall(sight.remembered(p)));
    }

    BlockPos shelter(Vec3d pos, CombatPlanner.ThreatInfo shooter) {
        if (screened(pos, shooter)) return null;
        // The graph is breadth-first. Prefer the shortest reversible
        // escape on either side, with separation breaking ties.
        BlockPos best = null;
        double score = Double.NEGATIVE_INFINITY;
        for (var pad : ground) {
            if (pad.equals(feet) || !shelteredRoute(pos, pad, shooter)) continue;
            double gap = Math.hypot(pad.getX() + .5 - shooter.x(), pad.getZ() + .5 - shooter.z());
            double value = gap - 6 * pad.getManhattanDistance(feet);
            if (value > score) {
                best = pad;
                score = value;
            }
        }
        return best;
    }

    boolean shelteredRoute(Vec3d pos, BlockPos pad, CombatPlanner.ThreatInfo shooter) {
        if (!reaches(pad) || !screened(Vec3d.ofBottomCenter(pad), shooter)) return false;
        double gap = Math.hypot(pos.x - shooter.x(), pos.z - shooter.z());
        int length = 0;
        for (BlockPos p = pad; !p.equals(feet); p = previous.get(p)) {
            if (++length > 4 || Math.hypot(p.getX() + .5 - shooter.x(), p.getZ() + .5 - shooter.z())
                    < gap - .15) return false;
        }
        return true;
    }

    BlockPos pickup(Vec3d drop, boolean wet) {
        var cell = BlockPos.ofFloored(drop);
        if (!wet) return reaches(cell) ? cell : null;
        var water = sight.remembered(cell);
        if (water == null || !water.isOf(Blocks.WATER) || !water.getFluidState().isStill()) return null;
        for (var stand : ground) {
            if (!reaches(stand) || stand.getSquaredDistance(cell) != 1 || stand.getY() != cell.getY()) continue;
            if (drop.subtract(Vec3d.ofBottomCenter(stand)).horizontalLengthSquared() <= 1) return stand;
        }
        return null;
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

    // Keep the offer's baseline. Neither an isolated gap between rays nor
    // a refresh of a known surface is evidence of new terrain.
    record View(BlockPos origin, Direction side, BlockPos focus, List<BlockPos> unseen) {
        boolean repeats(View old) {
            if (focus.getSquaredDistance(old.focus) <= 16) return true;
            return origin.getSquaredDistance(old.origin) <= 144
                && (side == old.side || side == old.side.getOpposite());
        }
    }

    // Include lower ground. A known inlet below a bank does not become
    // unexplored merely because no ray sampled the air above it.
    private static final int LOW = -4;
    private boolean unknownColumn(BlockPos p) {
        for (int dy = 1; dy >= LOW; dy--)
            if (sight.getObserved(p.getX(), p.getY() + dy, p.getZ()) != null) return false;
        return true;
    }

    private boolean clear(BlockPos stand, Direction side, boolean directed) {
        for (int n = 1; n <= 6; n++) {
            var p = stand.offset(side, n);
            var head = sight.getObserved(p.up());
            if (head != null && !head.isAir()) return false;
            var body = sight.getObserved(p);
            if (body != null && body.blocksMovement()) return false;
            if (!directed) for (int dy = 0; dy >= LOW; dy--) {
                var cell = sight.getObserved(p.getX(), p.getY() + dy, p.getZ());
                if (cell == null) continue;
                if (!cell.getFluidState().isEmpty()) return false;
                if (Perception.isSolidSupport(cell)) break;
            }
        }
        return true;
    }

    // The survey fan samples several pitches across each bearing. Require
    // space for a patch of new terrain, then aim slightly below the horizon.
    private View survey(BlockPos stand, Direction side, boolean directed) {
        if (!clear(stand, side, directed)) return null;
        var unseen = new ArrayList<BlockPos>();
        var across = side.rotateYClockwise();
        int centre = 0;
        for (int n = 3; n <= 8; n++) {
            var ahead = stand.offset(side, n);
            for (int i = -1; i <= 1; i++) {
                var p = ahead.offset(across, i);
                if (!unknownColumn(p)) continue;
                unseen.add(p);
                if (i == 0) centre++;
            }
        }
        if (unseen.size() < (directed ? 4 : 9) || !directed && centre < 3) return null;
        return new View(feet, side, stand.offset(side, 6), List.copyOf(unseen));
    }

    // A one-tile landing may have no route at all. Look down past an
    // exposed edge, across a step or along an open approach. Head-height
    // rays through air do not establish the floor. Never step to find out.
    Option inspection(Direction side) {
        if (!canInspect) return null;
        BlockPos near = feet.offset(side);
        var body = sight.remembered(near);
        var floor = sight.remembered(near.down());
        if (body == null || !air(near.up())) return null;
        boolean rise = Perception.isSolidSupport(body) && air(near.up(2));
        boolean drop = body.isAir() && floor != null && floor.isAir();
        if (!rise && !drop && !dry(floor, body, sight.remembered(near.up()))) return null;
        int first = drop ? 1 : 2;
        var unseen = new ArrayList<BlockPos>();
        for (int n = first; n < first + 3; n++) {
            var p = feet.offset(side, n).up(rise ? 1 : 0);
            var head = sight.remembered(p.up());
            var low = sight.remembered(p);
            if (head != null && !head.isAir() || low != null && !low.isAir()) break;
            for (int i = -1; i <= 1; i++) {
                var column = p.offset(side.rotateYClockwise(), i);
                boolean uncertain = false;
                for (int y = 1; y >= LOW; y--) {
                    var cell = sight.remembered(column.up(y));
                    if (cell == null) uncertain |= y < 0;
                    else if (!cell.isAir()) {
                        if (i == 0 && (Perception.isHazardBlock(cell) || !cell.getFluidState().isEmpty())) return null;
                        uncertain = false;
                        break;
                    }
                }
                if (uncertain) unseen.add(column);
            }
        }
        var centre = feet.offset(side, first + 1).up(rise ? 1 : 0);
        if (unseen.size() < 4 || !unseen.contains(centre)) return null;
        var focus = centre.down(drop ? 2 : 1);
        String reason = "Check " + side.asString() + (drop ? " below the edge for a landing"
            : rise ? " beyond the step for a way out" : " for ground along the open approach");
        return new Option(TaskKind.EXPLORE, "footing", feet, feet,
            new View(feet, side, focus, List.copyOf(unseen)), null, null, null, -1, reason, 24);
    }

    // A fan through open air may already have sampled every head-height
    // cell. The floor, including a possible bank beyond water, can still
    // be unknown. Save only columns where no terrain has been witnessed.
    private boolean unresolved(BlockPos p) {
        boolean missing = false;
        for (int dy = 1; dy >= LOW; dy--) {
            var cell = sight.getObserved(p.getX(), p.getY() + dy, p.getZ());
            if (cell == null) missing |= dy < 0;
            else if (!cell.isAir()) return false;
        }
        return missing;
    }

    private Option prospect(BlockPos stand, Direction side, BlockPos toward) {
        boolean water = false;
        var across = side.rotateYClockwise();
        var unknown = new ArrayList<BlockPos>();
        int centre = 0;
        for (int n = 1; n <= 18; n++) {
            var at = stand.offset(side, n);
            var head = sight.remembered(at.up());
            var body = sight.remembered(at);
            if (head != null && !head.isAir() || body != null && !body.isAir() && !body.isOf(Blocks.WATER)) break;
            if (n == 1 && head == null) break;
            var floor = sight.remembered(at.down());
            if (body != null && body.isOf(Blocks.WATER) || floor != null && floor.isOf(Blocks.WATER)) water = true;
            if (n < 3) continue;
            for (int i = -1; i <= 1; i++) {
                var p = at.offset(across, i);
                if (!unresolved(p)) continue;
                if (i == 0) centre++;
                unknown.add(p);
            }
            if (unknown.size() >= 7 && centre >= 2) {
                var focus = at.offset(side, -1).down();
                String reason = "Check " + side.asString() + (water
                    ? " beyond visible water for another bank" : " for a way onward beyond the observed floor");
                return new Option(TaskKind.EXPLORE, water ? "bank_view" : "route_view", stand, stand,
                    new View(feet, side, focus, List.copyOf(unknown)), toward, null, null, -1, reason, 65);
            }
            if (!water && n >= 9) break;
            if (n % 5 == 2) { unknown.clear(); centre = 0; }
        }
        return null;
    }

    // When the direct approach ends at a witnessed obstruction, a dry
    // flank that regains the course can be useful even on known terrain.
    private boolean bypass(BlockPos from, BlockPos stand, Direction side, BlockPos target) {
        if (target == null || from.equals(stand)) return false;
        int dx = target.getX() - from.getX(), dz = target.getZ() - from.getZ();
        double distance = Math.hypot(dx, dz);
        if (distance < 6 || side.getOffsetX() * dx + side.getOffsetZ() * dz < distance * .7
                || distance - Math.hypot(target.getX() - stand.getX(), target.getZ() - stand.getZ()) < 2.5
                || !safe(stand.offset(side))) return false;
        for (int n = 1; n <= 3; n++) {
            var direct = from.offset(side, n);
            var body = sight.remembered(direct);
            var floor = sight.remembered(direct.down());
            if (body != null && (body.blocksMovement() || body.isOf(Blocks.WATER))
                    || floor != null && floor.isOf(Blocks.WATER)) return true;
        }
        return false;
    }

    record Departures(Option best, Option onlyWalk) {}

    Option onward(FastWork.Route route, Vec3d look, boolean walk, Predicate<Option> approved) {
        return departures(route, look, walk, approved).best();
    }

    Departures departures(FastWork.Route route, Vec3d look, boolean walk, Predicate<Option> approved) {
        if (!canInspect || !route.canScout()) return new Departures(null, null);
        var target = route.toward();
        double dx = target == null ? 0 : target.getX() - feet.getX();
        double dz = target == null ? 0 : target.getZ() - feet.getZ();
        double distance = Math.hypot(dx, dz);
        boolean directed = distance > 4;
        Option best = null;
        Option bestWalk = null;
        BlockPos first = null;
        boolean different = false;
        double walkScore = Double.NEGATIVE_INFINITY;
        double score = Double.NEGATIVE_INFINITY;
        for (BlockPos stand : walk && !ground.isEmpty() ? ground : List.of(feet)) {
            int x = stand.getX() - feet.getX(), z = stand.getZ() - feet.getZ();
            double range = Math.hypot(x, z);
            if (range > 0 && (range < 2 || directed && x * dx + z * dz < -distance)) continue;
            for (var side : Direction.Type.HORIZONTAL) {
                int east = side.getOffsetX(), south = side.getOffsetZ();
                double facing = look.x * east + look.z * south;
                double progress = directed ? (dx * east + dz * south) / distance : facing;
                if (directed && progress < -.1 || x * east + z * south < 0) continue;
                boolean flank = walk && !"completed".equals(route.receipt().outcome())
                    && bypass(feet, stand, side, target);
                if (!flank && (range == 0 && facing > .91 || range > 0
                        && step(stand).getManhattanDistance(stand) >= feet.getManhattanDistance(stand))) continue;
                var option = flank ? new Option(TaskKind.EXPLORE, "dry_flank", stand, stand,
                    new View(feet, side, stand.offset(side), List.of()), target, null, null, -1,
                    "Use a witnessed dry detour around the blocked approach", 60)
                    : prospect(stand, side, target);
                if (option == null) continue;
                double value = progress * 5 + (flank ? 12 : "bank_view".equals(option.target()) ? 5 : 0)
                    + (range > 0 ? 2 - range * .2 : 0);
                if (!approved.test(option)) continue;
                if (range > 0) {
                    // Several viewpoints beyond the same step do not
                    // force another tactical round trip at the junction.
                    var step = step(stand);
                    if (first == null) first = step;
                    else if (!first.equals(step)) different = true;
                    if (value > walkScore) {
                        bestWalk = option;
                        walkScore = value;
                    }
                }
                if (value > score) {
                    score = value;
                    best = option;
                }
            }
        }
        return new Departures(best, different ? null : bestWalk);
    }

    boolean onwardLive(Option o) {
        var v = o.survey();
        if (o.stationary()) {
            if (!canInspect || !feet.equals(o.stand())) return false;
        } else {
            if (!reaches(o.stand())) return false;
            if (!feet.equals(o.stand())) {
                int along = (o.stand().getX() - v.origin().getX()) * (o.stand().getX() - feet.getX())
                    + (o.stand().getZ() - v.origin().getZ()) * (o.stand().getZ() - feet.getZ());
                if (along <= 0) return false;
            }
        }
        if ("dry_flank".equals(o.target())) return bypass(v.origin(), o.stand(), v.side(), o.anchor());
        if (!feet.equals(o.stand()) && step(o.stand()).getManhattanDistance(o.stand())
                >= feet.getManhattanDistance(o.stand())) return false;
        var current = prospect(o.stand(), v.side(), o.anchor());
        return !revealed(o) && current != null && current.target().equals(o.target())
            && current.focus().getSquaredDistance(v.focus()) <= 4;
    }

    private boolean air(BlockPos p) {
        var state = sight.remembered(p);
        return state != null && state.isAir();
    }

    boolean revealed(Option o) {
        int terrain = 0;
        for (var p : o.survey().unseen()) {
            for (int y = 1; y >= LOW; y--) {
                var state = sight.remembered(p.up(y));
                if (state == null || state.isAir()) continue;
                if (!state.getFluidState().isEmpty() || state.isIn(BlockTags.LOGS)
                        || Perception.isHazardBlock(state)) return true;
                if (Perception.isSolidSupport(state)) {
                    if (++terrain >= 2) return true;
                    break;
                }
            }
        }
        return false;
    }

    // A reply takes several ticks. Give an advancing local scout room
    // to approach the view while waiting, without offering a U-turn.
    boolean ahead(Option o, Vec3d motion, boolean publishing) {
        if (!o.view() || o.anchor() != null && !o.routeView() || motion.horizontalLengthSquared() < .0025) return true;
        double along = (o.stand().getX() - feet.getX()) * motion.x + (o.stand().getZ() - feet.getZ()) * motion.z;
        return publishing ? along >= 3 * motion.horizontalLength() : along > 0 || o.stand().equals(feet);
    }

    // A voluntary scout may pass the stand while a choice is in flight.
    // Reject it before taking the controls, even if a return path exists.
    boolean visibleGap(Option o) {
        BlockPos stand = o.stand(), origin = o.survey().origin();
        if (!reaches(stand)) return false;
        if (!feet.equals(stand)) {
            int along = (stand.getX() - origin.getX()) * (stand.getX() - feet.getX())
                + (stand.getZ() - origin.getZ()) * (stand.getZ() - feet.getZ());
            if (along <= 0 || step(stand).getManhattanDistance(stand) >= feet.getManhattanDistance(stand)) return false;
        }
        return !revealed(o) && survey(stand, o.survey().side(), o.anchor() != null) != null;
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
                if (range == 0) {
                    if (sound ? facing > .88 : facing > .45 || !reaches(feet.offset(side, 2))) continue;
                } else if (range < 3 || forward < range * .55
                        || step(stand).getManhattanDistance(stand) >= feet.getManhattanDistance(stand)) continue;
                var ahead = stand.offset(side, 6);
                boolean opening = passage != null && passage.getSquaredDistance(ahead) <= 16
                    && passage.getSquaredDistance(stand) < passage.getSquaredDistance(feet);
                boolean rim = bank != null && bank.getSquaredDistance(ahead) <= 16
                    && bank.getSquaredDistance(stand) < bank.getSquaredDistance(feet)
                    && Math.hypot(bank.getX() - stand.getX(), bank.getZ() - stand.getZ()) >= 3;
                boolean directed = sound || opening || rim;
                if (!directed && facing < -.2) continue;
                var view = survey(stand, side, directed);
                if (view == null) continue;
                double value = (sound ? 20 : 0) + (rim ? 15 : 0) + (opening ? 12 : 0)
                    + view.unseen().size() * .5 + range * .5 - facing;
                if (value <= score) continue;
                String target = sound ? cue == lava ? "lava_bearing" : "water_bearing" : rim ? "lava_bank"
                    : opening ? "opening" : "viewpoint";
                BlockPos anchor = sound ? cue.heardAt() : rim ? bank : opening ? passage : null;
                String reason = sound ? "Fresh view along a recent fluid sound" : rim ? "Inspect a bank from dry ground" : opening
                    ? "Check beyond a witnessed opening" : "Survey unobserved ground from a dry approach";
                var option = new Option(TaskKind.EXPLORE, target, stand, stand, view, anchor, null, null, -1, reason, 70);
                if (approved.test(option)) {
                    score = value;
                    best = option;
                }
            }
        }
        return best;
    }
}
