package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.Inventory;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Compare exposed ore from ordinary observations without planning edits or inferring missing cells. */
final class OreDeposits {
    static final int SAMPLE = 96;
    private static final int WALK_LIMIT = 12;
    private static final int UNKNOWN = Integer.MAX_VALUE;
    private final Perception sight;
    private final Vec3d position;
    private final BlockPos feet;
    private final Predicate<BlockPos> protectedCell;
    private final Map<BlockPos, Integer> walk = new HashMap<>();
    private boolean checked;

    OreDeposits(Perception sight, Vec3d position, boolean grounded, Predicate<BlockPos> protectedCell) {
        this.sight = sight;
        this.position = position;
        this.feet = BlockPos.ofFloored(position);
        this.protectedCell = protectedCell;
        checked = !grounded;
    }

    private record Site(BlockPos pos, int steps, int seen) {}

    /** Player only can propose the same coordinates on the very next
     * tick, even when a different deposit is still available. */
    static final class Retries {
        private record Recent(Refusal refusal, int until) {}
        private final java.util.LinkedHashMap<BlockPos, Recent> recent = new java.util.LinkedHashMap<>();

        void clear() { recent.clear(); }

        void remember(List<Refusal> declines, int until) {
            for (var miss : declines) recent.putLast(miss.site(), new Recent(miss, until));
            while (recent.size() > 16) recent.pollFirstEntry();
        }

        boolean repeated(BlockPos site, int tick, Predicate<Refusal> unchanged) {
            var old = recent.get(site);
            return old != null && tick < old.until() && unchanged.test(old.refusal());
        }
    }

    // Keep an approach refusal separate from the resource index. Seeing
    // the same wall again does not open it. A better kit, a newly opened
    // face or a different working stance can justify a new approach.
    record Refusal(BlockPos site, BlockPos from, BlockState material, int openings, int pickTier, int blocks) {
        private static int openings(Perception sight, BlockPos site) {
            int sides = 0;
            for (var side : Direction.values())
                if (Pathfinder.dry(sight.remembered(site.offset(side)))) sides |= 1 << side.ordinal();
            return sides;
        }

        static List<Refusal> after(Perception sight, MiningFace.Pursuit pursuit, BlockPos requested,
                                   BlockPos target, BlockPos feet, int tier, int blocks) {
            var sites = new LinkedHashSet<BlockPos>();
            if (target != null) sites.add(target);
            if (pursuit.site(requested) != null) sites.add(pursuit.site(requested));
            sites.addAll(pursuit.declinedFaces());
            return sites.stream().limit(16).map(p -> new Refusal(p, feet.toImmutable(),
                sight.remembered(p), openings(sight, p), tier, blocks)).toList();
        }

