package io.gameharness.survival;

import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.minecraft.block.Blocks;
import net.minecraft.block.StairsBlock;
import net.minecraft.block.SlabBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

/** Search only from observed masonry. No Eye release, placement, or general
 * excavation is authorized by a room search. */
final class StrongholdRooms {
    private RoomTrail trail = new RoomTrail();
    private TaskRunner.Task owner;
    private BlockPos entrance, from;
    private boolean mayOpen;
    private StrongholdRoof roof;
    private MasonryProbe probe;
    private BlockPos roofLanding;
    private int settling;
    private RoomTrail.Choice choice;
    private Direction heading;
    private int started, clicked, baseline, sinceNew, lastTick;
    private String status = "", lastMiss = "";

    static boolean validTarget(String name) {
        return "portal_room".equals(name) || "portal_room:entrance".equals(name) || "portal_room:roof".equals(name)
            || "portal_room:probe".equals(name);
    }

    static boolean authorized(TaskRunner.Task task) {
        return task.kind() == TaskRunner.TaskKind.SEARCH_ROOMS && "model".equals(task.source())
            && task.pos() == null && task.count() == 1 && validTarget(task.target());
    }

    void reset() {
        owner = null;
        roof = null;
        settling = 0;
        choice = null;
        trail = new RoomTrail();
    }

    String status() { return status; }

    String finish(TaskRunner.Task work, String detail) {
        if (owner != work) return detail;
        choice = null;
        return detail + (roofLanding == null ? "" : ", touched down at " + roofLanding.toShortString())
            + (probe == null ? "" : ", side columns attempted " + probe.attempts())
            + ", new treads " + (trail.positions() - baseline) + ", blocked approaches " + trail.failures()
            + (lastMiss.isEmpty() ? "" : ", last obstacle " + lastMiss);
    }

    private String stop(String result, String reason) {
        status = reason;
        return result;
    }

    static BlockPos nearbyFrame(Perception sight, BlockPos feet, int tick) {
        for (var p : sight.observedEndFrames()) {
            var state = sight.remembered(p);
            if (feet.getSquaredDistance(p) <= 64 && state != null && state.isOf(Blocks.END_PORTAL_FRAME)
                    && sight.witnessedSince(p, tick - 2)) return p;
        }
        return null;
    }

    static BlockPos entrance(BlockPos feet, Direction heading, Perception sight, Predicate<BlockPos> permitted) {
        if (RoomTrail.clue(sight.remembered(feet.down()))) return null;
        BlockPos column = null;
        for (var d : Direction.Type.HORIZONTAL) {
            var at = feet.offset(d);
            if (RoomTrail.door(sight.remembered(at))) return null;
            var step = RoomTrail.edge(feet, d, sight::remembered);
            if (step != null && RoomTrail.clue(sight.remembered(step.at().down()))) return null;
            if (RoomTrail.brick(sight.remembered(at)) && RoomTrail.brick(sight.remembered(at.up()))
                    && RoomTrail.floor(sight.remembered(at.down())) && permitted.test(at) && permitted.test(at.up())
                    && (column == null || d == heading)) column = at;
        }
        return column;
    }

    // Ground contact can persist for the last 0.3 blocks beyond a lip.
    // Keep using the actual launch tread until the landing is confirmed,
    // including the very first tick of a handoff from navigation.
    static BlockPos support(BlockPos feet, Box body, Perception sight) {
        if (RoomTrail.floor(sight.remembered(feet.down()))) return feet;
        for (var side : Direction.Type.HORIZONTAL) {
            var heel = feet.offset(side);
            var floor = heel.down();
            var state = sight.remembered(floor);
            if (MiningFace.supports(body, floor) && RoomTrail.floor(state)
                    && Math.abs(Pathfinder.surface(floor, state) - body.minY) < .001
                    && Pathfinder.dry(sight.remembered(heel)) && Pathfinder.dry(sight.remembered(heel.up())))
                return heel;
        }
        return null;
    }

