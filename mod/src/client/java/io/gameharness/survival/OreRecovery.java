package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A cut is a reason to look for loot, not proof of a pickup. Keep this independent of tool and task lifetimes. */
final class OreRecovery {
    // A missing path during the pickup delay is common when a cut has just
    // exposed a pocket. Leave time for the server to deliver a delayed stack.
    private static final int SETTLE_TICKS = 40;
    private static final int QUARRY_BATCH = 3;
    // Require a complete, dry walk. A broken stair tread can leave a
    // two-block drop. Never excavate or spend scaffolds for loose stone.
    static final Pathfinder.Options QUARRY_WALK =
        new Pathfinder.Options(false, true, false, false, false, true, 2, 0, 0, 0, false,
            Pathfinder.Construction.PASSAGE);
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
    private BlockPos armed;
    private MiningFace.Kind armedKind;
    private int armedTick;
    private boolean collecting, blockedQuarry, paidStone, changingWall;
    private int unpaidCuts;
    private BlockPos retryWall;
    private BlockPos missedPocket;
    private int missedTick, retryAt;

    static Item drop(MiningFace.Kind kind) {
        return switch (kind) {
            case STONE -> Items.COBBLESTONE;
            case DEEPSLATE -> Items.COBBLED_DEEPSLATE;
            case IRON -> Items.RAW_IRON;
            case COAL -> Items.COAL;
            case DIAMOND -> Items.DIAMOND;
            case GOLD -> Items.RAW_GOLD;
            default -> throw new IllegalArgumentException("Expected a mining drop");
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

    // Only arm this for an explicit quarry order. The motor publishes its
    // receipt next tick, possibly after the planner has retired the face.
    void armQuarry(MiningFace.Kind kind, BlockPos pos, Inventory inventory, int tick) {
        if (!kind.stone()) return;
        beginCut(kind, inventory);
        armed = pos.toImmutable();
        armedKind = kind;
        armedTick = tick;
    }

    boolean confirmQuarry(MiningFace.Kind kind, BlockPos pos, int tick) {
        if (armed == null || tick != armedTick + 1 || !armed.equals(pos) || kind != armedKind) return false;
        armed = null;
        boolean side = changingWall || blockedQuarry && pos.equals(retryWall);
        if (side) {
            // Only a completed alternative cut retires the failed approach.
            // Keep the old pocket excluded and settle this one immediately.
            missedPocket = first().pos;
            missedTick = tick;
            abandonFirst();
        }
        confirm(kind, pos, tick);
        if (side) collecting = true;
        return true;
    }

    boolean batchStone(int have, int requested) {
        return !collecting && !unpaid.isEmpty() && unpaid.size() < QUARRY_BATCH
            && have + unpaid.size() < requested;
    }

    boolean blockedQuarry() { return blockedQuarry; }
    boolean changingWall() { return changingWall; }
    boolean wantsPickup() { return first() != null && !changingWall; }

    /** Do not walk into a spill for stone. An inventory packet can still
     * settle this cut while we wait or approach one other safe wall. */
    enum QuarryAction { WAIT, RESELECT, STOP }

    QuarryAction unsafeLanding(int tick) {
        Cut cut = first();
        if (cut == null || !cut.kind.stone()) return QuarryAction.STOP;
        if (changingWall) return QuarryAction.RESELECT;
        collecting = true;
        missedPocket = cut.pos;
        missedTick = cut.tick;
        if (tick - cut.tick <= MiningFace.PICKUP_GRACE) return QuarryAction.WAIT;
        if (unpaid.size() > 1 || paidStone) {
            abandonFirst();
        } else if (unpaidCuts == 1) {
            blockedQuarry = false;
            changingWall = true;
            retryAt = tick;
        } else {
            blockedQuarry = true;
            return QuarryAction.STOP;
        }
        return QuarryAction.RESELECT;
    }

    // Revisions cannot renew the search or turn a failed first batch
    // into an open-ended series of unpaid cuts.
    boolean retryExpired(int tick, boolean hasFace) {
        return changingWall && (tick - retryAt > 120 || !hasFace && tick - first().tick > SETTLE_TICKS);
    }

    // One isolated miss does not exhaust a whole wall. Hold one adjacent
    // alternative through the swing. A second unpaid cut ends this attempt.
    BlockPos sideCut(BlockPos feet, Predicate<BlockPos> eligible) {
        if (!blockedQuarry || unpaidCuts != 1 || feet.getSquaredDistance(first().pos) > 9) return null;
        if (retryWall != null) return eligible.test(retryWall) ? retryWall : null;
        for (int height = 1; height >= 0; height--) {
            for (var side : Direction.Type.HORIZONTAL) {
                var cell = feet.offset(side).up(height);
                if (cell.getX() == first().pos.getX() && cell.getZ() == first().pos.getZ()) continue;
                if (eligible.test(cell)) return retryWall = cell;
            }
        }
        return null;
    }

    // Contact can require an unseen floor one level below us. Close one
    // verified step first and look down again, without claiming the drop.
    Pathfinder.Goal quarryView(BlockPos from, Vec3d aim, Predicate<BlockPos> safe) {
        BlockPos cut = first().pos;
        double best = Math.min(closest, from.getSquaredDistance(cut));
        double distance = Vec3d.ofBottomCenter(from).squaredDistanceTo(aim);
        return new Pathfinder.Goal() {
            @Override public boolean isSatisfied(int x, int y, int z) {
                var step = new BlockPos(x, y, z);
                return step.getSquaredDistance(cut) < best && Vec3d.ofBottomCenter(step).squaredDistanceTo(aim) < distance
                    && !blocked.contains(step) && safe.test(step);
            }

            @Override public boolean allowsStep(Pathfinder.Step step) {
                return step.from().equals(from) && step.to().getY() <= from.getY()
                    && step.toBreak().isEmpty() && step.toPlace().isEmpty();
            }

            @Override public double heuristic(int x, int y, int z) {
                return Pathfinder.ticksEstimate(x, y, z, cut.getX(), cut.getY(), cut.getZ());
            }
        };
    }

    boolean missedNearby(BlockPos candidate, int tick) {
        return missedPocket != null && tick - missedTick < 600 && candidate.getSquaredDistance(missedPocket) <= 3;
    }

    // Each variant needs at most one new slot in a three-block batch. A
    // pending stack cannot share that slot with a different material.
    boolean roomForQuarryCut(Inventory pack, MiningFace.Kind material) {
        int stone = pending(MiningFace.Kind.STONE) + (material == MiningFace.Kind.STONE ? 1 : 0);
        int slate = pending(MiningFace.Kind.DEEPSLATE) + (material == MiningFace.Kind.DEEPSLATE ? 1 : 0);
        int free = 0;
        var cobble = Items.COBBLESTONE.getDefaultStack();
        var deep = Items.COBBLED_DEEPSLATE.getDefaultStack();
        for (int i = 0; i < Math.min(36, pack.size()); i++) {
            ItemStack slot = pack.getStack(i);
            if (slot.isEmpty()) free++;
            else if (ItemStack.areItemsAndComponentsEqual(slot, cobble)) stone -= slot.getMaxCount() - slot.getCount();
            else if (ItemStack.areItemsAndComponentsEqual(slot, deep)) slate -= slot.getMaxCount() - slot.getCount();
            if (free >= (stone > 0 ? 1 : 0) + (slate > 0 ? 1 : 0)) return true;
        }
        return false;
    }

    // Sample before attacking, not on confirmation. A previous drop can enter the pack during
    // this swing; reconcile's newer count must survive even if it just settled the last claim.
    void beginCut(MiningFace.Kind kind, Inventory inventory) {
        if (pending(kind) == 0) carried[kind.ordinal()] = inventory.count(drop(kind));
    }

    void confirm(MiningFace.Kind kind, BlockPos pos, int tick) {
        if (unpaid.size() == 16) remove(0);
        if (kind.stone()) unpaidCuts++;
        due[kind.ordinal()]++;
        unpaid.add(new Cut(kind, pos, tick));
    }

    /** Count only positive changes of the right item. A merged stack can settle several nearby cuts at once. */
    void reconcile(Inventory inventory, Vec3d feet, int tick) {
        // A suspended craft, combat or a second face is not a failed pickup attempt.
        while (!unpaid.isEmpty() && tick - first().tick >= 6000) remove(0);
        // Moving on to another site releases an exhausted quarry. Renaming
        // work at the same face does not buy another batch.
        if ((changingWall || blockedQuarry) && feet.squaredDistanceTo(Vec3d.ofCenter(first().pos)) > 8 * 8) clear();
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
                    // A previous stack may arrive on the exact tick the motor
                    // confirms a nearer break. Prefer the already loose loot.
                    if (nearest >= 0 && cut.tick == tick && unpaid.get(nearest).tick < tick) continue;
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
                if (kind.stone()) {
                    paidStone = true;
                    unpaidCuts = 0;
                    retryWall = null;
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
        if (!wantsPickup() || blockedQuarry) return false;
        collecting = true;
        double distance = groundedFeet == null ? closest : groundedFeet.getSquaredDistance(first().pos);
        if (distance < closest || routeCuts >= 0 && cuts > routeCuts) {
            closest = Math.min(closest, distance);
            idle = failures = 0;
        }
        routeCuts = cuts;
        lastPursuit = tick;
        boolean stone = first().kind.stone();
        if (++idle > (stone ? 60 : 140) || ++spent > (stone ? 120 : 420)) exhaustApproach();
        return !unpaid.isEmpty() && !blockedQuarry;
    }

    boolean committed(int tick) {
        return wantsPickup() && !blockedQuarry && (tick - unpaid.getLast().tick <= MiningFace.PICKUP_GRACE
            || spent > 0 && tick - lastPursuit <= 4);
    }

    boolean settling(MiningFace.Kind kind, int tick) {
        if (pending(kind) == 0) return false;
        if (first().kind == kind && spent > 0 && tick - lastPursuit <= 4) return true;
        for (int i = unpaid.size() - 1; i >= 0; i--) {
            Cut cut = unpaid.get(i);
            if (tick - cut.tick > SETTLE_TICKS) break;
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
        if (lastPursuit - first().tick > SETTLE_TICKS && ++failures >= 4) exhaustApproach();
    }

    void abandonFirst() { remove(0); }

    private void exhaustApproach() {
        if (first().kind.stone() && unpaid.size() == 1) {
            // A dry batch needs new evidence. If some drops did arrive,
            // abandon the inaccessible pocket and work another face instead.
            if (!paidStone) {
                blockedQuarry = true;
                return;
            }
            missedPocket = first().pos;
            missedTick = lastPursuit;
        }
        abandonFirst();
    }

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
        if (unpaid.isEmpty()) changingWall = paidStone = collecting = blockedQuarry = false;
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
        unpaidCuts = 0;
        retryWall = null;
        changingWall = paidStone = collecting = blockedQuarry = false;
        missedPocket = null;
        armed = null;
        java.util.Arrays.fill(due, 0);
        resetFocus();
    }
}
