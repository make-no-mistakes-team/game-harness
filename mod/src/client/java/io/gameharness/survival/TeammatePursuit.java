package io.gameharness.survival;

import java.util.ArrayDeque;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Local movement for an active social skill. No access to other players or server state. */
final class TeammatePursuit {
    /** Walking in circles is not progress. Pause the search after 12 s without closing the gap.
     * A new sighting or changed destination can wake it before the next probe. */
    static final class Progress {
        private Vec3d goal;
        private double best;
        private int improved, pausedUntil, unseenSince = -1;
        private boolean notified;
        private boolean notice;

        boolean rest(Vec3d feet, Vec3d target, boolean current, int tick) {
            if (target == null) {
                if (unseenSince < 0) unseenSince = tick;
                if (tick - unseenSince < 240) return false;
            } else {
                double gap = feet.distanceTo(target);
                if (goal == null || goal.squaredDistanceTo(target) >= 9 || current && unseenSince >= 0
                        || gap <= best - 1) {
                    goal = target;
                    improved = tick;
                    best = gap;
                    pausedUntil = 0;
                    notified = notice = false;
                }
                unseenSince = -1;
                if (tick - improved < 240) return false;
            }
            if (!notified) notice = notified = true;
            if (pausedUntil == 0) pausedUntil = tick + 140;
            if (tick < pausedUntil) return true;
            pausedUntil = 0;
            improved = tick;
            if (target == null) unseenSince = tick;
            return false;
        }

        boolean takeNotice() {
            boolean result = notice;
            notice = false;
            return result;
        }
    }

    final TeammateSwim swim = new TeammateSwim();
    private final Progress progress = new Progress();
    private final ArrayDeque<BlockPos> visited = new ArrayDeque<>();
    private BlockPos destination, anchor;
    private int nextSearch, stalledSince, lastProgress, nextDescent;
    private int scans;
    private BlockPos rim, lipCell;
    private PursuitStair stair;
    private BlockPos stairGoal;
    private int inspectUntil;
    private final java.util.Map<BlockPos, Integer> checked = new java.util.HashMap<>();
    private static final int[] OFFSETS = {0, 40, -40, 85, 140, 180, 225, 275, 320, 360};
    private float scanYaw;
    private String status;
    private boolean detour, climbing;
    private int inspectAboveUntil;
    private BlockPos checkedTop;

    String status() { return status; }

    static boolean reached(Vec3d feet, Vec3d target, boolean bodyVisible, boolean give) {
        return bodyVisible && target != null && Math.abs(feet.y - target.y) <= (give ? .55 : 1.5)
            && feet.distanceTo(target) <= (give ? 2.45 : 3.0);
    }

    static boolean retarget(BlockPos previous, BlockPos current) {
        return previous == null || Math.abs(previous.getY() - current.getY()) >= 2
            || previous.getSquaredDistance(current) > 9;
    }

    static boolean relevantDrop(SafeDescent.Overlook edge, BlockPos feet, BlockPos target) {
        if (edge == null || target.getY() > feet.getY() - 4 || !edge.floorObserved()
                || edge.landingLava() || edge.landingHazard() || edge.landingHostiles() > 0
                || edge.dropDepth() < 4 || edge.landingY() < target.getY() - 2
                || edge.landingY() >= feet.getY() - 2 || edge.takeoffPos().getSquaredDistance(feet) > 9)
            return false;
        int dx = target.getX() - edge.takeoffPos().getX();
        int dz = target.getZ() - edge.takeoffPos().getZ();
        return dx * edge.dropDir().getOffsetX() + dz * edge.dropDir().getOffsetZ() > 0
            && edge.dropCol().withY(edge.landingY()).getSquaredDistance(target) < feet.getSquaredDistance(target);
    }

    static Pathfinder.Options walking(float health) {
        // Observed travel, without modifying terrain, jumping a gap or assuming a floor.
        return new Pathfinder.Options(false, true, false, false, false, true, health > 10 ? 3 : 1, 0);
    }

