package io.gameharness.survival;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** Clear only an observed, non-loadbearing occupant of the exact destination.
 * Never transfer permission to the block behind it or to the supporting tread. */
final class PlacementClearance {
    record Result(boolean blocked, String detail) {}

    /** A failed contact is local to the same target, witness and viewpoint. */
    record Barrier(BlockPos target, BlockState seen, BlockPos feet, String detail) {
        String obstacle(BlockPos now, BlockState observed) {
            if (observed != null && observed != seen) return null;
            if (now.getSquaredDistance(feet) > 4 && now.getSquaredDistance(target) <= 16) return null;
            return detail;
        }
    }

    private final PortalOpening search = new PortalOpening();
    private BlockPos target;
    private int started, checkingSince = -1;
    private Cover cover;
    private String checking;

    String obstacle() { return checking; }
    boolean workingAt(BlockPos p) { return p.equals(target); }

    void clear() {
        target = null;
        checking = null;
        checkingSince = -1;
        cover = null;
        search.reset();
    }

    static boolean removable(BlockState state) {
        if (state == null || state.isAir() || !state.getFluidState().isEmpty() || state.hasBlockEntity()
                || Perception.isHazardBlock(state) || Perception.isUnbreakable(state)
                || state.getBlock() instanceof FallingBlock || state.contains(Properties.DOUBLE_BLOCK_HALF)) return false;
        return (ShoreWaterfall.light(state) || state.isOf(Blocks.SOUL_TORCH) || state.isOf(Blocks.SOUL_WALL_TORCH)
                || (state.isReplaceable() || state.isIn(BlockTags.SMALL_FLOWERS))
                    && state.getHardness(null, BlockPos.ORIGIN) == 0)
            && state.getCollisionShape(EmptyBlockView.INSTANCE, BlockPos.ORIGIN).isEmpty();
    }

    // Doors and other two-cell blocks share the same half property. Only
    // soft, replaceable grass and ferns have this two-cell permission.
    static BlockPos companion(BlockPos p, BlockState state) {
        if (state == null || !state.isReplaceable() || !(state.isOf(Blocks.TALL_GRASS) || state.isOf(Blocks.LARGE_FERN))
                || !state.contains(Properties.DOUBLE_BLOCK_HALF) || !state.getFluidState().isEmpty()
                || !state.getCollisionShape(EmptyBlockView.INSTANCE, p).isEmpty()) return null;
        return state.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER ? p.down() : p.up();
    }

    static boolean candidate(BlockPos p, BlockState state) {
        return removable(state) || companion(p, state) != null;
    }

    static boolean replaceDirectly(BlockPos p, BlockState state, boolean named, BooleanSupplier placementRay) {
        return !named && state.isReplaceable() && companion(p, state) == null
            && (!removable(state) || placementRay.getAsBoolean());
    }

    record Cover(BlockPos cell, BlockState state, BlockPos other, BlockState mate) {
        static Cover observed(BlockPos p, Function<BlockPos, BlockState> seen) {
            var state = seen.apply(p);
            if (removable(state)) return new Cover(p, state, null, null);
            var other = companion(p, state);
            if (other == null) return null;
            var mate = seen.apply(other);
            if (mate == null || !mate.isOf(state.getBlock()) || !p.equals(companion(other, mate))) return null;
            return new Cover(p, state, other, mate);
        }

        List<BlockPos> contacts() { return other == null ? List.of(cell) : List.of(cell, other); }

        PortalOpening.Step direct(PortalOpening search, BlockPos feet, Predicate<BlockPos> reachable) {
            for (var p : contacts()) {
                var step = new PortalOpening.Step(feet, p, true);
                if (search.available(step) && reachable.test(p)) return step;
            }
            return null;
        }

        boolean safeToBreak(Function<BlockPos, BlockState> seen, Function<BlockPos, BlockState> live,
                            BlockPos support, Box body, Predicate<BlockPos> besideFluid, Predicate<BlockPos> allowed) {
            if (seen.apply(cell) != state || live.apply(cell) != state) return false;
            if (other == null) return allowed.test(cell) && outsideBody(cell, support, body)
                && safe(cell, state, live.apply(cell), support, live.apply(cell.up()), besideFluid.test(cell));
            if (seen.apply(other) != mate || live.apply(other) != mate || !cell.equals(companion(other, mate))
                    || !other.equals(companion(cell, state)) || !mate.isOf(state.getBlock())) return false;
            for (var p : contacts()) {
                var above = live.apply(p.up());
                if (!outsideBody(p, support, body) || !allowed.test(p) || !stable(above, besideFluid.test(p))) return false;
            }
            return true;
        }

        boolean clear(Function<BlockPos, BlockState> seen, Function<BlockPos, BlockState> live) {
            for (var p : contacts()) {
                var sample = seen.apply(p);
                if (sample == null || !sample.isAir() || sample != live.apply(p)) return false;
            }
            return true;
        }

        Map<BlockPos, PortalWorksite.Walk> approaches(PortalCaster.CellProbe probe, BlockPos feet) {
            var cells = contacts();
            return PortalWorksite.walks(probe, feet, 5, Set.of(), (a, b) ->
                !cells.contains(b) && !cells.contains(b.up()) && !probe.exposedDrop(a, b));
        }
    }

    static boolean safe(BlockPos p, BlockState seen, BlockState live, BlockPos support,
                        BlockState above, boolean besideFluid) {
        return !p.equals(support) && seen == live && removable(live) && stable(above, besideFluid);
    }

    private static boolean stable(BlockState above, boolean besideFluid) {
        return !besideFluid && above != null && above.getFluidState().isEmpty() && !(above.getBlock() instanceof FallingBlock);
    }

