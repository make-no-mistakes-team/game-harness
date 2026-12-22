package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

/** A witnessed harvest anchors a brief pickup attempt. Only inventory can settle it. */
final class HarvestPickup {
    enum Result { APPROACH, WAIT, GAINED, EXPIRED, RELEASE }
    private static final int DROP_TICKS = 12, CROWN_TICKS = 22;

    static final Pathfinder.Options WALK = new Pathfinder.Options(false, true, false,
        false, false, true, 1, 0);

    final TaskRunner.Task owner;
    final BlockPos plant;
    final Item item;
    final boolean timber;
    final int started;
    private final Set<BlockPos> tried = new HashSet<>();
    private int previous, gained, seenAt, id = -1, waiting, failures;
    private boolean needsBreak, confirmedCut, landed, waterborne;
    private Vec3d aim;
    private Box stack;

    HarvestPickup(TaskRunner.Task owner, BlockPos plant, Item item, int count, int tick, boolean needsBreak) {
        this.owner = owner;
        this.plant = plant.toImmutable();
        this.item = item;
        timber = item.getDefaultStack().isIn(ItemTags.LOGS);
        this.needsBreak = needsBreak;
        previous = count;
        started = seenAt = tick;
        aim = Vec3d.ofBottomCenter(plant);
        stack = Box.of(aim.add(0, .125, 0), .25, .25, .25);
    }

    static Item produce(BlockState plant) {
        if (plant.isIn(BlockTags.LOGS)) return plant.getBlock().asItem();
        if (plant.isOf(Blocks.SWEET_BERRY_BUSH)) return Items.SWEET_BERRIES;
        if (plant.isOf(Blocks.CAVE_VINES) || plant.isOf(Blocks.CAVE_VINES_PLANT)) return Items.GLOW_BERRIES;
        if (plant.isOf(Blocks.CARROTS)) return Items.CARROT;
        if (plant.isOf(Blocks.POTATOES)) return Items.POTATO;
        if (plant.isOf(Blocks.BEETROOTS)) return Items.BEETROOT;
        return plant.isOf(Blocks.MELON) ? Items.MELON_SLICE : null;
    }

    boolean confirmed(BlockPos broken, int tick, BlockState state) {
        if (!needsBreak) return true;
        if (tick != started + 1 || !plant.equals(broken) || state == null || produce(state) != item) return false;
        needsBreak = false;
        confirmedCut = true;
        return true;
    }

    boolean waitingForBreak() { return needsBreak; }

    static boolean canCollectTimber(float health, int food) {
        return health > 8 && !FoodRecovery.needed(health, food);
    }

    private boolean nearSource(Vec3d at) {
        var offset = at.subtract(Vec3d.ofCenter(plant));
        // An upper trunk's drop can fall several blocks. Watching a fall
        // doesn't authorize following it off the edge.
        return timber ? offset.horizontalLengthSquared() <= 4 && offset.y >= -6 && offset.y <= 1.5
            : offset.lengthSquared() <= 9;
    }

    // Keep a snapshot, never an entity handle. A stack merge can change the
    // visible ID but cannot renew the overall pursuit.
    boolean observe(Item what, int entity, Vec3d at, Box box, int tick) {
        return observe(what, entity, at, box, tick, true);
    }

    boolean observe(Item what, int entity, Vec3d at, Box box, int tick, boolean onGround) {
        return observe(what, entity, at, box, tick, onGround, false);
    }

    boolean observe(Item what, int entity, Vec3d at, Box box, int tick, boolean onGround, boolean inWater) {
        if (what != item || !nearSource(at)
                || id >= 0 && id != entity && tick - seenAt <= 4) return false;
        id = entity;
        aim = at;
        stack = box;
        landed = onGround;
        waterborne = timber && inWater;
        seenAt = tick;
        return true;
    }

    Vec3d aim() { return aim; }
    int gained() { return gained; }
    int id() { return id; }
    boolean waterborne() { return waterborne; }
    void routeFailed() { failures++; }

    boolean aboveLeaves(Perception sight, double feetY) {
        return timber && id >= 0 && aim.y - feetY > .5
            && LedgeExit.dryLeaf(sight.getObserved(BlockPos.ofFloored(aim).down()));
    }

