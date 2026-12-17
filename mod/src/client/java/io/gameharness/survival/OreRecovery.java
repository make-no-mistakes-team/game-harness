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
    static final class Cut {
        private final MiningFace.Kind kind;
        private final BlockPos pos;
        private final int tick;
        private int seenId = -1;
        private Vec3d sighting;
        private int seenTick;

        Cut(MiningFace.Kind kind, BlockPos pos, int tick) {
            this.kind = kind;
            this.pos = pos.toImmutable();
            this.tick = tick;
        }

        MiningFace.Kind kind() { return kind; }
        BlockPos pos() { return pos; }
    }

    private static final MiningFace.Kind[] KINDS = MiningFace.Kind.values();
    private final List<Cut> unpaid = new ArrayList<>();
    private final List<BlockPos> blocked = new ArrayList<>();
    private final int[] due = new int[KINDS.length];
    private final int[] carried = new int[KINDS.length];
    private int spent, idle, inspecting, failures, lastPursuit;
    private int routeCuts = -1;
    private double closest = Double.POSITIVE_INFINITY;
    private BlockPos inspectingFrom;

    static Item drop(MiningFace.Kind kind) {
        return switch (kind) {
            case IRON -> Items.RAW_IRON;
            case COAL -> Items.COAL;
            case DIAMOND -> Items.DIAMOND;
            case GOLD -> Items.RAW_GOLD;
            default -> throw new IllegalArgumentException("Expected ore");
        };
    }

    static boolean isOreDrop(Item item) {
        return item == Items.RAW_IRON || item == Items.RAW_GOLD || item == Items.COAL || item == Items.DIAMOND;
    }

    /** A task may run out of exposed blocks before the last item leaves pickup delay. */
    String outcome(MiningFace.Kind kind, int before, int have, int requested, int tick) {
        if (settling(kind, tick)) return null;
        if (have >= requested) return "completed";
        return have > before ? "partial" : "failed";
    }

    Cut first() { return unpaid.isEmpty() ? null : unpaid.getFirst(); }

    int pending(MiningFace.Kind kind) { return due[kind.ordinal()]; }

    // Sample before attacking, not on confirmation. A previous drop can enter the pack during
    // this swing; reconcile's newer count must survive even if it just settled the last claim.
    void beginCut(MiningFace.Kind kind, Inventory inventory) {
        if (pending(kind) == 0) carried[kind.ordinal()] = inventory.count(drop(kind));
    }

    void confirm(MiningFace.Kind kind, BlockPos pos, int tick) {
        if (unpaid.size() == 16) remove(0);
        due[kind.ordinal()]++;
        unpaid.add(new Cut(kind, pos, tick));
    }

    /** Count only positive changes of the right item. A merged stack can settle several nearby cuts at once. */
    void reconcile(Inventory inventory, Vec3d feet, int tick) {
        // A suspended craft, combat or a second face is not a failed pickup attempt.
        while (!unpaid.isEmpty() && tick - first().tick >= 6000) remove(0);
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
                    if (cut.kind != kind || feet.y < cut.pos.getY() - 7 || feet.y > cut.pos.getY() + 2) continue;
                    double distance = horizontalDistanceSq(feet, cut.pos);
                    if (distance < best) {
                        best = distance;
                        nearest = j;
                    }
                }
                if (nearest < 0) break;
                int id = unpaid.get(nearest).seenId;
                if (id >= 0) {
                    for (Cut cut : unpaid) if (cut.seenId == id) cut.sighting = null;
                }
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
        boolean matched = false;
        for (Cut cut : unpaid) {
            if (item != drop(cut.kind) || pos.y > cut.pos.getY() + 1.5
                    || pos.y < cut.pos.getY() - 6 || horizontalDistanceSq(pos, cut.pos) > 2.5 * 2.5
                    || id != cut.seenId && cut.sighting != null && tick - cut.seenTick <= 5) continue;
            cut.seenId = id;
            cut.sighting = pos;
            cut.seenTick = tick;
            matched = true;
        }
        return matched;
    }

    /** Charge only active attempts on this claim. Neither a jump nor a replan renews the clock. */
    boolean pursue(BlockPos groundedFeet, int cuts, int tick) {
        if (unpaid.isEmpty()) return false;
        double distance = groundedFeet == null ? closest : groundedFeet.getSquaredDistance(first().pos);
        if (distance < closest || routeCuts >= 0 && cuts > routeCuts) {
            closest = Math.min(closest, distance);
            idle = failures = 0;
        }
        routeCuts = cuts;
        lastPursuit = tick;
        if (++idle > 140 || ++spent > 420) abandonFirst();
        return !unpaid.isEmpty();
    }

    boolean committed(int tick) {
        return !unpaid.isEmpty() && (tick - unpaid.getLast().tick <= MiningFace.PICKUP_GRACE
            || spent > 0 && tick - lastPursuit <= 4);
    }

    boolean settling(MiningFace.Kind kind, int tick) {
        if (pending(kind) == 0) return false;
        if (first().kind == kind && spent > 0 && tick - lastPursuit <= 4) return true;
        for (int i = unpaid.size() - 1; i >= 0; i--) {
            Cut cut = unpaid.get(i);
            if (tick - cut.tick > MiningFace.PICKUP_GRACE) break;
            if (cut.kind == kind) return true;
        }
        return false;
    }

    Vec3d aim(int feetY, int tick, Predicate<BlockPos> support) {
        Cut claim = first();
        if (claim.sighting != null && tick - claim.seenTick <= 180) return claim.sighting;
        BlockPos cut = claim.pos;
        // Look down from a ceiling cut. The estimated landing is a gaze target only, never a foothold.
        for (int y = cut.getY(); y >= feetY - 2; y--) {
            BlockPos floor = new BlockPos(cut.getX(), y - 1, cut.getZ());
            if (support.test(floor)) return Vec3d.ofBottomCenter(floor.up());
        }
        return new Vec3d(cut.getX() + .5, Math.min(feetY, cut.getY()), cut.getZ() + .5);
    }

    void routeFailed() {
        if (lastPursuit - first().tick > MiningFace.PICKUP_GRACE && ++failures >= 4) abandonFirst();
    }

    void abandonFirst() { remove(0); }

    /** Let A* choose among all contact cells, including ones it can open or build.
     * The goal does not grant footing: each intervening step still needs a safe plan. */
    Pathfinder.Goal contact(Vec3d aim, Predicate<BlockPos> safe) {
        BlockPos target = BlockPos.ofFloored(aim);
        return new Pathfinder.Goal() {
            @Override public boolean isSatisfied(int x, int y, int z) {
                if (Math.abs(aim.x - x - .5) > 1.4 || Math.abs(aim.z - z - .5) > 1.4
                        || aim.y < y - .2 || aim.y - y > 2.2) return false;
                var feet = new BlockPos(x, y, z);
                return !blocked.contains(feet) && safe.test(feet);
            }

            @Override public double heuristic(int x, int y, int z) {
                return Pathfinder.ticksEstimate(x, y, z, target.getX(), target.getY(), target.getZ());
            }
        };
    }

    /** Give the item time to fall and leave pickup delay, then try another side of the pocket. */
    void inspect(BlockPos feet) {
        if (!feet.equals(inspectingFrom)) {
            inspectingFrom = feet.toImmutable();
            inspecting = 0;
        }
        if (++inspecting == 20) blocked.add(inspectingFrom);
    }

    private void remove(int index) {
        due[unpaid.remove(index).kind.ordinal()]--;
        if (index == 0) resetFocus();
    }

    private void resetFocus() {
        blocked.clear();
        spent = idle = inspecting = failures = 0;
        routeCuts = -1;
        closest = Double.POSITIVE_INFINITY;
        inspectingFrom = null;
    }

    void clear() {
        unpaid.clear();
        java.util.Arrays.fill(due, 0);
        resetFocus();
    }
}
