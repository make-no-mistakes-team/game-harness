package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.block.LeavesBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.world.EmptyBlockView;

/** Choose a lower tread from the shape of the ledge, including the approach and landing. */
final class LedgeExit {
    enum Cell { OPEN, LEAF, GROUND, BLOCKED }
    interface Probe { Cell at(BlockPos pos); }

    static boolean dryLeaf(BlockState state) {
        return state != null && state.getBlock() instanceof LeavesBlock && state.getFluidState().isEmpty();
    }

    static Cell cell(BlockState state) {
        if (state == null || !state.getFluidState().isEmpty() || Perception.isHazardBlock(state)
                || state.isOf(Blocks.POINTED_DRIPSTONE) || state.isOf(Blocks.SLIME_BLOCK)) return Cell.BLOCKED;
        if (state.getBlock() instanceof LeavesBlock) return Cell.LEAF;
        if (Perception.isSolidSupport(state)) {
            return state.isSideSolidFullSquare(EmptyBlockView.INSTANCE, BlockPos.ORIGIN, Direction.UP)
                ? Cell.GROUND : Cell.BLOCKED;
        }
        return Perception.isPassable(state) ? Cell.OPEN : Cell.BLOCKED;
    }

    // At the lip the player's center can already be over air while their heels
    // are still grounded. Only release the witnessed descent at the lower tread.
    static boolean aboveLanding(BlockPos feet, BlockPos landing) {
        return landing != null && feet.getY() > landing.getY() && feet.getSquaredDistance(landing) <= 49;
    }

    static BlockPos support(BlockPos feet, Box body, Probe probe) {
        Cell floor = probe.at(feet.down());
        if (floor == Cell.GROUND || floor == Cell.LEAF) return feet;
        if (floor != Cell.OPEN) return null;
        return supportContact(feet, body, p -> {
            Cell contact = probe.at(p);
            return contact == Cell.LEAF || contact == Cell.GROUND;
        });
    }

    static BlockPos supportContact(BlockPos feet, Box body, Predicate<BlockPos> supports) {
        int y = feet.getY() - 1;
        for (int x = (int) Math.floor(body.minX); x < body.maxX; x++) {
            for (int z = (int) Math.floor(body.minZ); z < body.maxZ; z++) {
                if (x == feet.getX() && z == feet.getZ()) continue;
                BlockPos floor = new BlockPos(x, y, z);
                if (supports.test(floor)) return floor.up();
            }
        }
        return null;
    }

    /** A boundary crossing counts once. Keep the local trail through
     * reversals so walking four blocks back cannot buy another attempt. */
    static final class Trail {
        private final Set<BlockPos> visited = new HashSet<>();
        private BlockPos origin, advance;
        private int lowest;

        void clear() {
            origin = advance = null;
            visited.clear();
        }

        boolean visited(BlockPos p) { return visited.contains(p); }

        boolean moved(BlockPos feet) {
            if (origin != null && feet.getSquaredDistance(origin) >= 16 * 16) clear();
            if (origin == null) {
                origin = feet.toImmutable();
                lowest = feet.getY();
            }
            if (!visited.add(feet.toImmutable())) return false;
            if (advance != null && feet.getY() >= lowest && feet.getSquaredDistance(advance) < 16) return false;
            advance = feet.toImmutable();
            lowest = Math.min(lowest, feet.getY());
            return true;
        }
    }

    /** Count work on the same small shelf, independently of target
     * selection and route churn. A new lower footing buys a fresh survey. */
    static final class Search {
        private final Trail trail = new Trail();
        private BlockPos looking;
        private int lastTick, effort, looks, started;
        private final Set<BlockPos> checked = new HashSet<>();
        private final Set<BlockPos> attempted = new HashSet<>();

        void clear() {
            trail.clear();
            resetLook();
        }

        private void resetLook() {
            looking = null;
            checked.clear();
            attempted.clear();
            effort = looks = 0;
        }

        boolean visited(BlockPos feet) { return trail.visited(feet) || attempted.contains(feet); }

        void issued(BlockPos landing) { attempted.add(landing.toImmutable()); }

        boolean confined(BlockPos feet, int tick) {
            if (tick - lastTick > 160) clear();
            if (trail.moved(feet)) resetLook();
            if (tick != lastTick) effort++;
            lastTick = tick;
            return effort >= 28;
        }