    /** Follow the actual bearing on open ground instead of settling at a stale, block-rounded waypoint. */
    static boolean runway(Perception sight, Vec3d from, Vec3d target, boolean running) {
        Vec3d delta = target.subtract(from);
        double length = delta.horizontalLength();
        if (length < (running ? 3.6 : 4.5) || Math.abs(delta.y) > 1.5) return false;
        Vec3d forward = delta.multiply(1 / length, 0, 1 / length);
        BlockPos last = null;
        for (double d = .5; d <= Math.min(5, length); d += .5) {
            BlockPos at = BlockPos.ofFloored(from.add(forward.multiply(d)));
            if (at.equals(last)) continue;
            last = at;
            if (!Pathfinder.dry(sight.getObserved(at)) || !Pathfinder.dry(sight.getObserved(at.up()))
                    || !Perception.isSolidSupport(sight.getObserved(at.down()))
                    || Pathfinder.isAdjacentToOpenLavaDrop(sight, at.getX(), at.getY(), at.getZ())) return false;
            for (Direction side : Direction.Type.HORIZONTAL) {
                var near = at.offset(side);
                if (!Perception.isSolidSupport(sight.getObserved(near.down()))
                        || !Pathfinder.dry(sight.getObserved(near)) || !Pathfinder.dry(sight.getObserved(near.up()))) return false;
            }
        }
        return true;
    }

    private boolean runToPlayer(ClientPlayerEntity player, ChatPlan plan, int tick, Motor motor, Perception sight) {
        if (!plan.step().kind().equals("follow") || !plan.bodyVisible(tick) || !player.isOnGround()
                || player.horizontalCollision || player.isTouchingWater() || player.getHungerManager().getFoodLevel() <= 6)
            return false;
        Vec3d from = player.getPos(), delta = plan.lastSeen.subtract(from);
        if (delta.horizontalLength() < 3.6 || Math.abs(delta.y) > 1.5) return false;
        Vec3d forward = delta.multiply(1, 0, 1).normalize();
        if (forward.dotProduct(player.getRotationVec(1)) < .93) return false;
        // Fill holes in the ray fan ahead of the stride. Occluded cells stay unknown.
        Vec3d across = new Vec3d(-forward.z, 0, forward.x);
        for (int side = -1; side <= 1; side++) {
            Vec3d ahead = from.add(forward.multiply(3 + tick % 4)).add(across.multiply(side));
            sight.inspectChannelPoint(ahead.add(0, -.2, 0));
            sight.inspectWaterline(ahead.add(0, .45, 0));
            sight.inspectWaterline(ahead.add(0, 1.45, 0));
        }
        if (!runway(sight, from, plan.lastSeen, player.isSprinting())) return false;
        motor.moveToward(plan.lastSeen, true, false, false, true);
        status = "keeping pace with the requesting player";
        return true;
    }

    private void moved(BlockPos feet, int tick) {
        if (anchor == null || !feet.equals(anchor)) {
            anchor = feet;
            lastProgress = tick;
            visited.addLast(feet);
            if (visited.size() > 32) visited.removeFirst();
            scans = stalledSince = 0;
        }
    }