        boolean holds(Perception sight, BlockPos feet, int tier, int scaffolds) {
            if (material != sight.remembered(site) || tier > pickTier || scaffolds > blocks
                    || (openings(sight, site) & ~openings) != 0) return false;
            return feet.equals(from) || !Pathfinder.dry(sight.remembered(feet))
                || !Pathfinder.dry(sight.remembered(feet.up()))
                || !Perception.isSolidSupport(sight.remembered(feet.down()))
                || sight.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ())
                || Pathfinder.isAdjacentToOpenLavaDrop(sight, feet.getX(), feet.getY(), feet.getZ())
                || !MiningFace.pickupReach(site, sight, feet.getX(), feet.getY(), feet.getZ());
        }
    }

    // Discovery only needs a witnessed face. An authorized nearby trip
    // compares actual candidates, preferring a known approach if there is
    // a choice. A sparse map is not evidence that a site is inaccessible.
    BlockPos prospect(Perception.OreKind kind, boolean nearby, Set<BlockPos> skip, Predicate<BlockPos> available) {
        return prospect(kind, nearby ? 16 : Perception.MAX_ORE_TARGET_DIST, nearby, skip, available);
    }

    BlockPos fuel(boolean close, Set<BlockPos> skip, Predicate<BlockPos> available) {
        return prospect(Perception.OreKind.COAL, close ? 22 : Perception.MAX_ORE_TARGET_DIST, true, skip,
            p -> (!close || feet.getSquaredDistance(p) < 22 * 22) && available.test(p));
    }

    private BlockPos prospect(Perception.OreKind kind, double radius, boolean compareWalks, Set<BlockPos> skip,
                              Predicate<BlockPos> available) {
        BlockPos best = null;
        int steps = -1;
        for (var p : sight.nearestOreTargets(kind, feet, SAMPLE, skip, radius)) {
            if ((!sight.isDiagnosticRevealOres() && !exposed(kind, p)) || !available.test(p)) continue;
            if (!compareWalks || sight.isDiagnosticRevealOres()) return p;
            if (best == null) {
                best = p;
                continue;
            }
            if (steps < 0) steps = approach(best);
            int distance = approach(p);
            if (distance < steps) {
                best = p;
                steps = distance;
            }
            if (steps == 0) break;
        }
        return best;
    }

    JsonObject describe(Perception.OreKind kind, List<BlockPos> nearest, Inventory pack,
                        Predicate<BlockPos> available) {
        var result = new JsonObject();
        result.addProperty("pickUses", suitableUses(kind, pack));
        var sites = new JsonArray();
        result.add("sites", sites);
        var remaining = new HashSet<BlockPos>();
        for (var p : nearest) if (exposed(kind, p) && available.test(p)) remaining.add(p);

        // Use the same face, edge and corner adjacency as MiningFace.connected.
        // Only a witnessed exposed cell can join two groups.
        var groups = new ArrayList<Site>();
        var queue = new ArrayDeque<BlockPos>();
        for (var seed : nearest) {
            if (!remaining.remove(seed)) continue;
            queue.add(seed);
            int seen = 0, steps = UNKNOWN;
            var best = seed;
            while (!queue.isEmpty()) {
                var member = queue.removeFirst();
                seen++;
                int distance = approach(member);
                if (distance < steps || distance == steps && closer(member, best)) {
                    best = member;
                    steps = distance;
                }
                for (BlockPos p : BlockPos.iterate(member.add(-1, -1, -1), member.add(1, 1, 1)))
                    if (remaining.remove(p)) queue.add(p.toImmutable());
            }
            groups.add(new Site(best, steps, seen));
        }
        groups.sort(Comparator.comparingInt(Site::steps)
            .thenComparingDouble(site -> site.pos().getSquaredDistance(feet)).thenComparing(Site::pos));
        for (var site : groups) {
            if (sites.size() == 3) break;
            var p = site.pos();
            var out = new JsonObject();
            var pos = new JsonArray(3);
            pos.add(p.getX());
            pos.add(p.getY());
            pos.add(p.getZ());
            out.add("pos", pos);
            out.addProperty("dist", Math.round(Math.sqrt(p.getSquaredDistance(feet))));
            out.addProperty("dy", p.getY() - feet.getY());
            out.addProperty("seen", site.seen());
            out.addProperty("access", site.steps() == 0 ? "here" : site.steps() == UNKNOWN ? "unknown" : "walk");
            if (site.steps() > 0 && site.steps() != UNKNOWN) out.addProperty("steps", site.steps());
            sites.add(out);
        }
        return result;
    }

    private boolean closer(BlockPos a, BlockPos b) {
        double d = a.getSquaredDistance(feet) - b.getSquaredDistance(feet);
        return d < 0 || d == 0 && a.compareTo(b) < 0;
    }

    static int suitableUses(Perception.OreKind kind, Inventory pack) {
        BlockState ore = switch (kind) {
            case COAL -> Blocks.COAL_ORE.getDefaultState();
            case IRON -> Blocks.IRON_ORE.getDefaultState();
            case DIAMOND -> Blocks.DIAMOND_ORE.getDefaultState();
        };
        int uses = 0;
        for (int i = 0; i < Math.min(36, pack.size()); i++) {
            var tool = pack.getStack(i);
            if (!tool.isEmpty() && TaskRunner.pickaxeTier(tool.getItem()) > 0 && tool.isSuitableFor(ore))
                uses += Math.max(0, tool.getMaxDamage() - tool.getDamage());
        }
        return uses;
    }

    private boolean exposed(Perception.OreKind kind, BlockPos p) {
        var state = sight.remembered(p);
        if (state == null || !state.isIn(switch (kind) {
            case COAL -> BlockTags.COAL_ORES;
            case IRON -> BlockTags.IRON_ORES;
            case DIAMOND -> BlockTags.DIAMOND_ORES;
        }) || protectedCell.test(p) || sight.isNearKnownLava(p.getX(), p.getY(), p.getZ())
                || sight.isNearKnownFluidAboveOrSide(p.getX(), p.getY(), p.getZ())) return false;
        for (var side : Direction.values()) if (dry(p.offset(side))) return true;
        return false;
    }

    private boolean dry(BlockPos p) { return Pathfinder.dry(sight.remembered(p)); }

    private boolean tread(BlockPos p) {
        return dry(p) && dry(p.up()) && Perception.isSolidSupport(sight.remembered(p.down()))
            && !protectedCell.test(p) && !sight.isNearKnownLava(p.getX(), p.getY(), p.getZ())
            && !Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ());
    }

    // One small flood fill for the entire snapshot. No unknown floors,
    // excavation, diagonals across corners, fluid or speculative scaffolds.
    private void findWalks() {
        checked = true;
        if (!tread(feet)) return;
        var queue = new ArrayDeque<BlockPos>();
        queue.add(feet);
        walk.put(feet, 0);
        while (!queue.isEmpty()) {
            var from = queue.removeFirst();
            int distance = walk.get(from) + 1;
            if (distance > WALK_LIMIT) break;
            for (var side : Direction.Type.HORIZONTAL) {
                var next = from.offset(side);
                if (Perception.isSolidSupport(sight.remembered(next)) && dry(from.up(2))) next = next.up();
                else if (dry(next.up()) && dry(next.down())) next = next.down();
                if (walk.containsKey(next) || !tread(next)) continue;
                walk.put(next, distance);
                if (walk.size() == 256) return;
                queue.add(next);
            }
        }
    }

    // A conservative working side, never a promise of line of sight or payout.
    private int approach(BlockPos ore) {
        if (Math.abs(ore.getY() - feet.getY()) > WALK_LIMIT + 1
                || ore.withY(feet.getY()).getManhattanDistance(feet) > WALK_LIMIT + 1) return UNKNOWN;
        if (!checked) findWalks();
        int best = UNKNOWN;
        for (var side : Direction.Type.HORIZONTAL) {
            for (int dy = -1; dy <= 1; dy++) {
                var stance = ore.offset(side).up(dy);
                Integer distance = walk.get(stance);
                if (distance == null || distance >= best || dy == 1 && !dry(ore.up())) continue;
                if (distance == 0) {
                    double offset = Math.max(Math.abs(ore.getX() + .5 - position.x),
                        Math.abs(ore.getZ() + .5 - position.z));
                    if (offset > 1.3 || dy == 1 && offset < .8) continue;
                }
                if (MiningFace.pickupReach(ore, sight, stance.getX(), stance.getY(), stance.getZ())) best = distance;
            }
        }
        return best;
    }
}
