package io.gameharness.survival;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.block.LeavesBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/**
 * Real 3D incremental A* pathfinder inspired by Baritone / Mine AI MCP.
 * Plans over genuinely observed blocks (Perception) plus explicit local terrain hypotheses
 * for underground excavation (unobserved cells ahead are modeled as diggable rock, never X-rayed).
 * Supports walk, sprint, diagonal movement, step-up, safe drops, canopy descent,
 * 1x2 tunnel & staircase digging, pillaring, bridging, and swimming.
 */
final class Pathfinder {
    private static final int MAX_EXPANSIONS = 3_500;
    private static final int MIN_PARTIAL_DIST_SQ = 9; // >= 3 blocks
    private FloodResponse flood;
    private RouteMemory memory;

    void setFloodResponse(FloodResponse flood) { this.flood = flood; }
    void setRouteMemory(RouteMemory memory) { this.memory = memory; }

    enum MoveKind {
        WALK, DIAGONAL, STEP_UP, RUN_JUMP, PLACE_STEP, DROP, DIG_WALK, STAIR_DOWN, DIG_DOWN, PILLAR, BRIDGE, SWIM, DOOR, OPEN_DOOR
    }

    record Step(
        BlockPos from,
        BlockPos to,
        MoveKind kind,
        List<BlockPos> toBreak,
        List<BlockPos> toPlace,
        double cost
    ) {}

    record Plan(List<Step> steps, boolean complete, BlockPos bestNode, boolean observedTravel) {
        boolean isEmpty() { return steps.isEmpty(); }
    }

    enum Construction { ORDINARY, PASSAGE, ACCESS }

    record Options(
        boolean allowDigging,
        boolean allowTerrainDigging,
        boolean allowPlacing,
        boolean allowHypotheses,
        boolean allowRunningJump,
        boolean safeStaircase,
        int maxDrop,
        int scaffoldCount,
        int preferStairDx,
        int preferStairDz,
        boolean allowBareHandedRock,
        Construction construction
    ) {
        Options(boolean allowDigging, boolean allowTerrainDigging, boolean allowPlacing,
                boolean allowHypotheses, boolean allowRunningJump, boolean safeStaircase,
                int maxDrop, int scaffoldCount) {
            this(allowDigging, allowTerrainDigging, allowPlacing, allowHypotheses,
                allowRunningJump, safeStaircase, maxDrop, scaffoldCount, 0, 0, false, Construction.ORDINARY);
        }

        Options withStairHint(int dx, int dz) {
            if (dx == preferStairDx && dz == preferStairDz) return this;
            return new Options(allowDigging, allowTerrainDigging, allowPlacing, allowHypotheses,
                allowRunningJump, safeStaircase, maxDrop, scaffoldCount, dx, dz, allowBareHandedRock, construction);
        }

        Options withBareHandedEscape() {
            if (allowBareHandedRock) return this;
            return new Options(allowDigging, allowTerrainDigging, allowPlacing, allowHypotheses,
                allowRunningJump, safeStaircase, maxDrop, scaffoldCount, preferStairDx, preferStairDz, true, construction);
        }

        static Options surface(int scaffolds, boolean healthy) {
            return new Options(true, false, scaffolds > 0, false, healthy, true, healthy ? 3 : 2, scaffolds);
        }

        /** Shortcuts through seen obstacles only. Never infer a floor, tunnel or staircase during travel. */
        static Options travel(int scaffolds, boolean healthy) {
            return new Options(true, true, scaffolds > 0, false, healthy, true, healthy ? 3 : 2, scaffolds);
        }

        /** Commit blocks only when the whole observed crossing ends on supported land. */
        static Options passage(int scaffolds) {
            return new Options(true, true, scaffolds > 0, false, false, true, 2, scaffolds,
                0, 0, false, Construction.PASSAGE);
        }

        /** A specific interaction or pickup can also be reached from a built tread. */
        static Options access(int scaffolds) {
            return new Options(true, true, scaffolds > 0, false, false, true, 2, scaffolds,
                0, 0, false, Construction.ACCESS);
        }

        boolean crossing() { return construction != Construction.ORDINARY; }

        boolean observedTravel() { return allowTerrainDigging && !allowHypotheses; }

        static Options mining(int scaffolds, boolean healthy, boolean safeStaircase) {
            return new Options(true, true, scaffolds > 0, true, healthy, safeStaircase, healthy ? 3 : 2, scaffolds);
        }

        static Options flee(int scaffolds) {
            return new Options(false, false, false, false, true, true, 3, scaffolds);
        }
    }

    interface Goal {
        boolean isSatisfied(int x, int y, int z);
        double heuristic(int x, int y, int z);
        default boolean allowsStep(Step step) { return true; }
        default boolean acceptsPartial(int x, int y, int z) { return true; }
        default boolean workPocket(int x, int y, int z) { return false; }
        /** The block to use on arrival, if the destination is a working stance. */
        default BlockPos workTarget() { return null; }

        static Goal near(BlockPos target, double range) {
            double rSq = range * range;
            return new Goal() {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    double dx = x - target.getX(), dy = y - target.getY(), dz = z - target.getZ();
                    return dx * dx + dy * dy + dz * dz <= rSq;
                }
                @Override public double heuristic(int x, int y, int z) {
                    return ticksEstimate(x, y, z, target.getX(), target.getY(), target.getZ());
                }
            };
        }

