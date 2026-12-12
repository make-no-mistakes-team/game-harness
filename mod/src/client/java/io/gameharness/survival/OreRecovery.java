package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A cut is a reason to look for loot, not proof of a pickup. Keep this independent of tool and task lifetimes. */
final class OreRecovery {
    record Cut(MiningFace.Kind kind, BlockPos pos, int tick) {}

    private static final MiningFace.Kind[] KINDS = MiningFace.Kind.values();
    private final List<Cut> unpaid = new ArrayList<>();
    private final List<BlockPos> blocked = new ArrayList<>();
    private final int[] due = new int[KINDS.length];
    private final int[] carried = new int[KINDS.length];
    private int spent;
    private int inspecting;
    private int seenId = -1;
    private Vec3d sighting;
    private int seenTick;

    static Item drop(MiningFace.Kind kind) {
        return switch (kind) {
            case IRON -> Items.RAW_IRON;
            case COAL -> Items.COAL;
            case DIAMOND -> Items.DIAMOND;
            case GOLD -> Items.RAW_GOLD;
            default -> throw new IllegalArgumentException("Expected ore");
        };
    }

    static String outcome(int before, int have, int requested) {
        if (have >= requested) return "completed";
        return have > before ? "partial" : "failed";
    }

    Cut first() { return unpaid.isEmpty() ? null : unpaid.getFirst(); }

    void confirm(MiningFace.Kind kind, BlockPos pos, int tick, int beforeCut) {
        if (unpaid.size() == 16) remove(0);
        if (due[kind.ordinal()]++ == 0) carried[kind.ordinal()] = beforeCut;
        unpaid.add(new Cut(kind, pos.toImmutable(), tick));
    }

    /** Count only positive changes of the right item. A merged stack can settle several nearby cuts at once. */
    void reconcile(Inventory inventory, Vec3d feet, int tick) {
        while (!unpaid.isEmpty() && tick - first().tick > 720) remove(0);
        for (MiningFace.Kind kind : KINDS) {
            int index = kind.ordinal();
            if (due[index] == 0) continue;
            int now = inventory.count(drop(kind));
            int gained = now - carried[index];
            carried[index] = now;
            while (gained-- > 0 && due[index] > 0) {
                int nearest = -1;
                // A pickup at the other end of a cave is not evidence that this cut was swept.
                double best = 3.5 * 3.5;
                for (int j = 0; j < unpaid.size(); j++) {
                    Cut cut = unpaid.get(j);
                    if (cut.kind != kind) continue;
                    double distance = horizontalDistanceSq(feet, cut.pos);
                    if (distance < best) {
                        best = distance;
                        nearest = j;
                    }
                }
                if (nearest < 0) break;
                if (kind == first().kind) sighting = null;
                remove(nearest);
            }
        }
    }

    private static double horizontalDistanceSq(Vec3d point, BlockPos pos) {
        double dx = point.x - pos.getX() - .5, dz = point.z - pos.getZ() - .5;
        return dx * dx + dz * dz;
    }

    // Snapshot the optical sighting, never an entity reference that would keep tracking it through walls.
    boolean observe(Item item, int id, Vec3d pos, int tick) {
        Cut cut = first();
        if (cut == null || item != drop(cut.kind) || pos.y > cut.pos.getY() + 1.5
                || pos.y < cut.pos.getY() - 6 || horizontalDistanceSq(pos, cut.pos) > 2.5 * 2.5
                || id != seenId && sighting != null && tick - seenTick <= 5) return false;
        seenId = id;
        sighting = pos;
        seenTick = tick;
        return true;
    }

    /** One shared movement budget, plus a short look per missed landing. Neither is renewed by a plan change. */
    boolean pursue() {
        if (unpaid.isEmpty()) return false;
        if (++spent > 100) clear();
        else if (++inspecting > (sighting == null ? 26 : 50)) remove(0);
        return !unpaid.isEmpty();
    }

    Vec3d aim(int feetY, int tick, Predicate<BlockPos> support) {
        if (sighting != null && tick - seenTick <= 20) return sighting;
        sighting = null;
        BlockPos cut = first().pos;
        // Look down from a ceiling cut. The estimated landing is a gaze target only, never a foothold.
        for (int y = cut.getY(); y >= feetY - 2; y--) {
            BlockPos floor = new BlockPos(cut.getX(), y - 1, cut.getZ());
            if (support.test(floor)) return Vec3d.ofBottomCenter(floor.up());
        }
        return new Vec3d(cut.getX() + .5, Math.min(feetY, cut.getY()), cut.getZ() + .5);
    }

    void unreachable(BlockPos step) { blocked.add(step); }

    void abandonFirst() { remove(0); }

    /** A drop in a one-high pocket can be collected from the neighbouring tread. Never require digging it out. */
    BlockPos stance(Vec3d aim, BlockPos feet, Predicate<BlockPos> safe) {
        BlockPos target = BlockPos.ofFloored(aim);
        BlockPos best = null;
        double score = Double.POSITIVE_INFINITY;
        if (Math.abs(target.getY() - feet.getY()) <= 1 && !blocked.contains(target) && safe.test(target)) return target;
        for (int dy = 0; dy >= -2; dy--) {
            for (int x = -1; x <= 1; x++) {
                for (int z = -1; z <= 1; z++) {
                    BlockPos p = target.add(x, dy, z);
                    if (Math.abs(aim.x - p.getX() - .5) > 1.4 || Math.abs(aim.z - p.getZ() - .5) > 1.4
                            || aim.y - p.getY() > 2.2) continue;
                    double cost = horizontalDistanceSq(aim, p) + dy * dy + .1 * p.getSquaredDistance(feet);
                    if (cost < score && !blocked.contains(p) && safe.test(p)) {
                        score = cost;
                        best = p;
                    }
                }
            }
        }
        if (best != null) return best;
        // The landing itself may still be occluded. Move one witnessed tread closer to inspect it.
        score = horizontalDistanceSq(aim, feet);
        for (var side : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            BlockPos p = feet.offset(side);
            double distance = horizontalDistanceSq(aim, p);
            if (distance < score && !blocked.contains(p) && safe.test(p)) {
                score = distance;
                best = p;
            }
        }
        return best;
    }

    private void remove(int index) {
        due[unpaid.remove(index).kind.ordinal()]--;
        if (index == 0) resetFocus();
        if (unpaid.isEmpty()) spent = 0;
    }

    private void resetFocus() {
        blocked.clear();
        inspecting = 0;
        sighting = null;
        seenId = -1;
    }

    void clear() {
        unpaid.clear();
        java.util.Arrays.fill(due, 0);
        spent = 0;
        resetFocus();
    }
}
