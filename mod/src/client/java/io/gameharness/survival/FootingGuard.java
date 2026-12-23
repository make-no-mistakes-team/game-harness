package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** Last check on the actual keys and residual motion, independent of who owns this tick. */
final class FootingGuard {
    enum Action { FREE, WALK, EDGE, BRAKE, RECOVER, STEER }
    private int recoveryTicks;
    private BlockPos takeoff;
    private BlockPos tread;
    private double peakY;
    private Vec3d steering;

    private final Function<BlockPos, BlockState> local;
    private final Function<BlockPos, BlockState> seen;
    private BlockPos waterContact;

    FootingGuard(Function<BlockPos, BlockState> local, Function<BlockPos, BlockState> seen) {
        this.local = local;
        this.seen = seen;
    }

    /** A stroke can lift the feet out of a waterfall before the current has stopped. */
    boolean recovering(Vec3d pos) {
        if (recoveryTicks <= 0) return false;
        recoveryTicks--;
        BlockPos feet = BlockPos.ofFloored(pos);
        return Math.abs(feet.getX() - waterContact.getX()) <= 1
            && Math.abs(feet.getZ() - waterContact.getZ()) <= 1
            && Math.abs(feet.getY() - waterContact.getY()) <= 1 && footing(feet, null) == null;
    }

    void reset() {
        recoveryTicks = 0;
        waterContact = null;
        takeoff = tread = null;
    }

    BlockPos waterContact() { return waterContact; }
    Vec3d steering() { return steering; }

    Action check(Vec3d pos, Vec3d velocity, double dx, double dz, boolean wet, boolean jump, BlockPos landing,
                 boolean grounded, float health) {
        // Sneak can stop a fall, but walking in a crouch still enters a
        // lava stream over solid ground. Include both shoulders in the
        // projected stride, even when the centre line runs beside the flow.
        if (grounded && !wet && (lavaInStride(pos, velocity, dx, dz)
                || enteringFire(pos, velocity, dx, dz, jump))) return Action.BRAKE;
        if (!grounded && !wet) return flight(pos, velocity, dx, dz);
        // Vanilla can still report grounded (or wet) when only the back edge of the body
        // touches the block. The center and the outgoing stride both have to be safe.
        BlockPos feet = BlockPos.ofFloored(pos);
        double lead = wet ? 4 : 2.5;
        double x = velocity.x * lead + dx * .62;
        double z = velocity.z * lead + dz * .62;
        double scale = Math.max(1, Math.max(Math.abs(x), Math.abs(z)) / .95);
        BlockPos next = BlockPos.ofFloored(pos.x + x / scale, pos.y, pos.z + z / scale);
        if (landing != null && health <= 10 && feet.getY() - landing.getY() > 3) landing = null;
        BlockPos ahead = footing(next, landing);
        if (wet) {
            reset();
            if (ahead != null) return Action.FREE;
            waterContact = touchingColumn(pos);
            if (waterContact != null) recoveryTicks = 4;
            return waterContact == null ? Action.FREE : Action.RECOVER;
        }
        recoveryTicks = 0;
        waterContact = null;
        BlockPos center = feet.equals(next) ? ahead : footing(feet, landing);
        if (center != null) {
            takeoff = feet;
            peakY = pos.y;
            tread = center;
        }
        // A hit can arrive before vanilla clears onGround. Sneak has no ledge clamp
        // with positive vertical motion; counter the impulse while we still can.
        if (velocity.y > .05) return flight(pos, velocity, dx, dz);
        if (center == null) return Action.EDGE;
        if (dx != 0 || dz != 0) {
            Action brush = clearCactus(pos, feet, x / scale, z / scale);
            if (brush != null) return brush;
        }

        // A turn can put this tick's stride in a different column from the longer
        // projection. Do not skip a missing corner on the way to a good endpoint.
        BlockPos stride = BlockPos.ofFloored(pos.x + velocity.x + .1 * dx, pos.y, pos.z + velocity.z + .1 * dz);
        if (!stride.equals(feet) && !stride.equals(next) && footing(stride, landing) == null) return Action.EDGE;
        // When only the trailing foot is on the lip, sneaking pins us there.
        // Finish a witnessed descent; the airborne guard brakes over its tread.
        if (center.getY() < feet.getY() && stride.equals(feet)
                && (feet.getX() + .5 - pos.x) * x + (feet.getZ() + .5 - pos.z) * z > 0) ahead = center;
        if (ahead == null) return Action.EDGE;
        // The heel may still be on the upper lip while a shoulder already
        // overhangs the stream. Check the newly exposed band before stepping off.
        if (ahead.getY() < feet.getY() && (x != 0 || z != 0)
                && sideLava(pos, pos.x + x / scale, pos.z + z / scale, ahead.getY(), feet.getY()) != null) {
            return Action.BRAKE;
        }
        tread = ahead;
        if (ahead.getY() < feet.getY()) return jump ? steer(dx, dz) : Action.WALK;
        if (jump && (dx != 0 || dz != 0)) {
            // A sprint jump carries several blocks. A one-block rise is not proof of runout.
            for (double d = 1.5; d <= 3; d += .75) {
                BlockPos beyond = BlockPos.ofFloored(pos.x + dx * d, pos.y, pos.z + dz * d);
                if (!Perception.isSolidSupport(seen.apply(beyond))
                        && !Perception.isSolidSupport(seen.apply(beyond.down()))) {
                    // Keep the jump for an actual riser, not a hop off a level lip.
                    return ahead.getY() > feet.getY() ? Action.WALK : steer(dx, dz);
                }
            }
        } else if (velocity.horizontalLengthSquared() > .0025 && (dx != 0 || dz != 0)) {
            // Even a long, level centerline can be a one-block-wide crossing.
            int sideX = Math.abs(dx) > Math.abs(dz) ? 0 : 1;
            int sideZ = 1 - sideX;
            if (!guardedSide(feet.add(sideX, 0, sideZ)) || !guardedSide(feet.add(-sideX, 0, -sideZ))) {
                return Action.WALK;
            }
        }
        return Action.FREE;
    }

