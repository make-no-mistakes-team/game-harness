package io.gameharness.survival;

import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.Direction;

/** Surface observations are a reason to inspect a possible roof.
 * They say nothing about air or the height of the landing below it. */
final class StrongholdRoof {
    static boolean witnessed(Perception sight, BlockPos feet, int since) {
        for (var p : BlockPos.iterate(feet.add(-6, -3, -6), feet.add(6, 1, 6))) {
            if (p.getSquaredDistance(feet) > 36 || !sight.witnessedSince(p, since)
                    || !RoomTrail.brick(sight.remembered(p)) || !LavaSurvey.tread(sight, p.up())) continue;
            for (var side : Direction.Type.HORIZONTAL) {
                var other = p.offset(side);
                if (RoomTrail.brick(sight.remembered(other)) && sight.witnessedSince(other, since)
                        && LavaSurvey.tread(sight, other.up())) return true;
            }
        }
        return false;
    }

    private BlockPos rim, hole, landing;
    private int started;
    private String status;
    boolean active() { return hole != null; }
    String status() { return status; }

    static BlockPos candidate(BlockPos feet, Perception sight, Predicate<BlockPos> permitted) {
        if (!LavaSurvey.tread(sight, feet) || !LavaSearch.safeColumn(sight, feet)) return null;
        // An actual built corridor deserves walking before any excavation.
        int walls = 0;
        for (var d : Direction.Type.HORIZONTAL) {
            var p = feet.offset(d);
            if (RoomTrail.door(sight.remembered(p)) || RoomTrail.clue(sight.remembered(p.up()))
                    || RoomTrail.clue(sight.remembered(p.up(2)))) walls++;
        }
        if (walls != 0) return null;
        for (var d : Direction.Type.HORIZONTAL) {
            var p = feet.offset(d);
            if (!RoomTrail.brick(sight.remembered(p.down())) || !LavaSurvey.tread(sight, p)
                    || !LavaSearch.safeColumn(sight, p) || !permitted.test(p.down())) continue;
            boolean masonry = false;
            for (var side : Direction.Type.HORIZONTAL) {
                var other = p.offset(side);
                if (RoomTrail.brick(sight.remembered(other.down())) && LavaSurvey.tread(sight, other)) masonry = true;
            }
            if (masonry) return p;
        }
        return null;
    }

    void open(BlockPos feet, BlockPos at, int tick) {
        rim = feet;
        hole = at;
        started = tick;
        status = "checking the roof from the side";
    }

    // The full descent column has to be known before live validation.
    // Unknown, water, portal blocks and long drops all fail closed.
    static BlockPos floorBelow(BlockPos hole, Function<BlockPos, BlockState> read) {
        for (int i = 1; i <= 6; i++) {
            var p = hole.down(i);
            var state = read.apply(p);
            if (RoomTrail.floor(state)) return i < 3 ? null : p.up();
            if (state == null || !state.isAir()) return null;
        }
        return null;
    }

    private boolean safeCut(BlockPos p, ClientPlayerEntity player, ClientWorld world, Perception sight,
                            Predicate<BlockPos> allowed) {
        return (p.equals(hole.down()) || p.equals(hole.down(2)) && Pathfinder.dry(sight.remembered(hole.down())))
            && player.isOnGround() && rim.equals(player.getBlockPos()) && !MiningFace.supports(player.getBoundingBox(), p)
            && RoomTrail.floor(sight.remembered(rim.down())) && world.getBlockState(rim.down()) == sight.remembered(rim.down())
            && RoomTrail.brick(sight.remembered(p)) && world.getBlockState(p) == sight.remembered(p)
            && Outlook.safeToLook(sight.activeThreats(player), sight.hasIncomingArrow()) && allowed.test(p);
    }

    private String stop(String why) {
        hole = null;
        status = why;
        return "partial";
    }

    String tick(ClientPlayerEntity player, ClientWorld world, Perception sight, Motor motor, int tick,
                BooleanSupplier current, Predicate<BlockPos> allowed) {
        if (landing != null && player.isOnGround() && landing.equals(sight.walkingFeet(player))) {
            hole = null;
            status = "landed inside the opening";
            return null;
        }
        if (!current.getAsBoolean() || tick - started > 120 || player.getHealth() < 16
                || !Outlook.safeToLook(sight.activeThreats(player), sight.hasIncomingArrow()))
            return stop("roof approach interrupted");
        if (landing != null) {
            if (!landing.equals(floorBelow(hole, sight::remembered))
                    || !landing.equals(floorBelow(hole, world::getBlockState)))
                return stop("roof landing changed");
            if (player.isOnGround() && !rim.equals(player.getBlockPos()) && !hole.equals(player.getBlockPos()))
                return stop("left the selected roof opening");
            status = "dropping through the checked opening";
            motor.moveToLanding(landing);
            return null;
        }

        if (!player.isOnGround() || !rim.equals(player.getBlockPos())
                || !RoomTrail.floor(sight.remembered(rim.down()))) return stop("lost independent roof footing");
        Vec3d along = Vec3d.of(hole.subtract(rim));
        Vec3d center = Vec3d.ofBottomCenter(rim);
        for (int i = 1; i <= 2; i++) {
            var p = hole.down(i);
            var state = sight.remembered(p);
            if (state != null && state.isAir()) continue;
            if (!RoomTrail.brick(state)) break;
            if (MiningFace.supports(player.getBoundingBox(), hole.down())) {
                motor.moveToward(center, false, false, true, false);
                status = "stepping clear of the roof cut";
                return null;
            }
            if (!safeCut(p, player, world, sight, allowed)) return stop("cannot safely cut roof at " + p.toShortString());
            status = "opening the roof at " + p.toShortString();
            motor.minePassage(p, () -> current.getAsBoolean() && hole != null
                && safeCut(p, player, world, sight, allowed) && player.getMainHandStack().isSuitableFor(world.getBlockState(p))
                && player.getMainHandStack().getMaxDamage() - player.getMainHandStack().getDamage() > 2);
            return null;
        }

        var pad = floorBelow(hole, sight::remembered);
        if (pad != null && pad.equals(floorBelow(hole, world::getBlockState))
                && LavaSearch.safeColumn(sight, pad) && sight.witnessedSince(pad.down(), tick - 3)) {
            landing = pad;
            motor.moveToLanding(pad);
            return null;
        }
        status = "checking the depth below the roof";
        var edge = center.add(along.multiply(.36));
        if (player.getPos().squaredDistanceTo(edge) > .005) motor.moveToward(edge, false, false, true, false);
        else motor.requestSneak();
        var far = Vec3d.ofCenter(hole).add(along.multiply(.36));
        motor.inspectFooting(far.add(0, -4, 0));
        for (int i = 1; i <= 6; i++) sight.inspectWaterline(far.add(0, -i, 0));
        return null;
    }
}