        // Inspect the lip, not a landmark underneath it. Limit the number
        // of turns even if the player is moving between adjacent treads.
        BlockPos inspection(BlockPos feet, double heading, Probe probe, Predicate<BlockPos> unseen) {
            if (looking != null) {
                if (effort - started < 36 && vantage(feet, looking, probe) != null
                        && missing(looking, probe, unseen)) return looking;
                looking = null;
            }
            if (looks >= 4) return null;
            Direction first = Direction.fromHorizontalDegrees((float) Math.toDegrees(heading) - 90);
            for (var side : new Direction[]{first, first.rotateYClockwise(),
                    first.rotateYCounterclockwise(), first.getOpposite()}) {
                BlockPos edge = lip(feet, side, probe);
                if (edge != null && missing(edge, probe, unseen) && checked.add(edge)) {
                    started = effort;
                    looks++;
                    looking = edge;
                    return edge;
                }
            }
            return null;
        }

        private boolean missing(BlockPos edge, Probe probe, Predicate<BlockPos> unseen) {
            for (int drop = 2; drop <= 4; drop++) {
                BlockPos p = edge.down(drop);
                if (unseen.test(p)) return true;
                if (probe.at(p) != Cell.OPEN) break;
            }
            return false;
        }
    }

    private static BlockPos lip(BlockPos feet, Direction side, Probe probe) {
        BlockPos edge = feet.offset(side);
        for (int i = 0; i < 3; i++, edge = edge.offset(side)) {
            if (openLip(edge, probe)) return edge;
            if (!tread(edge, probe)) return null;
        }
        return null;
    }