    private boolean guardedSide(BlockPos side) {
        return Perception.isSolidSupport(seen.apply(side)) || Perception.isSolidSupport(seen.apply(side.down()));
    }

    /** A dry work step needs support under the whole boot sweep. A normal
     * walk adds about .1 before ground drag, so include its stopping distance
     * and the current coast. Stay inside the immediate body neighborhood. */
    boolean workEdge(Vec3d pos, Vec3d velocity, double dx, double dz, boolean braced) {
        double x = (velocity.x + dx * .1) * 2.25;
        double z = (velocity.z + dz * .1) * 2.25;
        double scale = Math.max(1, Math.max(Math.abs(x), Math.abs(z)) / .55);
        x /= scale;
        z /= scale;
        // Half-width .30 plus a little room to stop. Require another .08 of
        // clearance to release, so a small correction cannot flap the key.
        double margin = braced ? .43 : .35;
        BlockPos feet = BlockPos.ofFloored(pos);
        for (int bx = (int) Math.floor(pos.x + Math.min(0, x) - margin);
                bx <= (int) Math.floor(pos.x + Math.max(0, x) + margin); bx++) {
            for (int bz = (int) Math.floor(pos.z + Math.min(0, z) - margin);
                    bz <= (int) Math.floor(pos.z + Math.max(0, z) + margin); bz++) {
                if (!protectedColumn(new BlockPos(bx, feet.getY(), bz))) return true;
            }
        }
        // A single exposed side still permits a parallel walk. A narrow
        // causeway or isolated work post needs the ledge clamp even at rest.
        return !protectedColumn(feet.west()) && !protectedColumn(feet.east())
            || !protectedColumn(feet.north()) && !protectedColumn(feet.south());
    }

    private boolean protectedColumn(BlockPos feet) {
        BlockState body = local.apply(feet);
        if (Perception.isSolidSupport(body) && body.isFullCube(EmptyBlockView.INSTANCE, feet)) return true;
        return dryTread(feet);
    }

    // A shoulder can contact a waterfall while both feet are on dry
    // blocks. Lifting off at that moment defeats the ledge clamp.
    boolean dryStep(Vec3d pos, Vec3d target) {
        BlockPos feet = BlockPos.ofFloored(pos);
        BlockPos to = BlockPos.ofFloored(target);
        return Math.abs(pos.y - feet.getY()) < .03 && Math.abs(target.y - feet.getY()) < .03
            && feet.getManhattanDistance(to) <= 1 && dryTread(feet) && dryTread(to);
    }

