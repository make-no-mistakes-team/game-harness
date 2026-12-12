package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

/** A short-lived work face, separate from both navigation and the strategist's task queue. */
final class MiningFace {
    static final int PICKUP_GRACE = 14;

    enum Kind {
        STONE, OTHER, HARD, IRON, COAL, DIAMOND, GOLD;

        boolean ore() { return this != STONE && this != OTHER && this != HARD; }

        int requiredTier() {
            return switch (this) {
                case COAL -> 1;
                case IRON -> 2;
                case DIAMOND, GOLD -> 3;
                default -> 0;
            };
        }
    }

    static boolean needsCoal(int coal, int pending, int requested, int charcoal, int torches) {
        if (requested > 0) return coal + pending < requested;
        return coal + pending + charcoal < 6 && torches < 8;
    }

    /** A task may scout for an unspecified resource, but a deposit isn't a request to dig elsewhere. */
    static final class Pursuit {
        private BlockPos destination;
        private double closest;
        private int stalled;
        private int cuts, attempts, scanUntil, lastAdvance;
        private int looking;
        private int nextSurvey;
        private final List<BlockPos> blocked = new ArrayList<>(2);

        boolean canSearchElsewhere(BlockPos requested) {
            return requested == null && destination == null;
        }

        void focus(BlockPos goal, BlockPos feet) {
            if (goal.equals(destination)) return;
            destination = goal.toImmutable();
            closest = feet == null ? Double.POSITIVE_INFINITY : goal.getSquaredDistance(feet);
            stalled = looking = attempts = scanUntil = nextSurvey = 0;
            cuts = -1;
            blocked.clear();
        }

        boolean advance(BlockPos goal, BlockPos groundedFeet, int routeCuts, int tick) {
            focus(goal, groundedFeet);
            double distance = groundedFeet == null ? closest : goal.getSquaredDistance(groundedFeet);
            if (distance < closest || cuts >= 0 && routeCuts > cuts) {
                closest = Math.min(distance, closest);
                attempts = stalled = 0;
            }
            cuts = routeCuts;
            lastAdvance = tick;
            return ++stalled <= 220;
        }

        boolean committed(int tick) {
            return destination != null && stalled > 0 && stalled <= 220 && tick - lastAdvance <= 4;
        }

        // A failed edge is not a failed deposit. Inspect the next ledge from alternating bearings.
        boolean retry(int tick) {
            if (++attempts > 3) return false;
            scanUntil = tick + 12;
            return true;
        }

        boolean scanning(int tick) { return tick < scanUntil; }
        int scanOffset() { return attempts == 2 ? 45 : attempts == 3 ? -45 : 0; }
        boolean retrying() { return attempts > 0; }
        boolean tryWalk() { return attempts == 1; }

        Pathfinder.Goal nearerBank(BlockPos from, BlockPos target, Predicate<BlockPos> safe) {
            double radius = Math.sqrt(from.getSquaredDistance(target)) - 3;
            return new Pathfinder.Goal() {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    int dx = x - target.getX(), dy = y - target.getY(), dz = z - target.getZ();
                    return dx * dx + dy * dy + dz * dz <= radius * radius && safe.test(new BlockPos(x, y, z));
                }

                @Override public double heuristic(int x, int y, int z) {
                    return Pathfinder.ticksEstimate(x, y, z, target.getX(), target.getY(), target.getZ());
                }
            };
        }

