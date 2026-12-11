package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.math.BlockPos;

/** A short-lived work face, separate from both navigation and the strategist's task queue. */
final class MiningFace {
    enum Kind {
        STONE, OTHER, IRON, COAL, DIAMOND, GOLD;

        boolean ore() { return this != STONE && this != OTHER; }
    }

    private BlockPos target;
    private Kind targetKind;
    private BlockPos cut;
    private Kind cutKind;
    private int started;
    private int progressTick;
    private BlockPos last;
    private Kind lastKind;
    private int lastTick;
    private int stoneBatch;
    private Kind vein;
    private final List<BlockPos> veinCuts = new ArrayList<>();
    private int veinStart;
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
        } else if (progress > 0.01f) {
            progressTick = tick;
        }
        target = goal.toImmutable();
        targetKind = kind;
        return tick - started <= 130 && tick - progressTick <= 45;
    }

    // Motor reports the previous attack before the planner sees air and discards the old target.
    boolean confirm(BlockPos broken, int tick) {
        if (cut == null || !cut.equals(broken) || tick <= started) return false;
        last = cut;
        lastKind = cutKind;
        lastTick = tick;
        approach = null;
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

    void expire(int tick) {
        // Expire a suspended action. A continuously attempted cut must instead hit request's failure
        // bound so the executor can retire that particular target rather than silently retrying.
        if (target != null && tick - progressTick > 130) abandonTarget();
        if (last != null && tick - lastTick > 100 && target == null) clear();
        if (vein != null && (tick - veinStart > 480 || veinCuts.size() >= 16)) endVein();
    }

    void abandonTarget() { target = cut = null; }

    private void endVein() {
        veinCuts.clear();
        approach = null;
        vein = null;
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