    private boolean dryTread(BlockPos feet) {
        if (!Pathfinder.dry(local.apply(feet)) || !Pathfinder.dry(local.apply(feet.up()))) return false;
        BlockPos floor = feet.down();
        BlockState support = local.apply(floor);
        return Perception.isSolidSupport(support) && support.getBlock().getSlipperiness() <= .6f
            && support.isFullCube(EmptyBlockView.INSTANCE, floor);
    }

    // A diagonal shortcut or a slightly off-centre stride can clip a cactus
    // even when the route never enters its column. Step back onto our own
    // tread before contact. Do not trap a player already moving clear.
    private Action clearCactus(Vec3d pos, BlockPos feet, double x, double z) {
        for (int step = 1; step <= 3; step++) {
            double cx = pos.x + x * step / 3, cz = pos.z + z * step / 3;
            for (int bx = (int) Math.floor(cx - .32); bx <= (int) Math.floor(cx + .32); bx++) {
                for (int bz = (int) Math.floor(cz - .32); bz <= (int) Math.floor(cz + .32); bz++) {
                    if (Math.abs(bx - feet.getX()) > 1 || Math.abs(bz - feet.getZ()) > 1) continue;
                    var side = new BlockPos(bx, feet.getY(), bz);
                    if (!cactus(seen.apply(side)) && !cactus(seen.apply(side.up()))) continue;
                    double sx = pos.x - bx - .5, sz = pos.z - bz - .5;
                    if (Math.abs(sx) < .8 && Math.abs(sz) < .8 && sx * x + sz * z >= 0) continue;
                    if (!dryTread(feet)) return Action.BRAKE;
                    double rx = feet.getX() + .5 - pos.x, rz = feet.getZ() + .5 - pos.z;
                    if (bx != feet.getX() && Math.abs(sx) >= .5 && Math.abs(sx) < .95
                            && Math.abs(x) < Math.abs(z)) return steer(rx, 0);
                    if (bz != feet.getZ() && Math.abs(sz) >= .5 && Math.abs(sz) < .95
                            && Math.abs(z) < Math.abs(x)) return steer(0, rz);
                    return Action.BRAKE;
                }
            }
        }
        return null;
    }

    private static boolean cactus(BlockState state) { return state != null && state.isOf(Blocks.CACTUS); }

    boolean enteringFire(Vec3d pos, Vec3d velocity, double dx, double dz, boolean jump) {
        double x = velocity.x * (jump ? 4 : 2.5) + dx * .52;
        double z = velocity.z * (jump ? 4 : 2.5) + dz * .52;
        if (x * x + z * z < .0001) return false;
        double scale = Math.max(1, Math.max(Math.abs(x), Math.abs(z)) / .88);
        for (int step = 1; step <= 3; step++) {
            double cx = pos.x + x / scale * step / 3;
            double cz = pos.z + z / scale * step / 3;
            for (int bx = (int) Math.floor(cx - .299); bx <= (int) Math.floor(cx + .299); bx++) {
                for (int bz = (int) Math.floor(cz - .299); bz <= (int) Math.floor(cz + .299); bz++) {
                    boolean overlap = Math.abs(bx + .5 - pos.x) < .799 && Math.abs(bz + .5 - pos.z) < .799;
                    var feet = new BlockPos(bx, (int) Math.floor(pos.y), bz);
                    if (!overlap && (FireContact.flame(local.apply(feet)) || FireContact.flame(local.apply(feet.up()))))
                        return true;
                    if (jump && FireContact.flame(local.apply(feet.up(2)))) return true;
                }
            }
        }
        return false;
    }

    boolean lavaInStride(Vec3d pos, Vec3d velocity, double dx, double dz) {
        double x = velocity.x * 2.5 + .52 * dx;
        double z = velocity.z * 2.5 + .52 * dz;
        double scale = Math.max(1, Math.max(Math.abs(x), Math.abs(z)) / .88);
        if (x * x + z * z < .0001) return false;
        for (int step = 1; step <= 3; step++) {
            double cx = pos.x + x / scale * step / 3;
            double cz = pos.z + z / scale * step / 3;
            for (int bx = (int) Math.floor(cx - .299); bx <= (int) Math.floor(cx + .299); bx++) {
                for (int bz = (int) Math.floor(cz - .299); bz <= (int) Math.floor(cz + .299); bz++) {
                    if (Math.abs(bx + .5 - pos.x) < .799 && Math.abs(bz + .5 - pos.z) < .799) continue;
                    var feet = new BlockPos(bx, (int) Math.floor(pos.y), bz);
                    if (lava(local.apply(feet)) || lava(local.apply(feet.up()))) return true;
                }
            }
        }
        return false;
    }