    // Vanilla can still report grounded for one tick after the heel clears.
    // Complete only this exact verified step, never select another from midair.
    static boolean leavingLip(BlockPos feet, BlockPos from, RoomTrail.Choice choice, Perception sight,
                              java.util.function.Function<BlockPos, net.minecraft.block.BlockState> live) {
        if (from == null || choice == null || from.getY() != feet.getY()) return false;
        var step = choice.step();
        return step.action() == RoomTrail.Action.WALK && step.at().equals(feet.down())
            && step.equals(RoomTrail.edge(from, step.direction(), sight::remembered))
            && step.equals(RoomTrail.edge(from, step.direction(), live));
    }

    static boolean witnessedCut(Perception sight, BlockPos cut, int tick, Predicate<BlockPos> permitted) {
        return sight.witnessedSince(cut, tick - 2) && RoomTrail.brick(sight.remembered(cut)) && permitted.test(cut);
    }

    private boolean mayCut(BlockPos cut, BlockPos feet, Perception sight, Predicate<BlockPos> permitted) {
        return entrance != null && (cut.equals(entrance) || cut.equals(entrance.up()))
            && from.equals(feet) && RoomTrail.brick(sight.remembered(cut))
            && RoomTrail.floor(sight.remembered(entrance.down())) && permitted.test(cut);
    }