    private void look(ClientPlayerEntity player, Motor motor, Vec3d point, int tick) {
        if (stalledSince == 0) {
            stalledSince = tick;
            scanYaw = player.getYaw();
            if (point != null) {
                Vec3d delta = point.subtract(player.getEyePos());
                if (delta.horizontalLengthSquared() > .1)
                    scanYaw = (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
            }
        }
        // Glance down the slope, then inspect alternating sides of the obstruction. Pause between sweeps.
        boolean lower = point != null && point.y < player.getY() - 1;
        int index = (tick - stalledSince) / 14;
        if (index >= OFFSETS.length) {
            motor.clearAim();
            if (index >= OFFSETS.length + 6) stalledSince = 0;
            return;
        }
        boolean higher = point != null && point.y > player.getY() + 1.5;
        float pitch = lower ? (index == 0 ? 56 : 33)
                : higher ? (index == 0 ? -46 : -20) : (index % 2 == 0 ? 16 : 3);
        if (point == null && index == 0) pitch = 68;
        motor.lookAtAngles(scanYaw + OFFSETS[index], pitch, Motor.LookMode.SCAN);
    }

    /** A route toward a tag below the surface may have to start in the opposite direction. */
    static Pathfinder.Plan lowerExit(Perception sight, Pathfinder pathfinder, ClientPlayerEntity player,
                                     BlockPos feet, BlockPos target, Pathfinder.Options options) {
        var down = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                if (y >= feet.getY() || y < target.getY() - 1 || sight.isNearKnownLava(x, y, z)) return false;
                var cell = new BlockPos(x, y, z);
                return cell.getSquaredDistance(feet) <= 24 * 24 && !Pathfinder.isAdjacentToOpenLavaDrop(sight, x, y, z);
            }
            public double heuristic(int x, int y, int z) {
                return .4 * Pathfinder.ticksEstimate(x, y, z, target.getX(), target.getY(), target.getZ());
            }
        };
        var route = pathfinder.search(sight, player, feet, down, options);
        return route.complete() && !route.isEmpty() ? route : null;
    }

    /** Inspect from supported ground. An empty cell beside a lip is never treated as a landing. */
    static boolean usefulRim(BlockPos at, BlockPos gap, BlockPos target, java.util.Set<BlockPos> inspected) {
        // Do not chase an unverified cliff behind us. A witnessed lower tread can still win in any direction.
        int dx = target.getX() - at.getX(), dz = target.getZ() - at.getZ();
        if ((gap.getX() - at.getX()) * dx + (gap.getZ() - at.getZ()) * dz < 0) return false;
        for (BlockPos previous : inspected) {
            if (previous.getY() == gap.getY() && previous.getSquaredDistance(gap) <= 9) return false;
        }
        return true;
    }

    private BlockPos opening(Perception sight, BlockPos at, BlockPos target) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos gap = at.offset(side);
            var floor = sight.getObserved(gap.down());
            if (floor != null && floor.isAir() && Perception.isPassable(sight.getObserved(gap))
                    && usefulRim(at, gap, target, checked.keySet())
                    && !sight.isNearKnownLava(gap.getX(), gap.getY(), gap.getZ()))
                return gap;
        }
        return null;
    }

    private boolean inspectRim(ClientPlayerEntity player, Perception sight, Motor motor, int tick, BlockPos target) {
        if (rim == null) return false;
        if (tick >= inspectUntil) {
            checked.put(rim, tick + 600);
            rim = null;
            return false;
        }
        // A ray from the middle of the block hits our own lip before reaching a deep floor.
        var lip = Vec3d.ofBottomCenter(lipCell).lerp(Vec3d.ofBottomCenter(rim), .46);
        if (player.getPos().squaredDistanceTo(lip) > .01) motor.moveToward(lip, false, false, true, false);
        else motor.requestSneak();
        Vec3d below = Vec3d.ofCenter(rim.withY(Math.max(rim.getY() - 24, target.getY() - 1)));
        motor.lookAtPoint(below, Motor.LookMode.NORMAL);
        sight.inspectChannelPoint(below);
        sight.inspectChannelPoint(below.add(0, 1, 0));
        status = "checking the landing below the edge";
        return true;
    }

    private Pathfinder.Plan rimRoute(Perception sight, Pathfinder pathfinder, ClientPlayerEntity player,
                                     BlockPos feet, BlockPos target, Pathfinder.Options options) {
        var rimGoal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                if (Math.abs(y - feet.getY()) > 1 || Pathfinder.isAdjacentToOpenLavaDrop(sight, x, y, z)) return false;
                var cell = new BlockPos(x, y, z);
                return cell.getSquaredDistance(feet) <= 24 * 24 && opening(sight, cell, target) != null;
            }
            public double heuristic(int x, int y, int z) {
                return .4 * Pathfinder.ticksEstimate(x, y, z, target.getX(), target.getY(), target.getZ());
            }
        };
        var plan = pathfinder.search(sight, player, feet, rimGoal, options);
        return plan.complete() && !plan.isEmpty() ? plan : null;
    }

    /** Prefer a witnessed bend before searching for another vantage. */
    private Pathfinder.Plan alternate(ClientPlayerEntity player, Perception sight, Pathfinder pathfinder,
                                      SpeakerTrail trail, BlockPos target, int tick, Pathfinder.Options options) {
        BlockPos feet = player.getBlockPos();
        if (trail != null) {
            var turns = trail.leads(feet, tick);
            if (!turns.isEmpty()) {
                // Pick the newest reachable bend. Older evidence can take us to the mouth of a stair.
                var goal = new Pathfinder.Goal() {
                    public boolean isSatisfied(int x, int y, int z) {
                        var cell = new BlockPos(x, y, z);
                        return !visited.contains(cell) && turns.contains(cell);
                    }
                    public double heuristic(int x, int y, int z) {
                        return Pathfinder.ticksEstimate(x, y, z, target.getX(), target.getY(), target.getZ());
                    }
                };
                var path = pathfinder.search(sight, player, feet, goal, options);
                if (path.complete() && !path.isEmpty()) return path;
            }
        }
        // A wall or bend can require moving away from the destination before approaching it.
        boolean descend = target.getY() < feet.getY() - 1;
        var probe = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                var cell = new BlockPos(x, y, z);
                double distance = feet.getSquaredDistance(cell);
                if (distance < 2 || distance > 64 || visited.contains(cell) || sight.isNearKnownLava(x, y, z)) return false;
                if (descend && y < feet.getY() && y >= target.getY() - 1) return true;
                if (distance < 5 || Math.abs(y - feet.getY()) > 1) return false;
                for (var dir : Direction.Type.HORIZONTAL) {
                    var beyond = cell.offset(dir);
                    if (sight.getObserved(beyond) == null || sight.getObserved(beyond.down()) == null) return true;
                    // Trace the foot of an obstruction to find a turn or a gap outside the current view.
                    if (Perception.isSolidSupport(sight.getObserved(beyond))
                            && Perception.isSolidSupport(sight.getObserved(beyond.up()))) return true;
                }
                return false;
            }
            public double heuristic(int x, int y, int z) {
                return .5 * Pathfinder.ticksEstimate(x, y, z, target.getX(), target.getY(), target.getZ())
                    + (descend ? 8 * Math.max(0, y - target.getY()) : 0);
            }
        };
        var path = pathfinder.search(sight, player, feet, probe, options);
        return path.complete() && !path.isEmpty() ? path : null;
    }

    void seek(ClientPlayerEntity player, ClientWorld world, ChatPlan plan, int tick, Motor motor, Perception sight,
              Pathfinder pathfinder, RouteExecutor route, SafeDescent descent) {
        BlockPos feet = player.getBlockPos();
        moved(feet, tick);
        Vec3d seen = plan.lastSeen;
        boolean fresh = plan.bodyVisible(tick) || plan.recentLabel(tick);
        // Complete the current jump before accepting a new heading or a displaced speaker.
        if (route.isMidPillar() && !player.isOnGround()) {
            plan.column.advance(player, world, motor, route, tick);
            status = "finishing a step toward the player";
            return;
        }
        if (player.isOnGround() && progress.rest(player.getPos(), seen, fresh, tick)) {
            route.clear();
            rim = null;
            motor.clearAim();
            status = seen == null ? "waiting to see the player again" : "waiting for a safe route to the player";
            if (progress.takeNotice()) plan.routeNotice = true;
            return;
        }
        if (seen == null) {
            route.clear();
            destination = null;
            look(player, motor, null, tick);
            status = "looking for the requesting player";
            return;
        }
        BlockPos target = BlockPos.ofFloored(seen);
        boolean lower = target.getY() < feet.getY() - 1;
        if (!fresh && feet.getSquaredDistance(target) <= 1) {
            route.clear();
            look(player, motor, seen, tick);
            status = "checking the player's last position";
            return;
        }
        if (!climbing && runToPlayer(player, plan, tick, motor, sight)) {
            route.clear();
            destination = target;
            stair = null;
            rim = null;
            nextSearch = 0;
            return;
        }
        boolean higher = PursuitClimb.candidate(feet, seen, tick - plan.seenTick);
        if (climbing && route.hasPlan() && (tick - plan.seenTick > PursuitClimb.SIGHT_TICKS || destination == null
                || !destination.equals(target))) {
            route.clear();
            nextSearch = 0;
            climbing = false;
        }
        if (stair != null && (retarget(stairGoal, target) || tick - plan.seenTick > 600)) {
            stair = null;
            route.clear();
        }
        if (retarget(destination, target)) {
            inspectAboveUntil = 0;
            checkedTop = null;
            route.clear();
            nextSearch = scans = stalledSince = 0;
            destination = target;
            rim = null;
        }
        if (lower && !route.hasPlan() && inspectRim(player, sight, motor, tick, target)) return;
        if (lower && !route.hasPlan()) {
            // Recover narrow stair openings missed by the sparse ray fan. Each ray still stops at the first face.
            Vec3d ahead = player.getRotationVec(1).multiply(1, 0, 1).normalize();
            Vec3d side = new Vec3d(-ahead.z, 0, ahead.x);
            for (int offset = -2; offset <= 2; offset++) {
                Vec3d surface = player.getPos().add(ahead.multiply(4)).add(side.multiply(offset)).add(0, -1.5, 0);
                sight.inspectChannelPoint(surface);
            }
        }
        if (higher && !route.hasPlan()) {
            PursuitClimb.inspect(sight, feet, seen, tick);
            if (tick < inspectAboveUntil && player.isOnGround()) {
                motor.lookAtAngles(player.getYaw(), -78, Motor.LookMode.NORMAL);
                status = "checking room to climb toward the player";
                if (player.getPitch() > -65) return;
                if (PursuitClimb.inspectAbove(player, world, sight, feet, target.getY()))
                    checkedTop = feet.withY(target.getY());
                inspectAboveUntil = tick;
            }
        }
        if (!route.hasPlan() && tick >= nextSearch) {
            var options = walking(player.getHealth());
            var path = pathfinder.search(sight, player, feet, Pathfinder.Goal.near(target, .75), options);
            detour = climbing = false;
            if (higher && !path.complete() && player.isOnGround() && !player.isTouchingWater()) {
                var up = PursuitClimb.access(sight, pathfinder, player, feet, seen, plan.availableForClimb(player.getInventory()));
                if (up != null) {
                    path = up;
                    climbing = true;
                    inspectAboveUntil = 0;
                } else {
                    var closer = PursuitClimb.approach(sight, pathfinder, player, feet, seen, options);
                    if (closer.complete() && !closer.isEmpty()) {
                        path = closer;
                        inspectAboveUntil = 0;
                    } else if (closer.complete() && inspectAboveUntil == 0 && plan.availableForClimb(player.getInventory()) > 0) {
                        inspectAboveUntil = tick + 36;
                        motor.lookAtAngles(player.getYaw(), -78, Motor.LookMode.NORMAL);
                        status = "checking room to climb toward the player";
                        return;
                    }
                }
            }
            checked.values().removeIf(until -> tick >= until);
            boolean blocked = path.isEmpty() || !path.complete() && visited.contains(path.bestNode());
            if (path.complete()) stair = null;
            if (stair != null && player.isOnGround()) {
                var tread = stair.next(sight, player, feet, options.maxDrop());
                if (tread != null) {
                    path = tread;
                    blocked = false;
                } else stair = null;
            }
            if (lower && !path.complete() && (blocked || path.bestNode().getY() >= feet.getY())) {
                var lowerStep = lowerExit(sight, pathfinder, player, feet, target, options);
                if (lowerStep == null && (rim = opening(sight, feet, target)) != null) {
                    lipCell = feet;
                    inspectUntil = tick + 24;
                    if (inspectRim(player, sight, motor, tick, target)) return;
                }
                if (lowerStep == null && tick >= nextDescent && tick - plan.seenTick < 160
                        && player.isOnGround() && !player.isTouchingWater() && descent.preferredMethod() != SafeDescent.Method.AVOID) {
                    nextDescent = tick + 20;
                    var edge = descent.scanOverlook(player, world, target.getX() - feet.getX(), target.getZ() - feet.getZ());
                    if (relevantDrop(edge, feet, target) && edge.takeoffPos().equals(feet)
                            && !sight.isNearKnownLava(edge.dropCol().getX(), edge.landingY(), edge.dropCol().getZ())) {
                        var input = descent.buildInput(player, edge, true);
                        var choice = SafeDescent.evaluateBestMethod(input, SafeDescent.Method.AUTO);
                        if (edge.dropDepth() <= 24 && choice.method() != SafeDescent.Method.WATER_POUR
                                && choice.method() != SafeDescent.Method.BOAT_DROP && Perception.isSolidSupport(
                                sight.getObserved(edge.dropCol().withY(edge.landingY() - 1)))) {
                            for (Direction side : new Direction[]{edge.dropDir().rotateYClockwise(), edge.dropDir().rotateYCounterclockwise()}) {
                                var candidate = new PursuitStair(feet, edge.dropDir(), side, edge.landingY());
                                lowerStep = candidate.next(sight, player, feet, options.maxDrop());
                                if (lowerStep == null) continue;
                                stair = candidate;
                                stairGoal = target;
                                nextDescent = tick + 240;
                                break;
                            }
                        }
                        if (lowerStep == null && choice.shouldDescend() && choice.refusedReason().isEmpty()) {
                            descent.startDescent(player, world, choice.method(), edge.landingY(), edge.dropCol());
                            nextDescent = tick + 240;
                            status = "checking a drop toward the player";
                            return;
                        }
                    }
                }
                if (lowerStep == null) lowerStep = rimRoute(sight, pathfinder, player, feet, target, options);
                if (lowerStep != null) {
                    path = lowerStep;
                    blocked = false;
                    detour = path.bestNode().getY() >= feet.getY();
                }
            }
            if (blocked && scans > 0) {
                var alternative = alternate(player, sight, pathfinder, plan.trail, target, tick, options);
                if (alternative != null) {
                    path = alternative;
                    detour = true;
                    blocked = false;
                }
            }
            if (!blocked) {
                route.setPlan(path);
                destination = target;
                stalledSince = 0;
            } else {
                scans++;
                nextSearch = tick + 10;
            }
        }
        if (route.hasPlan()) {
            if (climbing && route.isMidPillar() && player.isOnGround()) {
                var top = feet.withY(target.getY());
                if (!top.equals(checkedTop)) {
                    motor.lookAtAngles(player.getYaw(), -78, Motor.LookMode.NORMAL);
                    status = "checking overhead before climbing";
                    if (player.getPitch() > -65) return;
                    if (!PursuitClimb.inspectAbove(player, world, sight, feet, target.getY())) {
                        route.clear();
                        nextSearch = tick + 1;
                        return;
                    }
                    checkedTop = top;
                }
            }
            var result = route.tick(tick, true);
            if (climbing && result == RouteExecutor.Status.COMPLETE) {
                motor.lookAtPoint(seen.add(0, 1, 0), Motor.LookMode.NORMAL);
                status = "checking the way across to the player";
                checkedTop = null;
                nextSearch = tick + 6;
                climbing = false;
                return;
            }
            if (result != RouteExecutor.Status.INVALIDATED && result != RouteExecutor.Status.STUCK) {
                status = climbing ? "climbing toward the requesting player" : detour ? "taking a detour toward the player"
                    : lower && route.currentPlan().bestNode().getY() < feet.getY() ? "descending toward the player"
                    : plan.recentLabel(tick) ? "approaching the player's name tag"
                    : fresh ? "walking to the requesting player" : "retracing the player's path";
                return;
            }
            route.clear();
            stair = null;
            nextSearch = tick + 5;
            scans++;
        }
        look(player, motor, seen, tick);
        status = tick - lastProgress > 100 ? "route blocked; looking for a way around"
            : lower ? "checking the slope for a safe descent" : "looking for a passage to the player";
    }
}