    static boolean atWaterline(Box stack, double feetY) {
        return stack.maxY > feetY - .5 && stack.minY <= feetY + .5;
    }

    // A floating log can drift. Only this tick's water contact can justify
    // walking along the bank. A falling log still needs a landing.
    Vec3d watchFall(int tick, double feetY) {
        if (waterborne ? tick == seenAt && atWaterline(stack, feetY) : landed) return null;
        double lower = Math.min(Math.max(0, aim.y - feetY), .35 * (tick - seenAt));
        return aim.subtract(0, lower, 0);
    }

    /** Waiting for a landing doesn't require aiming down at a stack falling
     * into our pickup box. Only inventory can confirm that we caught it. */
    boolean waitForTimber(int tick, Box body, boolean grounded, boolean raised, Consumer<Vec3d> look) {
        Vec3d view = raised ? aim : watchFall(tick, body.minY);
        if (view == null) return false;
        boolean underCut = confirmedCut && grounded && !raised && !waterborne && plant.getY() >= body.maxY
            && tick - started <= (id < 0 ? DROP_TICKS : CROWN_TICKS) && stack.maxY > body.minY - .5
            && LeafPickup.touching(body, stack.offset(0, body.minY - stack.minY, 0));
        if (!underCut) look.accept(view);
        return true;
    }

    Result update(TaskRunner.Task work, int count, Vec3d position, Box body, int tick, boolean safe) {
        if (!safe || work != owner || needsBreak) return Result.RELEASE;
        if (tick - started > 72 || position.squaredDistanceTo(Vec3d.ofCenter(plant)) > 49) return Result.EXPIRED;
        int increase = count - previous;
        previous = count;
        boolean underFall = timber && !waterborne && !landed && aim.y > position.y
            && position.subtract(aim).horizontalLengthSquared() <= 6.25;
        if (increase > 0 && (position.squaredDistanceTo(aim) <= 6.25 || underFall)) {
            gained = increase;
            return Result.GAINED;
        }
        // A drop from the crown can take longer than the ordinary pickup
        // delay. Only wait the extra fall time while still below the cut.
        if (timber && id < 0 && tick - started > (underFall ? CROWN_TICKS : DROP_TICKS)) return Result.EXPIRED;
        if (tick - seenAt > 32 || failures >= 4) return Result.EXPIRED;
        BlockPos feet = BlockPos.ofFloored(position);
        if (!tried.contains(feet) && LeafPickup.touching(body, stack)) {
            if (++waiting <= 14) return Result.WAIT;
            tried.add(feet);
            if (tried.size() >= 2) return Result.EXPIRED;
        }
        waiting = 0;
        return Result.APPROACH;
    }

    Vec3d contactPoint(BlockPos feet) {
        var center = Vec3d.ofBottomCenter(feet);
        return center.add(Math.clamp(aim.x - center.x, -.14, .14), 0, Math.clamp(aim.z - center.z, -.14, .14));
    }

    // Search all supported collection cells. The plant itself can be a
    // thorn bush, and the geometrically nearest side may be unreachable.
    Pathfinder.Goal contact(Vec3d position, Box body, Predicate<BlockPos> safe) {
        var from = BlockPos.ofFloored(position);
        double distance = Vec3d.ofBottomCenter(from).squaredDistanceTo(aim);
        return new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                var feet = new BlockPos(x, y, z);
                return !tried.contains(feet) && safe.test(feet)
                    && LeafPickup.touching(body.offset(contactPoint(feet).subtract(position)), stack);
            }

            public boolean allowsStep(Pathfinder.Step step) {
                if (waterborne && step.kind() != Pathfinder.MoveKind.WALK
                        && step.kind() != Pathfinder.MoveKind.DIAGONAL) return false;
                return step.to().getSquaredDistance(plant) <= 49
                    && step.to().getY() >= from.getY() - (timber ? 3 : 1)
                    && safe.test(step.to());
            }

            public boolean acceptsPartial(int x, int y, int z) {
                return !waterborne && aim.squaredDistanceTo(x + .5, y, z + .5) < distance;
            }

            public double heuristic(int x, int y, int z) {
                return Pathfinder.ticksEstimate(x, y, z, plant.getX(), plant.getY(), plant.getZ());
            }
        };
    }
}