    /** The center has its own support check. For the rest of the contracted
     * player box, use witnessed fluid only and recheck edits within a step. */
    private BlockPos sideLava(Vec3d pos, double x, double z, double bottom, double top) {
        for (int bx = (int) Math.floor(x - .299); bx < x + .299; bx++) {
            for (int bz = (int) Math.floor(z - .299); bz < z + .299; bz++) {
                if (bx == Math.floor(x) && bz == Math.floor(z)) continue;
                for (int by = (int) Math.floor(bottom + .001); by < top; by++) {
                    var p = new BlockPos(bx, by, bz);
                    BlockState state = seen.apply(p);
                    if (state == null) continue;
                    if (Math.abs(bx - Math.floor(pos.x)) <= 1 && Math.abs(bz - Math.floor(pos.z)) <= 1
                            && Math.abs(by - Math.floor(pos.y)) <= 2) state = local.apply(p);
                    if (lava(state) && by + state.getFluidState().getHeight() >= bottom + .001) return p;
                }
            }
        }
        return null;
    }

    private static boolean lava(BlockState state) {
        return state != null && state.getFluidState().isIn(FluidTags.LAVA);
    }

    private Action steer(double x, double z) {
        steering = new Vec3d(x, 0, z);
        return Action.STEER;
    }

    private Action flight(Vec3d pos, Vec3d velocity, double dx, double dz) {
        // Committed jumps, bucket clutches and stream rides reset the ground
        // contact. Never grab their steering back in the middle of a flight.
        if (takeoff == null) return Action.FREE;
        peakY = Math.max(peakY, pos.y);
        double x = pos.x, y = pos.y, z = pos.z, vx = velocity.x, vy = velocity.y, vz = velocity.z;
        BlockPos last = null;
        BlockPos safe = null;
        // Vanilla accelerates before moving, then applies .91 horizontal drag.
        // Re-evaluate the coast AND the actual camera-relative input every tick,
        // including after a task switch or a hit with all movement keys released.
        for (int tick = 0; tick <= 6; tick++) {
            BlockPos column = BlockPos.ofFloored(x, takeoff.getY(), z);
            if (!column.equals(last)) {
                last = column;
                BlockPos pad = observedPad(column, pos);
                if (pad == null || velocity.y <= 0 && pad.getY() > pos.y + .05) {
                    if (safe == null) {
                        if (reachable(tread, pos, velocity)) safe = tread;
                        else if (reachable(takeoff, pos, velocity)) safe = takeoff;
                        else return velocity.horizontalLengthSquared() < .0004 ? steer(0, 0) : steer(-velocity.x, -velocity.z);
                    }
                    return steer(safe.getX() + .5 - pos.x - velocity.x * 4,
                        safe.getZ() + .5 - pos.z - velocity.z * 4);
                }
                safe = pad;
            }
            // Lateral drift can put a shoulder in a flow without ever
            // changing the center column. Counter it before the boots touch.
            double bottom = Math.max(safe.getY(), y);
            BlockPos flow = sideLava(pos, x, z, bottom, bottom + 1.799);
            if (flow != null) return steer(column.getX() - flow.getX(), column.getZ() - flow.getZ());
            y += vy;
            vy = (vy - .08) * .98;
            vx += .02 * dx;
            vz += .02 * dz;
            x += vx;
            z += vz;
            vx *= .91;
            vz *= .91;
        }
        return Action.FREE;
    }

    private boolean reachable(BlockPos pad, Vec3d pos, Vec3d velocity) {
        return (velocity.y > 0 || pos.y + .05 >= pad.getY())
            && witnessed(pad);
    }

    private boolean witnessed(BlockPos pad) {
        BlockState at = seen.apply(pad);
        return water(at) || (at == null || Perception.isPassable(at)) && Perception.isSolidSupport(seen.apply(pad.down()));
    }

