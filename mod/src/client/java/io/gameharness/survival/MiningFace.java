package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

/** A short-lived work face, separate from both navigation and the strategist's task queue. */
final class MiningFace {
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

    /** A task may scout for an unspecified resource, but a deposit isn't a request to dig elsewhere. */
    static final class Pursuit {
        private BlockPos destination;
        private double closest;
        private int stalled;
        private int looking;
        private int nextSurvey;
        private final List<BlockPos> blocked = new ArrayList<>(2);

        boolean canSearchElsewhere(BlockPos requested) {
            return requested == null && destination == null;
        }

        void focus(BlockPos goal, BlockPos feet) {
            if (goal.equals(destination)) return;
            destination = goal.toImmutable();
            closest = goal.getSquaredDistance(feet);
            stalled = 0;
            nextSurvey = 0;
            blocked.clear();
        }

        boolean advance(BlockPos goal, BlockPos feet) {
            focus(goal, feet);
            double distance = goal.getSquaredDistance(feet);
            if (distance < closest) {
                closest = distance;
                stalled = 0;
            }
            return ++stalled <= 220;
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
    boolean awaitingDrop(int tick) { return last != null && tick - lastTick <= 14; }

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