        Pathfinder.Goal oreStance(BlockPos ore, Perception sight, Predicate<BlockPos> safe) {
            return new Pathfinder.Goal() {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    if (!pickupReach(ore, sight, x, y, z)) return false;
                    BlockPos feet = new BlockPos(x, y, z);
                    return !blocked.contains(feet) && safe.test(feet);
                }

                @Override public double heuristic(int x, int y, int z) {
                    return Pathfinder.ticksEstimate(x, y, z, ore.getX(), ore.getY() - 1, ore.getZ());
                }
            };
        }

        boolean anotherStance(BlockPos feet) {
            if (blocked.size() >= 2 || blocked.contains(feet)) return false;
            blocked.add(feet.toImmutable());
            return true;
        }

        Pathfinder.Goal stance(BlockPos target, boolean aboveWater, Predicate<BlockPos> dry) {
            Pathfinder.Goal reach = Pathfinder.Goal.interactReach(target, 3.4);
            return new Pathfinder.Goal() {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    if (!reach.isSatisfied(x, y, z) || aboveWater && y <= target.getY()) return false;
                    if (x == target.getX() && z == target.getZ() && y == target.getY() + 1) return false;
                    if (blocked.isEmpty() && dry == null) return true;
                    BlockPos feet = new BlockPos(x, y, z);
                    return !blocked.contains(feet) && (dry == null || dry.test(feet));
                }

                @Override public double heuristic(int x, int y, int z) {
                    return reach.heuristic(x, y, z);
                }
            };
        }

        // A generic resource survey scans the entire optical memory. Wait for a new ray sweep.
        boolean surveyDue(int tick) {
            if (tick < nextSurvey) return false;
            nextSurvey = tick + 4;
            return true;
        }

        boolean inspect() { return ++looking <= 24; }

        void reset() {
            destination = null;
            blocked.clear();
            looking = 0;
            nextSurvey = 0;
        }
    }

    /** A high cut must fall past its lip into pickup height. A high shelf requires climbing first. */
    static boolean pickupReach(BlockPos ore, Perception sight, int x, int y, int z) {
        int dx = Math.abs(ore.getX() - x), dz = Math.abs(ore.getZ() - z), dy = ore.getY() - y;
        if (dx > 1 || dz > 1 || dy < -1 || dy > 4 || dx + dz == 0 && dy < 2) return false;
        // Floor seams are mined from beside them, never by standing on the cut. Don't
        // send a drop down a known hole; unexposed base rock under a seam is still unknown.
        if (dx + dz > 0) {
            int floor = Math.min(ore.getY() - 1, y);
            if (dy > 0 && Pathfinder.dry(sight.getObserved(ore.getX(), y, ore.getZ()))) floor--;
            var below = sight.getObserved(ore.getX(), floor, ore.getZ());
            if (below != null && !Perception.isSolidSupport(below)) return false;
        }
        // A stance's own head cell is necessarily clear (or part of the planned opening).
        for (int h = ore.getY() - 1; h > (dx + dz == 0 ? y + 1 : y); h--) {
            if (!Pathfinder.dry(sight.getObserved(ore.getX(), h, ore.getZ()))) return false;
        }
        return true;
    }

    static boolean supports(Box box, BlockPos pos) {
        return pos.getY() < box.minY && pos.getY() + 1 >= box.minY - 0.1
            && pos.getX() < box.maxX && pos.getX() + 1 > box.minX
            && pos.getZ() < box.maxZ && pos.getZ() + 1 > box.minZ;
    }

    static boolean readyToCut(boolean grounded, boolean wet, boolean lava, int air) {
        return grounded && !wet && !lava && air >= 280;
    }

    private BlockPos target;
    private Kind targetKind;
    private BlockPos cut;
    private Kind cutKind;
    private int started;
    private int progressTick;
    private float damage;
    private BlockPos last;
    private Kind lastKind;
    private int lastTick;
    private int stoneBatch;
    private Kind vein;
    private final List<BlockPos> veinCuts = new ArrayList<>();
    private int veinStart;
    private int toolGraceUntil;
    private BlockPos approach;

    BlockPos target() { return target; }
    Kind targetKind() { return targetKind; }
    BlockPos cut() { return cut; }
    BlockPos last() { return last; }
    Kind vein() { return vein; }

    // A front/headroom cut is not the objective. Retain the objective while opening the passage.
    boolean request(BlockPos goal, Kind kind, BlockPos block, Kind material, int tick, float progress) {
        if (!block.equals(cut)) {
            started = progressTick = tick;
            cut = block.toImmutable();
            cutKind = material;
            damage = 0;
        } else if (progress > damage) {
            damage = progress;
            progressTick = tick;
        }
        target = goal.toImmutable();
        targetKind = kind;
        // A diamond pick needs about 188 uninterrupted ticks for obsidian on dry ground.
        return tick - started <= (material == Kind.HARD ? 280 : 130) && tick - progressTick <= 45;
    }

    boolean working(int tick) {
        return cut != null && damage > 0 && tick - progressTick <= 5;
    }

    // Motor reports the previous attack before the planner sees air and discards the old target.
    boolean confirm(BlockPos broken, int tick) {
        if (cut == null || !cut.equals(broken) || tick <= started) return false;
        last = cut;
        lastKind = cutKind;
        lastTick = tick;
        approach = null;
        toolGraceUntil = 0;
        if (cutKind == Kind.STONE) stoneBatch++;
        if (cutKind.ore()) {
            if (cutKind != vein || !connected(cut)) {
                veinCuts.clear();
                veinStart = tick;
                vein = cutKind;
            }
            veinCuts.add(cut);
        }
        if (cut.equals(target)) target = null;
        cut = null;
        return true;
    }

    boolean wasOreCut() { return last != null && lastKind.ore(); }
    boolean freshOpening(int tick) { return last != null && tick - lastTick < 4; }
    boolean awaitingDrop(int tick) { return last != null && tick - lastTick <= PICKUP_GRACE; }

    // At most one witnessed tread per opening. Commit to it, rather than changing direction on each
    // camera update. A successful cut (not a plan change) renews the short adjustment window.
    boolean canAdjust(int tick) { return wasOreCut() && vein != null && tick - lastTick < 18; }
    BlockPos approach() { return approach; }
    void approach(BlockPos step) { approach = step; }

    boolean connected(BlockPos candidate) {
        for (BlockPos p : veinCuts) {
            if (p.getSquaredDistance(candidate) <= 3) return true; // face, edge or corner
        }
        return false;
    }

    boolean atSite(Kind kind, BlockPos requested, BlockPos candidate) {
        return requested == null || candidate.getSquaredDistance(requested) <= 3
            || vein == kind && connected(requested) && connected(candidate);
    }

    boolean mined(Kind kind, BlockPos pos) { return vein == kind && veinCuts.contains(pos); }

    boolean batchStone(int carried, int goal) {
        return stoneBatch > 0 && stoneBatch < 3 && carried + stoneBatch < goal;
    }

    void allowPickup() { stoneBatch = 0; }

    // Swapping out a broken pick can include two recipes and packing up the table. The original
    // seam deadline still applies, and repeated failed crafts cannot keep extending the grace.
    void replacingPick(int tick) {
        if (vein != null && toolGraceUntil == 0) toolGraceUntil = tick + 240;
    }

    void expire(int tick) {
        // Expire a suspended action. A continuously attempted cut must instead hit request's failure
        // bound so the executor can retire that particular target rather than silently retrying.
        if (target != null && tick - progressTick > 130) abandonTarget();
        if (last != null && tick - lastTick > 100 && tick >= toolGraceUntil && target == null) clear();
        if (vein != null && (tick - veinStart > 480 || veinCuts.size() >= 16)) endVein();
    }

    void abandonTarget() { target = cut = null; }

    private void endVein() {
        veinCuts.clear();
        approach = null;
        vein = null;
        toolGraceUntil = 0;
    }

    void endTask() {
        if (target != null && !targetKind.ore()) abandonTarget();
        if (vein == null) last = null;
        allowPickup();
    }

    void clear() {
        endVein();
        abandonTarget();
        endTask();
    }

    /** Keep working the same wall even after walking into the previous cut to collect drops. */
    static double score(BlockPos last, BlockPos pos, double x, int feetY, double z, float yaw, boolean upperSolid) {
        double dx = pos.getX() + 0.5 - x;
        double dz = pos.getZ() + 0.5 - z;
        double horizontal = Math.hypot(dx, dz);
        double facing = horizontal < 0.1 ? 0 : (dz * Math.cos(Math.toRadians(yaw)) - dx * Math.sin(Math.toRadians(yaw))) / horizontal;
        double distance = last == null ? Double.POSITIVE_INFINITY : Math.sqrt(pos.getSquaredDistance(last));
        boolean column = last != null && last.getX() == pos.getX() && last.getZ() == pos.getZ();
        int dy = pos.getY() - feetY;
        double cost = TaskRunner.scoreAdjacentMineTarget(horizontal, dy, upperSolid, distance, column);
        // A two-high face beats mining up into the ceiling or down through the walking surface.
        if (dy < 0 || dy > 1) cost += 18;
        return cost + (1 - facing) * 7;
    }
}