    // Only approach the last supported square on a straight, observed
    // stretch. The adjacent air column is a sightline, not a destination.
    static BlockPos vantage(BlockPos feet, BlockPos edge, Probe probe) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            if (edge.equals(lip(feet, side, probe))) return edge.offset(side.getOpposite());
        }
        return null;
    }

    /** Evidence of a broken surface, including a lip alongside the
     * current route. An unseen floor by itself is not a landing. */
    static boolean hasLip(BlockPos feet, Probe probe) {
        for (Direction side : Direction.Type.HORIZONTAL) if (lip(feet, side, probe) != null) return true;
        return false;
    }

    /** Classify the terrain by connections, regardless of the support material. */
    static boolean elevated(BlockPos feet, Probe probe) {
        boolean lip = false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos neighbor = feet.offset(side);
            if (walkable(neighbor, probe)) return false;
            if (openLip(neighbor, probe) && probe.at(neighbor.down(2)) == Cell.OPEN) lip = true;
        }
        return lip;
    }

    static boolean hasWalkableExit(BlockPos feet, Probe probe) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            if (walkable(feet.offset(side), probe)) return true;
        }
        return false;
    }

    private static boolean walkable(BlockPos neighbor, Probe probe) {
        return tread(neighbor, probe) || tread(neighbor.up(), probe)
            || probe.at(neighbor.up()) == Cell.OPEN && tread(neighbor.down(), probe);
    }

    static boolean endsAhead(BlockPos feet, double heading, Probe probe) {
        Direction side = Direction.fromHorizontalDegrees((float) Math.toDegrees(heading) - 90);
        BlockPos edge = feet.offset(side);
        if (tread(edge, probe)) edge = edge.offset(side);
        return openLip(edge, probe) && probe.at(edge.down(2)) == Cell.OPEN;
    }

    static BlockPos choose(BlockPos feet, double heading, float health, Probe probe) {
        return choose(feet, heading, health, probe, p -> false);
    }

    static BlockPos choose(BlockPos feet, double heading, float health, Probe probe, Predicate<BlockPos> visited) {
        double bestScore = Double.NEGATIVE_INFINITY;
        BlockPos best = null;
        double forwardX = Math.cos(heading), forwardZ = Math.sin(heading);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                int steps = Math.max(Math.abs(dx), Math.abs(dz));
                if (steps == 0) continue;
                BlockPos landing = landing(feet, dx, dz, steps, health, probe);
                // A recovery step must leave the small patch that was
                // already tried. A score penalty still picks the same
                // landing whenever it happens to be the only candidate.
                if (landing == null || visited.test(landing)) continue;
                double distance = Math.hypot(dx, dz);
                double score = (probe.at(landing.down()) == Cell.GROUND ? 18 : 0) - 2 * distance
                    - 4 * (feet.getY() - landing.getY()) + 2 * (dx * forwardX + dz * forwardZ) / distance;
                if (score > bestScore) {
                    bestScore = score;
                    best = landing;
                }
            }
        }
        return best;
    }

    static boolean valid(BlockPos tread, BlockPos target, float health, Probe probe) {
        int dx = target.getX() - tread.getX(), dz = target.getZ() - tread.getZ();
        int steps = Math.max(Math.abs(dx), Math.abs(dz));
        return steps > 0 && steps <= 3 && target.equals(landing(tread, dx, dz, steps, health, probe));
    }

    /** When confined on a tree canopy with no 1-3 block step, allow a witnessed 4-5 block drop onto solid ground when healthy. */
    static BlockPos canopyGroundDrop(BlockPos feet, double heading, float health, Probe probe, Predicate<BlockPos> visited) {
        if (health < 18) return null;
        double bestScore = Double.NEGATIVE_INFINITY;
        BlockPos best = null;
        double forwardX = Math.cos(heading), forwardZ = Math.sin(heading);
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                int steps = Math.max(Math.abs(dx), Math.abs(dz));
                if (steps == 0) continue;
                BlockPos landing = canopyLanding(feet, dx, dz, steps, health, probe);
                if (landing == null || visited.test(landing)) continue;
                double distance = Math.hypot(dx, dz);
                double score = -2 * distance - 6 * (feet.getY() - landing.getY())
                    + 2 * (dx * forwardX + dz * forwardZ) / distance;
                if (score > bestScore) {
                    bestScore = score;
                    best = landing;
                }
            }
        }
        return best;
    }

    static boolean validCanopyDrop(BlockPos tread, BlockPos target, float health, Probe probe) {
        int dx = target.getX() - tread.getX(), dz = target.getZ() - tread.getZ();
        int steps = Math.max(Math.abs(dx), Math.abs(dz));
        return steps > 0 && steps <= 2 && target.equals(canopyLanding(tread, dx, dz, steps, health, probe));
    }

    private static BlockPos canopyLanding(BlockPos feet, int dx, int dz, int steps, float health, Probe probe) {
        if (health < 18) return null;
        BlockPos edge = feet.add(dx, 0, dz);
        if (probe.at(edge) != Cell.OPEN || probe.at(edge.up()) != Cell.OPEN
                || !clearApproach(feet, dx, dz, steps, probe)) return null;
        for (int drop = 0; drop <= 5; drop++) {
            BlockPos floor = edge.down(drop + 1);
            Cell cell = probe.at(floor);
            if (cell == Cell.OPEN) continue;
            return drop >= 4 && cell == Cell.GROUND ? floor.up() : null;
        }
        return null;
    }

    private static BlockPos landing(BlockPos feet, int dx, int dz, int steps, float health, Probe probe) {
        BlockPos edge = feet.add(dx, 0, dz);
        if (probe.at(edge) != Cell.OPEN || probe.at(edge.up()) != Cell.OPEN
                || !clearApproach(feet, dx, dz, steps, probe)) return null;
        // The default safe fall distance is three, regardless of spare hearts.
        for (int drop = 0; drop <= (health > 10 ? 3 : 2); drop++) {
            BlockPos floor = edge.down(drop + 1);
            Cell cell = probe.at(floor);
            if (cell == Cell.OPEN) continue;
            return drop == 0 || cell == Cell.BLOCKED ? null : floor.up();
        }
        return null;
    }

    /** A side cut needs independent evidence of the lower support. Never cut the launch tread. */
    static BlockPos stepCut(BlockPos feet, double heading, float health, Probe probe, Predicate<BlockPos> canCut) {
        Direction side = Direction.fromHorizontalDegrees((float) Math.toDegrees(heading) - 90);
        for (int i = 0; i < 4; i++, side = side.rotateYClockwise()) {
            BlockPos step = feet.offset(side).down();
            Cell material = probe.at(step);
            if (material != Cell.LEAF && material != Cell.GROUND || probe.at(step.up()) != Cell.OPEN
                    || probe.at(step.up(2)) != Cell.OPEN) continue;
            Cell below = probe.at(step.down());
            if (below != Cell.LEAF && below != Cell.GROUND) continue;
            // Do not notch a roof or shelf merely for a lower stance.
            if (landing(step, side.getOffsetX(), side.getOffsetZ(), 1, health, probe) == null) continue;
            if (canCut.test(step)) return step;
        }
        return null;
    }

    // Price a last resort on an isolated support separately from ordinary path selection.
    record Risk(float health, int food, double safeDistance, double multiplier, boolean threatened,
                boolean equipped) {
        boolean allows(int drop) {
            // Vanilla rounds up after applying the fall multiplier. Budget the entire
            // drop from a standing start, with no credit for armor, effects or landing bonuses.
            double damage = Math.ceil(Math.max(0, drop - Math.min(3, safeDistance)) * Math.max(1, multiplier));
            return drop >= 4 && drop <= 5 && health >= 18 && food >= 16
                && damage <= 2 && health - damage >= 16 && !threatened && !equipped;
        }
    }

    record Drop(Direction side, BlockPos landing) {}

    static boolean openLip(BlockPos edge, Probe probe) {
        return probe.at(edge) == Cell.OPEN && probe.at(edge.up()) == Cell.OPEN
            && probe.at(edge.down()) == Cell.OPEN;
    }

    private static boolean stable(BlockState floor, BlockPos pos) {
        return floor != null && !(floor.getBlock() instanceof FallingBlock)
            && floor.getBlock().getSlipperiness() <= .6f && floor.isFullCube(EmptyBlockView.INSTANCE, pos);
    }

    static boolean stranded(BlockPos origin, Function<BlockPos, BlockState> seen, Predicate<BlockPos> tried) {
        if (!stable(seen.apply(origin.down()), origin.down())) return false;
        Probe probe = p -> cell(seen.apply(p));
        if (!tread(origin, probe)) return false;
        // A connected shelf, an ordinary step down, and a usable rise all come
        // before any costly drop. A closed pocket has no lip to inspect.
        boolean lip = false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos neighbor = origin.offset(side);
            if (tread(neighbor.up(), probe)) return false;
            if (tread(neighbor, probe)) {
                if (!tried.test(neighbor)) return false;
                for (Direction turn : Direction.Type.HORIZONTAL) {
                    BlockPos next = neighbor.offset(turn);
                    if (!next.equals(origin) && walkable(next, probe) && !tried.test(next)) return false;
                }
            }
            if (!openLip(neighbor, probe)) continue;
            if (landing(origin, side.getOffsetX(), side.getOffsetZ(), 1, 20, probe) != null) return false;
            lip = true;
        }
        return lip && choose(origin, 0, 20, probe) == null;
    }

    static Drop drop(BlockPos origin, Risk risk, Function<BlockPos, BlockState> seen) {
        return drop(origin, risk, seen, Set.of(), p -> false);
    }

    static Drop drop(BlockPos origin, Risk risk, Function<BlockPos, BlockState> seen,
                     Set<BlockPos> rejected, Predicate<BlockPos> tried) {
        if (!risk.allows(4) || !stranded(origin, seen, tried)) return null;
        for (int down = 4; down <= 5; down++) {
            if (!risk.allows(down)) continue;
            for (Direction side : Direction.Type.HORIZONTAL) {
                BlockPos landing = origin.offset(side).down(down);
                if (!rejected.contains(landing) && clearDrop(landing, side, down, seen)) return new Drop(side, landing);
            }
        }
        return null;
    }

    private static boolean clearDrop(BlockPos landing, Direction side, int depth,
                                     Function<BlockPos, BlockState> seen) {
        // Require the actual fall column and a second dry tread along the runout.
        // An overlook's forward fan can see a distant shelf across an open hole.
        for (BlockPos pad : new BlockPos[]{landing, landing.offset(side)}) {
            BlockState floor = seen.apply(pad.down());
            if (cell(floor) != Cell.GROUND || !stable(floor, pad.down())) return false;
            for (int dy = 0; dy <= depth + 1; dy++) {
                BlockState state = seen.apply(pad.up(dy));
                if (cell(state) != Cell.OPEN || !state.getCollisionShape(EmptyBlockView.INSTANCE, pad.up(dy)).isEmpty()
                        || state.isOf(Blocks.NETHER_PORTAL) || state.isOf(Blocks.END_PORTAL)) return false;
            }
        }
        return true;
    }

    static boolean levelPath(BlockPos feet, BlockPos at, Probe probe) {
        if (feet.getY() != at.getY() || !tread(feet, probe) || !tread(at, probe)) return false;
        int dx = at.getX() - feet.getX(), dz = at.getZ() - feet.getZ();
        return clearApproach(feet, dx, dz, Math.max(Math.abs(dx), Math.abs(dz)), probe);
    }

    private static boolean clearApproach(BlockPos feet, int dx, int dz, int steps, Probe probe) {
        BlockPos previous = feet;
        for (int i = 1; i <= steps; i++) {
            BlockPos next = feet.add((int) Math.round(dx * i / (double) steps), 0,
                (int) Math.round(dz * i / (double) steps));
            int sx = next.getX() - previous.getX(), sz = next.getZ() - previous.getZ();
            if (sx != 0 && sz != 0 && (!tread(previous.add(sx, 0, 0), probe)
                    || !tread(previous.add(0, 0, sz), probe))) return false;
            if (i < steps && !tread(next, probe)) return false;
            previous = next;
        }
        return true;
    }

    private static boolean tread(BlockPos feet, Probe probe) {
        if (probe.at(feet) != Cell.OPEN || probe.at(feet.up()) != Cell.OPEN) return false;
        Cell floor = probe.at(feet.down());
        return floor == Cell.GROUND || floor == Cell.LEAF;
    }
}