    static String describe(BlockPos p, BlockState observed) {
        String material = observed == null ? "unverified cell" : Registries.BLOCK.getId(observed.getBlock()).getPath();
        return material + " at " + p.toShortString();
    }

    /** A player leaning over a torch can overlap its XZ footprint without
     * placing weight on it. Keep the actual support and body volume intact. */
    static boolean outsideBody(BlockPos p, BlockPos floor, Box body) {
        return !p.equals(floor) && !body.intersects(new Box(p));
    }

    private static boolean ready(ClientPlayerEntity player, ClientWorld world, Perception sight,
                                 Cover cover, Predicate<BlockPos> permitted) {
        var floor = player.supportingBlockPos.orElse(player.getBlockPos().down());
        return player.isOnGround() && !player.isTouchingWater() && !player.isInLava() && !player.isOnFire()
            && Perception.isSolidSupport(world.getBlockState(floor))
            && cover.safeToBreak(sight::getObserved, world::getBlockState, floor, player.getBoundingBox(),
                p -> sight.isNearKnownFluidAboveOrSide(p.getX(), p.getY(), p.getZ()), permitted);
    }

    private Result inspect(Perception sight, Motor motor, BlockPos p, int tick, String cell) {
        if (checkingSince < 0) checkingSince = tick;
        if (tick - checkingSince > 20) return new Result(true, "no fresh contact with " + cell);
        var point = Vec3d.ofCenter(p);
        motor.lookAtPoint(point, Motor.LookMode.FINE);
        sight.inspectWaterline(point);
        return new Result(false, "checking clearance at " + p.toShortString());
    }

    /** Null releases the placement back to the caller, which must re-acquire its own face. */
    Result tick(ClientPlayerEntity player, ClientWorld world, Perception sight, Motor motor, RouteExecutor route,
                BlockPos p, int tick, boolean named, Predicate<BlockPos> permitted) {
        if (!p.equals(target)) {
            clear();
            target = p;
            started = tick;
        }
        var state = world.getBlockState(p);
        var seen = sight.getObserved(p);
        if (state.isAir() && (cover == null ? !named || seen == state
                : search.cleared(tick, cover.clear(sight::getObserved, world::getBlockState)))) {
            clear();
            return null;
        }
        if (cover == null && replaceDirectly(p, state, named, () -> motor.findPlacementHit(p) != null)) {
            clear();
            return null;
        }
        String cell = describe(p, state == seen ? seen : null);
        checking = "placement clearance unconfirmed for " + cell;
        if (tick - started > 90) return new Result(true, "no confirmed clearance for " + cell);
        if (state != seen || state.isAir() || named && !sight.witnessedSince(p, tick - 20)) {
            if (cover != null && cover.other() != null && state == seen) {
                var mate = sight.getObserved(cover.other());
                if (mate == null || !mate.isAir()) return inspect(sight, motor, cover.other(), tick, cell);
            }
            return inspect(sight, motor, p, tick, cell);
        }
        var other = companion(p, seen);
        if (other != null && (sight.getObserved(other) == null || sight.getObserved(other) != world.getBlockState(other)))
            return inspect(sight, motor, other, tick, cell);
        checkingSince = -1;
        if (cover == null) cover = Cover.observed(p, sight::getObserved);
        if (cover == null || cover.state() != state) return new Result(true, "placement blocked by " + cell);
        if (player.isOnGround() && cover.contacts().stream().anyMatch(permitted.negate()))
            return new Result(true, "unsafe to clear " + cell);
        var feet = player.getBlockPos();
        var step = search.active();
        if (step == null) {
            if (!player.isOnGround()) return new Result(false, "settling footing for " + cell);
            if (ready(player, world, sight, cover, permitted))
                step = cover.direct(search, feet, contact -> motor.findAimPoint(contact) != null);
            if (step == null) {
                var probe = PortalCaster.observedProbe(sight);
                var walks = cover.approaches(probe, feet);
                for (var contact : cover.contacts()) {
                    step = search.nonSupportingContact(probe, walks, contact);
                    if (step != null) break;
                }
            }
            if (step == null) return new Result(true, "no safe removal angle for " + cell);
            search.begin(step, tick);
            route.clear();
        }
        if (!feet.equals(step.stand())) {
            if (!route.hasPlan() && player.isOnGround()) {
                var probe = PortalCaster.observedProbe(sight);
                var walks = cover.approaches(probe, feet);
                if (walks.containsKey(step.stand())) route.setPlan(PortalWorksite.path(walks, step.stand()));
                else search.walkFailed();
            }
            if (route.hasPlan()) {
                var result = route.tick(tick, false);
                if (result == RouteExecutor.Status.INVALIDATED || result == RouteExecutor.Status.STUCK) search.walkFailed();
                if (result != RouteExecutor.Status.RUNNING) route.clear();
            }
            return new Result(false, "seeking a dry angle for " + cell);
        }
        route.clear();
        motor.requestSneak();
        if (!player.isOnGround()) return new Result(false, "settling footing for " + cell);
        if (!ready(player, world, sight, cover, permitted)) return new Result(true, "unsafe to clear " + cell);
        var contact = step.target();
        var aim = motor.findAimPoint(contact);
        if (search.stalled(tick, motor.breakingProgress(contact)) || aim == null) {
            search.finish(false);
            return new Result(false, "rechecking angle for " + cell);
        }
        if (player.isSneaking()) {
            var expected = cover;
            motor.minePassage(contact, () -> cover == expected && p.equals(target) && ready(player, world, sight, expected, permitted));
        } else motor.lookAtPoint(aim, Motor.LookMode.NORMAL);
        return new Result(false, "clearing " + cell);
    }
}