        static Goal nearXZ(int tx, int tz, double range) {
            double rSq = range * range;
            return new Goal() {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    double dx = x - tx, dz = z - tz;
                    return dx * dx + dz * dz <= rSq;
                }
                @Override public double heuristic(int x, int y, int z) {
                    return Math.hypot(x - tx, z - tz) * 4.5;
                }
            };
        }

        static Goal interactReach(BlockPos target, double maxReach) {
            double rSq = maxReach * maxReach;
            return new Goal() {
                @Override public BlockPos workTarget() { return target; }
                @Override public boolean isSatisfied(int x, int y, int z) {
                    // Eye is at (x+0.5, y+1.62, z+0.5)
                    double dx = (x + 0.5) - (target.getX() + 0.5);
                    double dy = (y + 1.62) - (target.getY() + 0.5);
                    double dz = (z + 0.5) - (target.getZ() + 0.5);
                    // Avoid standing inside the target block itself
                    if (x == target.getX() && z == target.getZ() && (y == target.getY() || y + 1 == target.getY())) {
                        return false;
                    }
                    return dx * dx + dy * dy + dz * dz <= rSq;
                }
                @Override public double heuristic(int x, int y, int z) {
                    return Math.max(0.0, ticksEstimate(x, y, z, target.getX(), target.getY(), target.getZ()) - 10.0);
                }
            };
        }

        static Goal reachY(int targetY) {
            return new Goal() {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    return y <= targetY;
                }
                @Override public double heuristic(int x, int y, int z) {
                    return y <= targetY ? 0.0 : (y - targetY) * 42.0;
                }
            };
        }

        static Goal climbToY(int targetY) {
            return new Goal() {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    return y >= targetY;
                }
                @Override public double heuristic(int x, int y, int z) {
                    return y >= targetY ? 0.0 : (targetY - y) * 34.0;
                }
            };
        }

        static Goal awayFrom(BlockPos threat, double safeDist) {
            double sSq = safeDist * safeDist;
            return new Goal() {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    double dx = x - threat.getX(), dz = z - threat.getZ();
                    return dx * dx + dz * dz >= sSq;
                }
                @Override public double heuristic(int x, int y, int z) {
                    double d = Math.hypot(x - threat.getX(), z - threat.getZ());
                    return Math.max(0.0, safeDist - d) * 5.0;
                }
            };
        }
    }

    static double ticksEstimate(int x1, int y1, int z1, int x2, int y2, int z2) {
        double dx = Math.abs(x2 - x1);
        double dz = Math.abs(z2 - z1);
        double diag = Math.min(dx, dz);
        double straight = Math.max(dx, dz) - diag;
        double horiz = (diag * 1.41421356 + straight) * 4.5;
        int dy = y2 - y1;
        double vert = dy > 0 ? dy * 12.0 : (-dy) * 12.0;
        return horiz + vert;
    }

    private static final class Node {
        final int x, y, z;
        final long key;
        double g;
        double h;
        double f;
        Node parent;
        Node alternative;
        Step viaStep;
        boolean closed;
        int cuts, placements;

        Node(int x, int y, int z, double g, double h) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.key = BlockPos.asLong(x, y, z);
            this.g = g;
            this.h = h;
            this.f = g + h;
        }
    }

    private static final int[][] CARDINALS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    /** Run a fast bounded 3D A* search from `start` toward `goal`. */
    Plan search(Perception perception, ClientPlayerEntity player, BlockPos start, Goal goal, Options opts) {
        if (opts.crossing() && (!perception.isSolidGeometry(start.getX(), start.getY() - 1, start.getZ())
                || !columnClear(perception, start.getX(), start.getY(), start.getZ()))) {
            return new Plan(List.of(), false, start, true);
        }
        if (goal.isSatisfied(start.getX(), start.getY(), start.getZ())) {
            return new Plan(List.of(), true, start, opts.observedTravel());
        }

        Map<Long, Node> nodes = new HashMap<>(1024);
        PriorityQueue<Node> open = new PriorityQueue<>(256, (a, b) -> Double.compare(a.f, b.f));

        // Use the ordinary cost scale for local travel; weighted excavation would prefer a cut
        // even when a short walk around the obstacle beats the tool and aim time.
        final double hWeight = opts.allowHypotheses ? 3.2 : opts.crossing() ? 1.75 : opts.observedTravel() ? 1.0 : 1.5;

        Node root = new Node(start.getX(), start.getY(), start.getZ(), 0.0,
            goal.heuristic(start.getX(), start.getY(), start.getZ()) * hWeight);
        nodes.put(root.key, root);
        open.add(root);

        Node bestPartial = root;
        double bestPartialScore = root.h;
        Node nearestAny = root;
        double nearestH = root.h;

        int expansions = 0;
        List<Step> neighbors = new ArrayList<>(24);

        while (!open.isEmpty() && expansions < MAX_EXPANSIONS) {
            Node cur = open.poll();
            if (cur.closed) continue;
            cur.closed = true;
            expansions++;

            if (cur != root && !Doorway.enters(cur.viaStep)
                    && (opts.construction != Construction.PASSAGE || cur.viaStep.toPlace().isEmpty())
                    && goal.isSatisfied(cur.x, cur.y, cur.z)) {
                return new Plan(reconstruct(cur), true, new BlockPos(cur.x, cur.y, cur.z), opts.observedTravel());
            }

            // Track best partial progress node (Baritone-style h + g / coeff)
            if (!opts.crossing() && cur != root && !Doorway.enters(cur.viaStep)
                    && goal.acceptsPartial(cur.x, cur.y, cur.z)) {
                if (cur.h < nearestH) {
                    nearestH = cur.h;
                    nearestAny = cur;
                }
                int distSq = sq(cur.x - start.getX()) + sq(cur.y - start.getY()) + sq(cur.z - start.getZ());
                double score = cur.h + cur.g * 0.20;
                if (distSq >= MIN_PARTIAL_DIST_SQ && score < bestPartialScore) {
                    bestPartialScore = score;
                    bestPartial = cur;
                }
            }

            neighbors.clear();
            generateNeighbors(perception, player, cur, goal, opts, neighbors);

            for (Step step : neighbors) {
                if (!goal.allowsStep(step)) continue;
                if (flood != null && flood.blocks(step)) continue;
                if (memory != null && memory.blocks(step)) continue;
                int cuts = cur.cuts + step.toBreak().size();
                int placements = cur.placements + step.toPlace().size();
                if (placements > opts.scaffoldCount) continue;
                if (opts.crossing()) {
                    if (cuts > 4 || step.to().getY() < start.getY() - opts.maxDrop
                            || isAdjacentToOpenLavaDrop(perception, step.to().getX(), step.to().getY(), step.to().getZ())) continue;
                } else if (opts.observedTravel() && (cuts > 2 || placements > 1)) continue;
                long nk = step.to().asLong();
                double ng = cur.g + step.cost() + PolarBearSafety.cost(perception.bears.families(), step.to());
                if (opts.observedTravel() && step.kind() != MoveKind.BRIDGE && besideCliff(perception, step.to())) ng += 15;
                Node existing = nodes.get(nk);
                if (opts.crossing()) {
                    if (conflictsWithEdits(cur, step) || dominated(existing, ng, cuts, placements)) continue;
                } else if (existing != null && (existing.closed || ng >= existing.g - 1e-4)) continue;
                double nh = existing == null
                    ? goal.heuristic(step.to().getX(), step.to().getY(), step.to().getZ()) * hWeight : existing.h;
                // Changing f in-place corrupts the ordering of an already queued entry.
                if (existing != null && !opts.crossing()) existing.closed = true;
                Node next = new Node(step.to().getX(), step.to().getY(), step.to().getZ(), ng, nh);
                if (opts.crossing()) next.alternative = existing;
                next.parent = cur;
                next.viaStep = step;
                next.cuts = cuts;
                next.placements = placements;
                nodes.put(nk, next);
                open.add(next);
            }
        }

        Node chosen = bestPartial != root ? bestPartial : (nearestAny != root && nearestH < root.h - 0.5 ? nearestAny : null);
        if (chosen == null) {
            return new Plan(List.of(), false, start, opts.observedTravel());
        }
        return new Plan(reconstruct(chosen), false, new BlockPos(chosen.x, chosen.y, chosen.z), opts.observedTravel());
    }

    // Sight still describes the world before this plan. Don't rely on a tread we cut away,
    // or route back through the side of a tower we just raised.
    private static boolean conflictsWithEdits(Node cur, Step step) {
        if (cur.cuts == 0 && cur.placements == 0) return false;
        BlockPos to = step.to();
        boolean diagonal = cur.x != to.getX() && cur.z != to.getZ();
        for (Node n = cur; n.placements > 0 || n.cuts > 0; n = n.parent) {
            Step prior = n.viaStep;
            if (prior.toBreak().isEmpty() && prior.toPlace().isEmpty()) continue;
            boolean destination = n.x == to.getX() && n.z == to.getZ();
            if (!destination && !(diagonal && ((cur.x == n.x && n.z == to.getZ())
                    || (cur.z == n.z && n.x == to.getX())))) continue;
            int floor = (destination ? to.getY() : cur.y) - 1;
            for (BlockPos cut : prior.toBreak()) {
                if (cut.getX() == n.x && cut.getZ() == n.z && cut.getY() == floor) return true;
            }
            if (!prior.toPlace().isEmpty() && n.y - 1 >= floor && n.y - 1 <= Math.max(cur.y, to.getY()) + 1) return true;
        }
        return false;
    }

    // A longer approach to the same bank can be the only one with enough blocks or cuts left.
    private static boolean dominated(Node at, double cost, int cuts, int placements) {
        for (Node prev = at; prev != null; prev = prev.alternative) {
            if (prev.g <= cost + 1e-4 && prev.cuts <= cuts && prev.placements <= placements) return true;
            if (cost <= prev.g && cuts <= prev.cuts && placements <= prev.placements) prev.closed = true;
        }
        return false;
    }

    private static List<Step> reconstruct(Node end) {
        List<Step> steps = new ArrayList<>();
        Node cur = end;
        while (cur.parent != null && cur.viaStep != null) {
            steps.add(cur.viaStep);
            cur = cur.parent;
        }
        Collections.reverse(steps);
        return steps;
    }

    private void generateNeighbors(Perception p, ClientPlayerEntity player, Node cur, Goal goal,
                                   Options opts, List<Step> out) {
        int x = cur.x, y = cur.y, z = cur.z;
        Step prevStep = cur.viaStep;
        int remaining = opts.allowPlacing ? opts.scaffoldCount - cur.placements : 0;
        BlockPos from = new BlockPos(x, y, z);
        BlockState feetHere = p.getObserved(x, y, z);
        BlockState belowHere = p.getObserved(x, y - 1, z);
        boolean inWater = feetHere != null && feetHere.getFluidState().isIn(FluidTags.WATER);
        // Every placement move puts its scaffold immediately under the destination feet.
        boolean builtSupport = prevStep != null && !prevStep.toPlace().isEmpty();
        boolean canBuild = remaining > 0 && !inWater && (builtSupport || Perception.isSolidSupport(belowHere));

        boolean doorway = Doorway.panel(feetHere);

        // 1. Cardinal moves: walk, dig-walk, step-up, drop, stair-down, bridge, swim
        for (int[] d : CARDINALS) {
            int nx = x + d[0];
            int nz = z + d[1];
            if (doorway) {
                if (!Doorway.along(feetHere, d[0], d[1])
                        || prevStep == null && !Doorway.open(feetHere)) continue;
                if (columnClear(p, nx, y, nz) && Perception.isSolidSupport(p.getObserved(nx, y - 1, nz)))
                    out.add(new Step(from, new BlockPos(nx, y, nz), MoveKind.WALK, List.of(), List.of(), 4.2));
                continue;
            }
            if (Doorway.panel(p.getObserved(nx, y, nz))) {
                BlockPos at = new BlockPos(nx, y, nz);
                var action = Doorway.check(from, at, p::getObserved, opts.allowDigging && !opts.crossing());
                if (action == Doorway.Action.BLOCKED || inWater || !Perception.isSolidSupport(belowHere)) continue;
                boolean open = action == Doorway.Action.OPEN;
                var step = new Step(from, at, open ? MoveKind.OPEN_DOOR : MoveKind.DOOR,
                    List.of(), List.of(), open ? 14 : 6);
                if (Doorway.safe(step, p::getObserved, true)) out.add(step);
                continue;
            }

            // 1a. Same-level walk / swim / dig-walk / bridge
            tryHorizontal(p, player, from, nx, y, nz, inWater, canBuild, prevStep, goal, opts, out);

            // 1b. Step up (+1 Y)
            tryStepUp(p, player, from, nx, y + 1, nz, inWater, opts, out);

            // 1c. Descend to supported ground or excavate one stair.
            tryDropOrStairDown(p, player, from, nx, y, nz, prevStep, opts, out);

            if (opts.observedTravel() && !inWater) {
                if (canBuild) tryPlacedStep(p, from, d[0], d[1], out);
                if (opts.allowRunningJump && player != null && player.getHungerManager().getFoodLevel() > 6
                        && dry(p.getObserved(nx, y - 1, nz)) && !isAdjacentToOpenLavaDrop(p, x, y, z)) {
                    BlockPos landing = from.add(2 * d[0], 0, 2 * d[1]);
                    if (Perception.isSolidSupport(p.getObserved(landing))) landing = landing.up();
                    if (DryJump.safe(p::getObserved, from, landing)
                            && !isAdjacentToOpenLavaDrop(p, landing.getX(), landing.getY(), landing.getZ())) {
                        out.add(new Step(from, landing, MoveKind.RUN_JUMP, List.of(), List.of(), 14));
                    }
                }
            }
        }

        if (doorway) return;
        // 2. Diagonal moves (flat, step-up, and gentle slope drop when both inside shoulders are safe)
        for (int[] d : DIAGONALS) {
            int nx = x + d[0];
            int nz = z + d[1];
            tryDiagonal(p, from, nx, y, nz, inWater, opts, out);
        }

        // 3. Pillar up (+1 Y in place) when allowed
        if (canBuild && (!builtSupport || opts.crossing())) {
            tryPillarUp(p, player, from, builtSupport, remaining, goal, opts, out);
        }

        // 4. Straight down dig (only if !safeStaircase and digging enabled)
        if (opts.allowDigging && !opts.safeStaircase && !inWater) {
            tryDigStraightDown(p, player, from, opts, out);
        }
    }

    private void tryHorizontal(Perception p, ClientPlayerEntity player, BlockPos from, int nx, int y, int nz,
                               boolean inWater, boolean canBuild, Step prevStep, Goal goal, Options opts, List<Step> out) {
        BlockState dstFeet = p.getObserved(nx, y, nz);
        BlockState dstHead = p.getObserved(nx, y + 1, nz);
        BlockState dstBelow = p.getObserved(nx, y - 1, nz);

        // Swim transition if destination feet is water (strongly penalized so mining/descent never dives into ponds/swamps!)
        var dstHeadKind = p.getCellKind(nx, y + 1, nz);
        if (!opts.observedTravel() && p.isWaterGeometry(nx, y, nz)
                && (dstHead != null ? Perception.isPassable(dstHead)
                    : dstHeadKind != CombatPlanner.CellKind.SOLID && dstHeadKind != CombatPlanner.CellKind.HAZARD)) {
            double swimCost = opts.allowDigging ? 48.0 : 22.0;
            out.add(new Step(from, new BlockPos(nx, y, nz), MoveKind.SWIM, List.of(), List.of(), swimCost));
            return;
        }

        // Open walk on observed solid ground (including local geometric footing)
        if (p.isDryPassable(nx, y, nz) && p.isDryPassable(nx, y + 1, nz) && p.isSolidGeometry(nx, y - 1, nz)) {
            double cost = inWater ? 8.5 : 4.2;
            if (isAdjacentToOpenLavaDrop(p, nx, y, nz)) cost += 36.0;
            out.add(new Step(from, new BlockPos(nx, y, nz), MoveKind.WALK, List.of(), List.of(), cost));
            return;
        }

        // A witnessed crossing may also span a shallow dip that has no walkable way back up.
        if (canBuild && (!opts.observedTravel() || opts.crossing())
                && dry(dstFeet) && dry(dstHead) && dstBelow != null
                && dstBelow.isReplaceable() && !Perception.isHazardBlock(dstBelow)
                && (opts.crossing() || shouldBridgeGap(p, nx, y, nz, dstBelow))
                && !hasLavaBelow(p, nx, y, nz) && !overKnownLava(p, nx, y, nz)) {
            boolean belowIsFluid = !dstBelow.getFluidState().isEmpty();
            boolean deepAbyss = !belowIsFluid && isDeepAbyssBelow(p, nx, y, nz);
            boolean prevWasBridge = prevStep != null && prevStep.kind() == MoveKind.BRIDGE;
            // Sneaking and placing cost time, but the complete span has a verified exit.
            double cost = opts.crossing() ? (deepAbyss ? 24 : 19)
                : bridgeStepCost(belowIsFluid, deepAbyss, prevWasBridge);
            out.add(new Step(from, new BlockPos(nx, y, nz), MoveKind.BRIDGE,
                List.of(), List.of(new BlockPos(nx, y - 1, nz)), cost));
            return;
        }

        // Dig-walk through solid or hypothesized rock (2-high tunnel!)
        if (!opts.allowDigging) return;
        var belowKind = p.getCellKind(nx, y - 1, nz);
        boolean floorOk = belowKind != CombatPlanner.CellKind.UNKNOWN
            ? belowKind == CombatPlanner.CellKind.SOLID : opts.allowHypotheses;
        if (!floorOk) return;

        List<BlockPos> breaks = new ArrayList<>(2);
        double digCost = 0.0;
        double headCost = cellDigCost(p, player, nx, y + 1, nz, opts);
        if (headCost < 0) return;
        if (headCost > 0) { breaks.add(new BlockPos(nx, y + 1, nz)); digCost += headCost; }

        double feetCost = cellDigCost(p, player, nx, y, nz, opts);
        if (feetCost < 0) return;
        if (feetCost > 0) { breaks.add(new BlockPos(nx, y, nz)); digCost += feetCost; }

        if (breaks.isEmpty()) return;
        if (opts.observedTravel() && breaks.size() == 2
                && !(opts.construction == Construction.ACCESS && goal.workPocket(nx, y, nz))) {
            // A supported working pocket next to a seam needs no exit through the wall.
            // A through route still needs to see land on the other side of a full doorway.
            int ex = nx + nx - from.getX(), ez = nz + nz - from.getZ();
            if (!columnClear(p, ex, y, ez) || !Perception.isSolidSupport(p.getObserved(ex, y - 1, ez))) return;
        }
        out.add(new Step(from, new BlockPos(nx, y, nz), MoveKind.DIG_WALK, breaks, List.of(), 6.0 + digCost));
    }

    private void tryStepUp(Perception p, ClientPlayerEntity player, BlockPos from, int nx, int ny, int nz,
                           boolean inWater, Options opts, List<Step> out) {
        var belowKind = p.getCellKind(nx, ny - 1, nz);
        if (belowKind == CombatPlanner.CellKind.UNKNOWN) {
            if (!opts.allowHypotheses || !opts.allowDigging) return;
        } else if (belowKind != CombatPlanner.CellKind.SOLID) {
            // Allow swimming out of water onto adjacent water top? Handled by swim.
            return;
        }

        List<BlockPos> breaks = new ArrayList<>(3);
        double digCost = 0.0;

        // Headroom above origin (x, y+2, z) must be clear to jump up
        double origTop = cellDigCost(p, player, from.getX(), from.getY() + 2, from.getZ(), opts);
        if (origTop < 0) return;
        if (origTop > 0) { breaks.add(new BlockPos(from.getX(), from.getY() + 2, from.getZ())); digCost += origTop; }

        double dstHead = cellDigCost(p, player, nx, ny + 1, nz, opts);
        if (dstHead < 0) return;
        if (dstHead > 0) { breaks.add(new BlockPos(nx, ny + 1, nz)); digCost += dstHead; }

        double dstFeet = cellDigCost(p, player, nx, ny, nz, opts);
        if (dstFeet < 0) return;
        if (dstFeet > 0) { breaks.add(new BlockPos(nx, ny, nz)); digCost += dstFeet; }

        if (!breaks.isEmpty() && !opts.allowDigging) return;
        double base = inWater ? 10.0 : 7.0;
        if (opts.observedTravel() && isAdjacentToOpenLavaDrop(p, nx, ny, nz)) base += 36;
        out.add(new Step(from, new BlockPos(nx, ny, nz), MoveKind.STEP_UP, breaks, List.of(), base + digCost));
    }

    private static void tryPlacedStep(Perception p, BlockPos from, int dx, int dz, List<Step> out) {
        BlockPos place = from.add(dx, 0, dz);
        BlockState gap = p.getObserved(place);
        if (!dry(gap) || !gap.isReplaceable() || !Perception.isSolidSupport(p.getObserved(place.down()))) return;
        // A temporary stair only makes sense against a real two-high rise with a witnessed exit.
        BlockPos exit = place.add(dx, 2, dz);
        if (!Perception.isSolidSupport(p.getObserved(exit.down())) || !dry(p.getObserved(exit))
                || !dry(p.getObserved(exit.up())) || !dry(p.getObserved(from.up(2)))
                || !dry(p.getObserved(place.up())) || !dry(p.getObserved(place.up(2)))
                || !dry(p.getObserved(place.up(3))) || p.isNearKnownLava(place.getX(), place.getY(), place.getZ())) return;
        out.add(new Step(from, place.up(), MoveKind.PLACE_STEP, List.of(), List.of(place), 19));
    }

    private void tryDropOrStairDown(Perception p, ClientPlayerEntity player, BlockPos from, int nx, int y, int nz,
                                    Step prevStep, Options opts, List<Step> out) {
        // The takeoff surface does not change vanilla's safe fall distance.
        if (p.isDryPassable(nx, y, nz) && p.isDryPassable(nx, y + 1, nz)) {
            int limit = Math.min(3, opts.maxDrop);
            // The floor of a drop of N blocks is N+1 cells below the starting feet.
            for (int drop = 1; drop <= limit + 1; drop++) {
                int ly = y - drop;
                var kind = p.getCellKind(nx, ly, nz);
                if (kind == CombatPlanner.CellKind.UNKNOWN) break;
                if (kind == CombatPlanner.CellKind.WATER) {
                    if (opts.observedTravel() || drop > limit) return;
                    double waterDropCost = opts.allowDigging ? 55.0 : (16.0 + drop * 2.5);
                    out.add(new Step(from, new BlockPos(nx, ly, nz), MoveKind.DROP, List.of(), List.of(), waterDropCost));
                    return;
                }
                if (kind == CombatPlanner.CellKind.HAZARD) return;
                if (kind == CombatPlanner.CellKind.SOLID) {
                    // Landed on solid at ly; feet are at ly + 1!
                    int landY = ly + 1;
                    if (landY < y) {
                        int dropDist = y - landY;
                        double fallPenalty = opts.observedTravel() ? (dropDist >= 3 ? 14 : dropDist == 2 ? 8 : 0) : 0;
                        out.add(new Step(from, new BlockPos(nx, landY, nz), MoveKind.DROP, List.of(), List.of(),
                            6.5 + dropDist * 2.2 + fallPenalty));
                        return;
                    }
                    // Flat ground (landY == y): fall through to allow STAIR_DOWN excavation!
                    break;
                }
                if (kind != CombatPlanner.CellKind.PASSABLE) return;
            }
        }

        // Second: staircase excavation down by 1 block! (Clear (nx,y+1,nz), (nx,y,nz), (nx,y-1,nz) -> stand at (nx,y-1,nz) on (nx,y-2,nz))
        if (!opts.allowDigging || !opts.allowTerrainDigging || (opts.observedTravel() && !opts.crossing())) return;
        // A pillar followed immediately by a cut stair ends level with the
        // original tread. It can otherwise bypass the doorway's exit check,
        // spending a block and three cuts to move one column. Let the original
        // horizontal edge prove that opening. Natural drops were checked above.
        if (opts.crossing() && prevStep != null && prevStep.kind() == MoveKind.PILLAR) return;
        int cdx = nx - from.getX();
        int cdz = nz - from.getZ();
        // NEVER reverse back into the immediately previous column on STAIR_DOWN — neither within a plan
        // NOR across replans (preferStairDx/Dz) — otherwise A* destroys its own stair tread and drills a 1x2 vertical chimney!
        if (prevStep != null && (prevStep.kind() == MoveKind.STAIR_DOWN || prevStep.kind() == MoveKind.DROP)
                && nx == prevStep.from().getX() && nz == prevStep.from().getZ()) {
            return;
        }
        if (prevStep == null && (opts.preferStairDx != 0 || opts.preferStairDz != 0)
                && cdx == -opts.preferStairDx && cdz == -opts.preferStairDz) {
            return;
        }
        int ny = y - 1;
        var floorKind = p.getCellKind(nx, ny - 1, nz);
        boolean floorOk = floorKind != CombatPlanner.CellKind.UNKNOWN
            ? floorKind == CombatPlanner.CellKind.SOLID : opts.allowHypotheses;
        if (!floorOk) return;
        if (p.isNearKnownLava(nx, ny, nz) || p.isNearKnownLava(nx, ny - 1, nz)) return;

        List<BlockPos> breaks = new ArrayList<>(3);
        double digCost = 0.0;

        // Break top-to-bottom so headroom stays clear and sand/gravel is caught cleanly
        double cHead = cellDigCost(p, player, nx, y + 1, nz, opts);
        if (cHead < 0) return;
        if (cHead > 0) { breaks.add(new BlockPos(nx, y + 1, nz)); digCost += cHead; }

        double cMid = cellDigCost(p, player, nx, y, nz, opts);
        if (cMid < 0) return;
        if (cMid > 0) { breaks.add(new BlockPos(nx, y, nz)); digCost += cMid; }

        double cLow = cellDigCost(p, player, nx, ny, nz, opts);
        if (cLow < 0) return;
        if (cLow > 0) { breaks.add(new BlockPos(nx, ny, nz)); digCost += cLow; }

        if (breaks.isEmpty()) return;
        // Never undercut an enclosed underground 2-tall column (1x2 chimney!), while ALWAYS allowing
        // starting a fresh staircase down from open flat surface ground (where sky/air extends above)!
        if (cHead == 0.0 && cMid == 0.0) {
            BlockState roof3 = p.getObserved(nx, y + 3, nz);
            BlockState roof4 = p.getObserved(nx, y + 4, nz);
            boolean enclosedUndergroundRoof = (roof3 != null && !Perception.isPassable(roof3))
                || (roof4 != null && !Perception.isPassable(roof4));
            if (enclosedUndergroundRoof) return;
        }
        // Favor continuing straight along the same walkable 45-degree staircase heading across steps AND replans,
        // penalize carving a 1-block trench into an open cave floor when natural walkable steps exist nearby,
        // and strongly penalize undercutting a column whose y+1 is already air!
        double turnPenalty = 0.0;
        if (prevStep != null && prevStep.kind() == MoveKind.STAIR_DOWN) {
            int pdx = prevStep.to().getX() - prevStep.from().getX();
            int pdz = prevStep.to().getZ() - prevStep.from().getZ();
            if (pdx != cdx || pdz != cdz) turnPenalty = 12.0;
        } else if (prevStep == null && (opts.preferStairDx != 0 || opts.preferStairDz != 0)) {
            if (opts.preferStairDx != cdx || opts.preferStairDz != cdz) turnPenalty = 12.0;
        }
        if (cHead == 0.0 && cMid == 0.0 && cLow > 0.0) {
            // Breaking ONLY the floor block in an open cave/room: heavily penalize so A* walks over to
            // a natural 1-block step-down nearby instead of chopping random holes into the cave floor!
            turnPenalty += openFloorTrenchPenalty();
        }
        if (cHead == 0.0 && cMid > 0.0) {
            BlockState aboveHead = p.getObserved(nx, y + 2, nz);
            BlockState roof3 = p.getObserved(nx, y + 3, nz);
            if (aboveHead != null && Perception.isPassable(aboveHead)
                    && roof3 != null && !Perception.isPassable(roof3)) {
                turnPenalty += 28.0;
            }
        }
        out.add(new Step(from, new BlockPos(nx, ny, nz), MoveKind.STAIR_DOWN, breaks, List.of(), 7.5 + digCost + turnPenalty));
    }

    private static boolean safeDiagonalShoulder(Perception p, int sx, int y, int sz, int landY, boolean ascending) {
        if (!columnClear(p, sx, y, sz)) return false;
        if (ascending && !p.isDryPassable(sx, y + 2, sz)) return false;
        // Support must be witnessed dry solid within at most a 1-block slope below min(y, landY) — never a cliff or fluid.
        int maxDown = Math.max(1, y - landY + 1);
        for (int d = 1; d <= maxDown; d++) {
            var kind = p.getCellKind(sx, y - d, sz);
            if (kind == CombatPlanner.CellKind.UNKNOWN || kind == CombatPlanner.CellKind.HAZARD
                    || kind == CombatPlanner.CellKind.WATER) return false;
            if (kind == CombatPlanner.CellKind.SOLID) {
                return !isAdjacentToOpenLavaDrop(p, sx, y - d + 1, sz);
            }
            if (kind != CombatPlanner.CellKind.PASSABLE) return false;
        }
        return false;
    }

    private static void tryDiagonal(Perception p, BlockPos from, int nx, int y, int nz,
                                    boolean inWater, Options opts, List<Step> out) {
        if (inWater) return;
        int x = from.getX(), z = from.getZ();
        if (columnClear(p, nx, y, nz) && p.isSolidGeometry(nx, y - 1, nz)) {
            if (!safeDiagonalShoulder(p, nx, y, z, y, false)
                    || !safeDiagonalShoulder(p, x, y, nz, y, false)) return;
            double cost = 4.2 * Math.sqrt(2) + (isAdjacentToOpenLavaDrop(p, nx, y, nz) ? 36 : 0);
            out.add(new Step(from, new BlockPos(nx, y, nz), MoveKind.DIAGONAL, List.of(), List.of(), cost));
        } else if (opts.observedTravel() && p.isSolidGeometry(nx, y, nz)
                && columnClear(p, nx, y + 1, nz) && p.isDryPassable(x, y + 2, z)
                && safeDiagonalShoulder(p, nx, y, z, y + 1, true)
                && safeDiagonalShoulder(p, x, y, nz, y + 1, true)
                && !isAdjacentToOpenLavaDrop(p, nx, y + 1, nz)) {
            out.add(new Step(from, new BlockPos(nx, y + 1, nz), MoveKind.STEP_UP, List.of(), List.of(), 9.5));
        } else if (columnClear(p, nx, y, nz)) {
            // Natural hillside diagonal descent (1-2 blocks) when both shoulders are safe dry slope treads.
            int limit = Math.min(2, opts.maxDrop);
            for (int drop = 1; drop <= limit; drop++) {
                int ly = y - drop;
                var at = p.getCellKind(nx, ly, nz);
                if (at != CombatPlanner.CellKind.PASSABLE) return;
                var floor = p.getCellKind(nx, ly - 1, nz);
                if (floor == CombatPlanner.CellKind.UNKNOWN || floor == CombatPlanner.CellKind.HAZARD
                        || floor == CombatPlanner.CellKind.WATER) return;
                if (floor == CombatPlanner.CellKind.SOLID) {
                    if (!safeDiagonalShoulder(p, nx, y, z, ly, false)
                            || !safeDiagonalShoulder(p, x, y, nz, ly, false)
                            || isAdjacentToOpenLavaDrop(p, nx, ly, nz)) return;
                    double dropPenalty = opts.observedTravel() && drop >= 2 ? 8 : 0;
                    out.add(new Step(from, new BlockPos(nx, ly, nz), MoveKind.DROP, List.of(), List.of(),
                        7.6 + drop * 2.1 + dropPenalty));
                    return;
                }
            }
        }
    }

    private void tryPillarUp(Perception p, ClientPlayerEntity player, BlockPos from, boolean builtSupport,
                             int remaining, Goal goal, Options opts, List<Step> out) {
        int x = from.getX(), y = from.getY(), z = from.getZ();
        // Never pillar directly off an interactive workstation/container: right-clicking opens its GUI.
        if (!builtSupport && interactiveSupport(p.getObserved(x, y - 1, z))) return;
        if (opts.crossing()) {
            BlockState feet = p.getObserved(from);
            if (!dry(feet) || !feet.isReplaceable()
                    || !hasClimbTarget(p, from, remaining, goal, opts)) return;
        } else if (opts.observedTravel()) {
            // Don't spend a block just to gain altitude under an unseen or inaccessible lip.
            boolean exit = false;
            for (int[] d : CARDINALS) {
                int nx = x + d[0], nz = z + d[1];
                if (Perception.isSolidSupport(p.getObserved(nx, y + 1, nz))
                        && columnClear(p, nx, y + 2, nz) && dry(p.getObserved(x, y + 3, z))) {
                    exit = true;
                    break;
                }
            }
            if (!exit || isAdjacentToOpenLavaDrop(p, x, y, z)) return;
        }
        // A climb through a buried ceiling has no lateral retreat from
        // falling gravel. Keep open-air pillars and ordinary stairs usable.
        if (player != null && FoodRecovery.critical(player.getHealth(), player.getHungerManager().getFoodLevel())
                && !dry(p.getObserved(x, y + 2, z))) return;
        double headCost = cellDigCost(p, player, x, y + 2, z, opts);
        if (headCost < 0) return;
        List<BlockPos> breaks = headCost > 0 ? List.of(new BlockPos(x, y + 2, z)) : List.of();
        if (!breaks.isEmpty() && !opts.allowDigging) return;
        // Prefer walking up an existing walkable staircase over tunneling a new vertical pillar shaft through solid rock!
        double baseCost = breaks.isEmpty() ? 18.0 : 30.0;
        out.add(new Step(from, new BlockPos(x, y + 1, z), MoveKind.PILLAR, breaks, List.of(from), baseCost + headCost));
    }

    private static boolean hasClimbTarget(Perception p, BlockPos from, int remaining, Goal goal, Options opts) {
        int x = from.getX(), z = from.getZ();
        for (int rise = 1; rise <= remaining; rise++) {
            int y = from.getY() + rise;
            if (!dry(p.getObserved(x, y + 1, z))) return false;
            if (opts.construction == Construction.ACCESS && goal.isSatisfied(x, y, z)) return true;
            if (!dry(p.getObserved(x, y + 2, z))) return false;
            for (int[] d : CARDINALS) {
                int nx = x + d[0], nz = z + d[1];
                // The exit step itself checks tools and headroom; leaves may need a cut at the lip.
                if (Perception.isSolidSupport(p.getObserved(nx, y, nz))
                        && p.getObserved(nx, y + 1, nz) != null && p.getObserved(nx, y + 2, nz) != null) return true;
            }
        }
        return false;
    }

    private void tryDigStraightDown(Perception p, ClientPlayerEntity player, BlockPos from, Options opts, List<Step> out) {
        int x = from.getX(), y = from.getY(), z = from.getZ();
        BlockState below = p.getObserved(x, y - 1, z);
        BlockState below2 = p.getObserved(x, y - 2, z);
        if (below == null || !Perception.isSolidSupport(below)) return;
        if (below2 != null && !Perception.isSolidSupport(below2)) return;
        double dig = cellDigCost(p, player, x, y - 1, z, opts);
        if (dig <= 0) return;
        out.add(new Step(from, new BlockPos(x, y - 1, z), MoveKind.DIG_DOWN,
            List.of(new BlockPos(x, y - 1, z)), List.of(), 10.0 + dig));
    }

    private static boolean columnClear(Perception p, int x, int y, int z) {
        return p.isDryPassable(x, y, z) && p.isDryPassable(x, y + 1, z);
    }

    static boolean dry(BlockState state) {
        return Perception.isPassable(state) && state.getFluidState().isEmpty();
    }

    private static boolean interactiveSupport(BlockState state) {
        return state != null && (state.hasBlockEntity() || state.isOf(Blocks.CRAFTING_TABLE)
            || state.getBlock() instanceof net.minecraft.block.BedBlock);
    }

    static boolean protectedBlock(BlockState state) {
        // Obsidian supports a placement just like stone. Keep it off excavation paths.
        return interactiveSupport(state) || Doorway.panel(state) || state != null && state.isOf(Blocks.OBSIDIAN);
    }

    static boolean travelObstacle(BlockState state, ClientPlayerEntity player) {
        return travelObstacle(state, hasSuitableHotbarTool(player, state));
    }

    static boolean travelObstacle(BlockState state, boolean equipped) {
        if (state.getBlock() instanceof LeavesBlock || state.isOf(Blocks.SNOW) || state.isOf(Blocks.SNOW_BLOCK)
                || state.isOf(Blocks.DIRT) || state.isOf(Blocks.GRASS_BLOCK) || state.isIn(BlockTags.DIRT)
                || state.isOf(Blocks.GRAVEL) || state.isOf(Blocks.SAND) || state.isOf(Blocks.CLAY)) return true;
        return (state.isIn(BlockTags.BASE_STONE_OVERWORLD) || state.isOf(Blocks.STONE)
                || state.isOf(Blocks.SANDSTONE) || state.isOf(Blocks.COBBLESTONE))
            && equipped;
    }

    /**
     * Cost to clear a single cell:
     *  - 0.0 if already passable
     *  - -1.0 if forbidden (unbreakable, hazard, adjacent lava/fluid, or unobserved without hypotheses)
     *  - >0.0 estimated break ticks + terrain penalty if diggable
     */
    // A dry cut relies on the opened cell staying clear. Ordinary ice over
    // rock or water can instead place a source. Leave swimming exits open.
    static boolean risksMelt(BlockState state, boolean swimming) {
        return !swimming && state != null && state.getBlock() instanceof net.minecraft.block.IceBlock;
    }

    private double cellDigCost(Perception p, ClientPlayerEntity player, int x, int y, int z, Options opts) {
        BlockState st = p.getObserved(x, y, z);
        if (st == null) {
            var phys = p.getPhysicalKind(x, y, z);
            if (phys == CombatPlanner.CellKind.PASSABLE) return 0.0;
            if (phys == CombatPlanner.CellKind.HAZARD || phys == CombatPlanner.CellKind.WATER) return -1.0;
            if (!opts.allowHypotheses || !opts.allowDigging) return -1.0;
            // Never hypothesize digging through unobserved rock without a pickaxe unless in emergency bare-handed escape!
            boolean hasPick = hasSuitableHotbarTool(player, Blocks.STONE.getDefaultState());
            if (!hasPick && !opts.allowBareHandedRock) return -1.0;
            // Explicit terrain hypothesis: unobserved underground cell assumed diggable rock/soil.
            // Allow digging both downward AND upward back to surface elevation (up to Y=66 or playerY+16)!
            int maxHypY = player != null ? Math.max(player.getBlockY() + 16, 66) : 66;
            if (y > maxHypY) return -1.0;
            return hasPick ? (14.0 + estimatedStoneDigTicks(player) * 0.4) : 95.0;
        }
        if (Perception.isPassable(st) && st.getFluidState().isEmpty()) return 0.0;
        if (!opts.allowDigging) return -1.0;
        if (Perception.isHazardBlock(st) || Perception.isUnbreakable(st) || !st.getFluidState().isEmpty()) return -1.0;
        if (p.isNearKnownLava(x, y, z)) return -1.0;
        // Avoid opening water pockets from the side or above unless already in water trying to dig out!
        boolean alreadyInWater = player != null && player.isTouchingWater();
        if (risksMelt(st, alreadyInWater)) return -1.0;
        if (!alreadyInWater && p.isNearKnownFluidAboveOrSide(x, y, z)) return -1.0;
        if (alreadyInWater) {
            BlockState aboveWater = p.getObserved(x, y + 1, z);
            if (aboveWater != null && !aboveWater.getFluidState().isEmpty()) return -1.0;
        }
        BlockState above = p.getObserved(x, y + 1, z);
        if (protectedBlock(st) || protectedBlock(above)) return -1.0;
        boolean falling = above != null && above.getBlock() instanceof FallingBlock;
        if (falling && player != null && player.getHealth() <= 6 && y >= player.getBlockY()) return -1.0;
        if (opts.observedTravel()) {
            if (falling || !travelObstacle(st, player)) return -1.0;
            double ticks = Math.ceil(30 * st.getHardness(null, BlockPos.ORIGIN) / bestHotbarSpeed(player, st));
            // Clearing blocking leaves/snow stays cheap; prefer walking along open slopes over punching sand/dirt.
            boolean foliage = st.getBlock() instanceof LeavesBlock || st.isOf(Blocks.SNOW) || st.isOf(Blocks.SNOW_BLOCK);
            return (foliage ? 5 : 35) + Math.max(2, ticks);
        }
        // Strongly avoid undermining falling sand/gravel directly overhead when climbing out or cutting passages.
        double gravelPenalty = falling ? (player != null && y >= player.getBlockY() ? 90.0 : 20.0) : 0.0;

        if (st.isOf(Blocks.SNOW) || st.isOf(Blocks.SNOW_BLOCK)) return 4.0;
        if (st.getBlock() instanceof LeavesBlock) return 6.0; // cheap to clear blocking tree leaves
        // Surface navigation must walk over hills instead of carving pointless dirt/rock trenches!
        if (!opts.allowTerrainDigging) return -1.0;
        if (st.isIn(BlockTags.DIRT) || st.isOf(Blocks.GRAVEL) || st.isOf(Blocks.SAND) || st.isOf(Blocks.CLAY)) {
            return 22.0 + gravelPenalty;
        }
        if (st.isIn(BlockTags.LOGS)) return 18.0;
        if (st.isOf(Blocks.OBSIDIAN)) return -1.0; // never casually tunnel through obsidian!

        // Hard rock / sandstone / terracotta / ore: require a suitable pickaxe unless escaping trapped underground bare-handed!
        double hardness = Math.max(0.2, st.getHardness(null, BlockPos.ORIGIN));
        if (st.isToolRequired() && !hasSuitableHotbarTool(player, st)) {
            if (!opts.allowBareHandedRock || hardness > 3.5 || HeldMining.needsHarvest(st)) return -1.0;
            return 110.0 + gravelPenalty;
        }
        // Never zigzag a staircase around harvestable coal or iron ore right in its path.
        if (hasSuitableHotbarTool(player, st) && (st.isIn(BlockTags.COAL_ORES) || st.isIn(BlockTags.IRON_ORES))) {
            hardness = Math.min(hardness, 1.2);
        }
        double speed = bestHotbarSpeed(player, st);
        double breakTicks = Math.min(90.0, (hardness * 30.0) / Math.max(1.0, speed));
        return rockDigCost(breakTicks, gravelPenalty);
    }

    /** Pure cost helper: breaking solid rock must always lose to walking ~8-10 blocks around an open cave ledge. */
    static double rockDigCost(double breakTicks, double gravelPenalty) {
        return 28.0 + breakTicks * 1.15 + gravelPenalty;
    }

    /** Extra penalty when carving a 1-block STAIR_DOWN pit into a flat open cave floor instead of walking to a step-down. */
    static double openFloorTrenchPenalty() {
        return 26.0;
    }

    private static double estimatedStoneDigTicks(ClientPlayerEntity player) {
        if (player == null) return 30.0;
        double speed = bestHotbarSpeed(player, Blocks.STONE.getDefaultState());
        return speed <= 1.0 ? 80.0 : (45.0 / speed);
    }

    static boolean hasSuitableHotbarTool(ClientPlayerEntity player, BlockState state) {
        if (player == null) return false;
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getStack(i).isSuitableFor(state)) return true;
        }
        return false;
    }

    private static double bestHotbarSpeed(ClientPlayerEntity player, BlockState state) {
        if (player == null) return 1.0;
        double best = 1.0;
        for (int i = 0; i < 9; i++) {
            var stack = player.getInventory().getStack(i);
            if (!state.isToolRequired() || stack.isSuitableFor(state)) {
                best = Math.max(best, stack.getMiningSpeedMultiplier(state));
            }
        }
        return best;
    }

    private static boolean shouldBridgeGap(Perception p, int nx, int y, int nz, BlockState dstBelow) {
        boolean belowIsFluid = !dstBelow.getFluidState().isEmpty();
        BlockState d1 = p.getObserved(nx, y - 2, nz);
        boolean floorAtMinus1Solid = d1 != null && Perception.isSolidSupport(d1);
        boolean passableDryAtMinus1 = d1 != null && Perception.isPassable(d1) && d1.getFluidState().isEmpty();
        BlockState d2 = passableDryAtMinus1 ? p.getObserved(nx, y - 3, nz) : null;
        boolean floorAtMinus2Solid = d2 != null && Perception.isSolidSupport(d2);
        return shouldBridgeOverDrop(belowIsFluid, floorAtMinus1Solid, passableDryAtMinus1, floorAtMinus2Solid);
    }

    /** Package-private predicate: only bridge when crossing fluid, a hazard/unknown abyss, or a >=3-block drop. */
    static boolean shouldBridgeOverDrop(boolean belowIsFluid, boolean floorAtMinus1Solid,
                                        boolean passableDryAtMinus1, boolean floorAtMinus2Solid) {
        if (belowIsFluid) return true;
        if (floorAtMinus1Solid) return false;
        if (passableDryAtMinus1 && floorAtMinus2Solid) return false;
        return true;
    }

    // Sight rays need not have sampled every air cell between the deck and a deep lava pool.
    private static boolean overKnownLava(Perception p, int x, int y, int z) {
        int highest = Integer.MIN_VALUE;
        for (BlockPos lava : p.observedLava()) {
            if (lava.getX() == x && lava.getZ() == z && lava.getY() < y) highest = Math.max(highest, lava.getY());
        }
        if (highest == Integer.MIN_VALUE) return false;
        for (int floor = y - 1; floor > highest; floor--) {
            if (Perception.isSolidSupport(p.getObserved(x, floor, z))) return false;
        }
        return true;
    }

    /** True when open lava or fire sits directly below (nx, y, nz) within 8 blocks with no solid floor above it. */
    private static boolean hasLavaBelow(Perception p, int nx, int y, int nz) {
        for (int drop = 1; drop <= 8; drop++) {
            BlockState below = p.getObserved(nx, y - drop, nz);
            if (below == null) return false;
            if (below.getFluidState().isIn(FluidTags.LAVA) || below.isOf(Blocks.FIRE) || below.isOf(Blocks.SOUL_FIRE)) {
                return true;
            }
            if (Perception.isSolidSupport(below)) return false;
        }
        return false;
    }

    /** True when walking at (nx, y, nz) puts an open drop directly over lava on any cardinal edge. */
    static boolean isAdjacentToOpenLavaDrop(Perception p, int nx, int y, int nz) {
        for (int[] d : CARDINALS) {
            int ax = nx + d[0];
            int az = nz + d[1];
            BlockState adjFeet = p.getObserved(ax, y, az);
            if (adjFeet != null && (adjFeet.getFluidState().isIn(FluidTags.LAVA)
                    || adjFeet.isOf(Blocks.FIRE) || adjFeet.isOf(Blocks.SOUL_FIRE))) return true;
            BlockState adjBelow = p.getObserved(ax, y - 1, az);
            if (adjFeet != null && Perception.isPassable(adjFeet)
                    && (adjBelow == null || !Perception.isSolidSupport(adjBelow))
                    && hasLavaBelow(p, ax, y, az)) {
                return true;
            }
        }
        return false;
    }

    static boolean besideCliff(Perception p, BlockPos feet) {
        int y = feet.getY();
        for (int[] d : CARDINALS) {
            int x = feet.getX() + d[0], z = feet.getZ() + d[1];
            if (dry(p.getObserved(x, y - 1, z)) && dry(p.getObserved(x, y, z))
                    && dry(p.getObserved(x, y - 2, z)) && dry(p.getObserved(x, y - 3, z))) return true;
        }
        return false;
    }

    /** True when there is no observed solid floor or water within 5 blocks below (nx, y-1, nz). */
    private static boolean isDeepAbyssBelow(Perception p, int nx, int y, int nz) {
        for (int drop = 2; drop <= 6; drop++) {
            BlockState below = p.getObserved(nx, y - drop, nz);
            if (below == null) return true; // unobserved chasm — treat conservatively as deep!
            if (Perception.isSolidSupport(below) || below.getFluidState().isIn(FluidTags.WATER)) {
                return false;
            }
        }
        return true;
    }

    /** Package-private bridge cost: cheap over water/shallow drops, steep over deep lethal chasms. */
    static double bridgeStepCost(boolean belowIsFluid, boolean deepAbyss, boolean prevWasBridge) {
        if (belowIsFluid || !deepAbyss) return 28.0;
        return prevWasBridge ? 130.0 : 85.0;
    }

    private static int sq(int v) { return v * v; }
}