    private BlockPos observedPad(BlockPos column, Vec3d pos) {
        // Measure the whole descent from takeoff, never from a fresh, lower
        // mid-air Y. A chain of short drops is safe only with actual contact.
        for (int down = 0; down <= 3; down++) {
            BlockPos p = column.down(down);
            BlockState state = seen.apply(p);
            if (portal(state)) {
                // A remembered portal outside the immediate stride is not a landing.
                return down <= 2 && p.getY() >= Math.floor(pos.y) - 2
                    && Math.abs(p.getX() - Math.floor(pos.x)) <= 1 && Math.abs(p.getZ() - Math.floor(pos.z)) <= 1
                    && portal(local.apply(p)) ? p : null;
            }
            if (water(state)) return p;
            if (Perception.isSolidSupport(state)) {
                BlockPos pad = p.up();
                return peakY - pad.getY() > 3 && !pad.equals(tread) ? null : pad;
            }
            if (state != null && !Perception.isPassable(state)) return null;
        }
        if (column.getX() == tread.getX() && column.getZ() == tread.getZ() && witnessed(tread)) return tread;
        return null;
    }

    private BlockPos footing(BlockPos feet, BlockPos landing) {
        // Only sample the immediate stride, stopping at the first contact. Deeper drops
        // need a witnessed landing, not a downward search through unseen terrain.
        BlockState at = local.apply(feet);
        // The black portal surface teleports before the lava below it. A frame,
        // stale sighting or unobserved cell grants no such exception.
        if (portal(at)) return portal(seen.apply(feet)) ? feet : null;
        if (water(at)) return feet;
        if (Doorway.open(at)) return Perception.isSolidSupport(local.apply(feet.down())) ? feet : null;
        if (Perception.isSolidSupport(at)) return feet.up();
        if (!Perception.isPassable(at)) return null;
        BlockState floor = local.apply(feet.down());
        if (portal(floor)) return portal(seen.apply(feet.down())) ? feet : null;
        if (water(floor) || Perception.isSolidSupport(floor)) return feet;
        if (!Perception.isPassable(floor)) return null;
        BlockState lower = local.apply(feet.down(2));
        if (portal(lower)) return portal(seen.apply(feet.down(2))) ? feet.down() : null;
        if (water(lower) || Perception.isSolidSupport(lower)) return feet.down();
        if (!Perception.isPassable(lower)) return null;
        BlockPos shallow = feet.down(3);
        BlockState observed = seen.apply(shallow);
        if (portal(observed) || Perception.isHazardBlock(observed)) return null;
        if (Perception.isSolidSupport(observed) && Perception.isSolidSupport(local.apply(shallow))) return shallow.up();
        if (landing != null && feet.getX() == landing.getX() && feet.getZ() == landing.getZ()
                && feet.getY() > landing.getY() && feet.getY() - landing.getY() <= 5 && witnessed(landing)) {
            BlockState contact = local.apply(landing);
            if (!Perception.isPassable(contact) || portal(contact)) return null;
            if (water(contact) && water(seen.apply(landing))) return landing;
            BlockPos support = landing.down();
            if (Perception.isSolidSupport(seen.apply(support)) && Perception.isSolidSupport(local.apply(support))) return landing;
        }
        return null;
    }

    private static boolean portal(BlockState state) {
        return state != null && state.isOf(Blocks.END_PORTAL);
    }

    private BlockPos touchingColumn(Vec3d pos) {
        BlockPos feet = BlockPos.ofFloored(pos);
        if (water(local.apply(feet))) return feet;
        // A normal player is 0.6 blocks wide. Look only where the body overlaps water.
        for (int x = (int) Math.floor(pos.x - .3); x <= (int) Math.floor(pos.x + .3); x++) {
            for (int z = (int) Math.floor(pos.z - .3); z <= (int) Math.floor(pos.z + .3); z++) {
                BlockPos p = new BlockPos(x, feet.getY(), z);
                if (water(local.apply(p)) || water(local.apply(p.up()))) return p;
            }
        }
        return null;
    }

    private static boolean water(BlockState state) {
        return state != null && state.getFluidState().isIn(FluidTags.WATER);
    }
}