    String tick(TaskRunner.Task task, ClientPlayerEntity player, ClientWorld world, Perception sight, Motor motor,
                int tick, EndBranches branches, BooleanSupplier current, Predicate<BlockPos> canMine) {
        // A remembered site licenses only the walk back. The actual column
        // must have been observed again, even for an already admitted grant.
        Predicate<BlockPos> permitted = p -> witnessedCut(sight, p, lastTick, canMine);
        if (!(authorized(task) || branches.authorizesRoom(task)) || !current.getAsBoolean() || world.getRegistryKey() != World.OVERWORLD)
            return stop("blocked", "need a current Overworld room survey");
        if (player.hasVehicle() || player.isTouchingWater() || player.isInLava() || player.isOnFire())
            return stop("blocked", "need a dry approach to the masonry");
        // A reflex or menu can consume many ticks. Reacquire the step from
        // actual feet, without charging the interruption as a corridor failure.
        if (lastTick + 1 != tick) {
            choice = null;
            started = tick;
        }
        lastTick = tick;
        if (task == owner && roof != null && roof.active()) {
            var result = roof.tick(player, world, sight, motor, tick, current, permitted);
            status = roof.status();
            if (roof.active() || result != null) return result;
            roofLanding = sight.walkingFeet(player);
            roof = null;
            choice = null;
        }
        if (!player.isOnGround()) {
            // Complete the witnessed landing before taking another turn.
            if (task == owner && choice != null && choice.step().action() == RoomTrail.Action.WALK)
                motor.moveToward(Vec3d.ofBottomCenter(choice.step().at()), false, false, false, false);
            return null;
        }
        var feet = sight.walkingFeet(player);
        // A stair's lower half can share the player's block position.
        if (sight.remembered(feet) != null && sight.remembered(feet).getBlock() instanceof StairsBlock
                && player.getY() - feet.getY() >= .49) feet = feet.up();
        if (task == owner && leavingLip(feet, from, choice, sight, world::getBlockState)) {
            if (++settling > 16) return stop("blocked", "could not settle on the stair");
            status = "stepping onto the lower tread";
            motor.moveToLanding(choice.step().at());
            return null;
        }
        var tread = support(feet, player.getBoundingBox(), sight);
        if (tread == null) return stop("blocked", "need a supported landing beside the masonry");
        if (!feet.equals(tread)) {
            if (sight.remembered(tread.down()) != world.getBlockState(tread.down())
                    || !Pathfinder.dry(world.getBlockState(tread)) || !Pathfinder.dry(world.getBlockState(tread.up())))
                return stop("blocked", "lost the stair behind the player");
            if (++settling > 16) return stop("blocked", "could not settle on the stair");
            motor.moveToward(Vec3d.ofBottomCenter(tread), false, false, false, false);
            status = "steadying on the last supported tread";
            return null;
        } else settling = 0;
        BlockPos frame = nearbyFrame(sight, feet, tick);
        if (frame != null) return stop("completed", "observed End portal frame at " + frame.toShortString());
        if (owner != task) {
            if (sight.findNearestObservedBlocks(RoomTrail::clue, feet, 24, 1, null).isEmpty()
                    && sight.nearestObserved(sight.observedEndFrames(), feet, 24, null) == null)
                return stop("blocked", "approach observed stronghold masonry first");
            owner = task;
            from = feet;
            heading = Direction.fromHorizontalDegrees(player.getYaw());
            baseline = trail.positions();
            started = tick;
            sinceNew = 0;
            lastMiss = "";
            choice = null;
            entrance = null;
            mayOpen = "portal_room:entrance".equals(task.target());
            probe = "portal_room:probe".equals(task.target()) ? new MasonryProbe() : null;
            roofLanding = null;
            roof = probe != null || "portal_room:roof".equals(task.target()) ? new StrongholdRoof() : null;
        }
        // A step can finish before this tick's dispatch. Settle the
        // physical arrival before testing any other method, including
        // continuation through a second permitted column.
        settleStep(feet, tick);
        // The authorized doorway may be at the end of the approach.
        // Never start a second opening or cut after entering the corridor.
        if (mayOpen) {
            if (RoomTrail.clue(sight.remembered(feet.down()))) mayOpen = false;
            else if ((entrance = entrance(feet, heading, sight, permitted)) != null) {
                from = feet;
                choice = null;
                started = tick;
                mayOpen = false;
            }
        }
        if (probe != null && entrance == null && choice == null) {
            probe.observe(feet, sight);
            choice = probe.advance(feet, sight);
            if (choice == null && probe.available()) {
                var side = probe.find(feet, heading, sight, permitted);
                if (probe.reserve(side)) {
                    roof = null;
                    entrance = side;
                    from = feet;
                    started = tick;
                }
            }
        }
        if (entrance != null) {
            var cut = Pathfinder.dry(sight.remembered(entrance.up())) ? entrance : entrance.up();
            if (!Pathfinder.dry(sight.remembered(cut))) {
                if (tick - started > 90 || !mayCut(cut, feet, sight, permitted) || !Outlook.safeToLook(sight.activeThreats(player), sight.hasIncomingArrow())
                        || !RoomTrail.brick(world.getBlockState(cut)))
                    return stop("blocked", "lost safe entrance cut at " + cut.toShortString());
                status = "opening an entrance at " + cut.toShortString();
                motor.minePassage(cut, () -> current.getAsBoolean() && task == owner
                    && mayCut(cut, player.getBlockPos(), sight, permitted)
                    && Outlook.safeToLook(sight.activeThreats(player), sight.hasIncomingArrow())
                    && RoomTrail.brick(world.getBlockState(cut))
                    && player.getMainHandStack().isSuitableFor(world.getBlockState(cut))
                    && player.getMainHandStack().getMaxDamage() - player.getMainHandStack().getDamage() > 2);
                return null;
            }
            if (probe != null) {
                probe.opened(entrance);
                choice = probe.advance(feet, sight);
                started = tick;
            }
            entrance = null;
        }
        if (choice == null) {
            int before = trail.positions();
            trail.observe(feet, sight);
            if (trail.positions() > before) sinceNew = 0;
            if (++sinceNew > 180 || trail.positions() >= 4096 || trail.failures() >= 128)
                return stop("partial", "room search limit reached without a nearby frame");
            from = feet;
            var lead = sight.nearestObserved(sight.observedEndFrames(), feet, 32, null);
            if (probe != null && probe.available() && lead == null)
                choice = trail.approach(feet, sight, p -> probe.find(p, heading, sight, ignored -> true) != null);
            if (choice == null && roof != null && lead == null && (probe == null || probe.available())) {
                var opening = StrongholdRoof.candidate(feet, sight, permitted);
                if (opening != null) {
                    roof.open(feet, opening, tick);
                    status = roof.status();
                    return null;
                }
                choice = trail.approach(feet, sight, p -> StrongholdRoof.candidate(p, sight, ignored -> true) != null);
            }
            if (choice == null) choice = trail.choose(feet, heading, sight, lead);
            if (choice == null) return stop(trail.positions() > baseline + 1 ? "partial" : "blocked",
                "no further witnessed dry corridor here, check a different landing or entrance");
            started = tick;
            clicked = -1;
        }
        var step = choice.step();
        var live = RoomTrail.edge(feet, step.direction(), sight::remembered);
        var checked = choice.afterCheck(live);
        if (checked == null) {
            reject("footing or clearance changed");
            return null;
        }
        // A newly witnessed landing turns CHECK_DROP into WALK. Carry that
        // change into the heel and airborne checks on the following ticks.
        choice = checked;
        if (live.action() != RoomTrail.Action.WALK && !Outlook.safeToLook(sight.activeThreats(player), sight.hasIncomingArrow()))
            return stop("blocked", "unsafe to inspect the passage now");
        if (live.action() == RoomTrail.Action.CHECK_DROP) {
            if (tick - started > 16) {
                reject("cannot verify stair landing");
                return null;
            }
            status = "checking the next stair down";
            var floor = Vec3d.ofCenter(live.at().down());
            motor.inspectFooting(floor);
            sight.inspectWaterline(floor);
            return null;
        }
        if (live.action() == RoomTrail.Action.OPEN) {
            var control = RoomTrail.control(live, sight::remembered);
            if (control == null || clicked >= 0 && tick - clicked > 6) {
                reject("door unavailable");
                return null;
            }
            status = "opening the door at " + live.at().toShortString();
            if (clicked < 0 && !player.isSneaking() && !player.isUsingItem()
                    && world.getBlockState(control) == sight.remembered(control) && motor.interactBlock(control))
                clicked = tick;
            return null;
        }
        // Every stride checks the next column, even on a remembered return.
        if (!live.equals(RoomTrail.edge(feet, live.direction(), world::getBlockState))) {
            reject("passage changed");
            return null;
        }
        var next = live.at();
        var floor = sight.remembered(next.down()).getBlock();
        boolean jump = next.getY() - player.getY() > .61
            && (!(floor instanceof StairsBlock) && !(floor instanceof SlabBlock) || player.horizontalCollision);
        status = (choice.returning() ? "returning to an unexplored branch at " : "following the passage toward ")
            + choice.destination().toShortString();
        var ahead = RoomTrail.edge(next, live.direction(), sight::remembered);
        boolean onward = !jump && next.getY() == feet.getY() && (!next.equals(choice.destination())
            || ahead != null && ahead.action() == RoomTrail.Action.WALK && ahead.at().getY() == feet.getY());
        if (onward) motor.lookAlongTravel(live.direction().getPositiveHorizontalDegrees(), 10,
            Math.max(2, feet.getManhattanDistance(choice.destination())));
        if (next.getY() < feet.getY()) motor.moveToLanding(next);
        else motor.moveToward(RoomTrail.crossing(next, sight.remembered(next)), false, jump, false, !onward);
        return null;
    }

    private void settleStep(BlockPos feet, int tick) {
        if (choice != null && (!from.equals(feet) || tick - started > 36)) {
            var step = choice.step();
            if (feet.equals(step.at())) heading = step.direction();
            else if (feet.equals(from)) reject("could not " + step.action().name().toLowerCase(java.util.Locale.ROOT));
            choice = null;
        }
    }

    private void reject(String reason) {
        var step = choice.step();
        if (probe != null) probe.blocked();
        trail.reject(from, step);
        lastMiss = reason + " at " + step.at().toShortString();
        status = lastMiss + ", checking another branch";
        choice = null;
    }
}
