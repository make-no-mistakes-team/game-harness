package io.gameharness.survival;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Select an observed destination first. A ground route, swim, or constructed
 * passage must separately demonstrate that it can actually get there. */
final class TerrainPassage {
    private static final int[] RANGES = {5, 6, 8, 10, 12, 16, 21, 26};
    private record Retired(BlockPos site, int radiusSquared, boolean landed, int until) {}
    private final Retired[] retired = new Retired[24];
    private int rejected, lastGain;
    private double best;
    private BlockPos origin, destination;
    private boolean replanned, leavingCover;
    private BlockPos exterior, bypassedEntrance;
    private BlockPos checkedLanding;
    private int checkedAt;
    private int exteriorTick;
    static final Pathfinder.Options WALK = new Pathfinder.Options(false, true, false, false, false, true, 2, 0);

    void reset() {
        Arrays.fill(retired, null);
        rejected = 0;
        exterior = null;
        checkedLanding = null;
        clear();
    }

    BlockPos target() { return destination; }
    void clear() {
        origin = destination = null;
        bypassedEntrance = null;
        leavingCover = false;
    }

    boolean leavingCover() { return leavingCover; }

    /** A recent exterior landing can be several steps downhill from a dark
     * overhang. Do not treat sky light at the bottom of a shaft as a route. */
    void walkedOutside(BlockPos tread, int tick) {
        if (leavingCover) return;
        exterior = tread.toImmutable();
        exteriorTick = tick;
    }

    boolean nearExterior(BlockPos feet, int tick) {
        return exterior != null && tick - exteriorTick <= 160 && !feet.equals(exterior)
            && feet.getSquaredDistance(exterior) <= 16 * 16
            && feet.getY() >= exterior.getY() - 2 && feet.getY() <= exterior.getY() + 8;
    }

    // Two distant slopes can also be the sides of a low river bank. Check
    // the actual tread on each side of the lip even while the rim is cached.
    boolean openBank(BlockPos feet, int tick, boolean skyVisible, ShoreExit.Probe probe) {
        if (!skyVisible || feet.getY() < 60 || !usableBank(feet, probe)) return false;
        if (exterior != null && tick - exteriorTick <= 160 && feet.getSquaredDistance(exterior) <= 8
                && ShoreExit.dry(exterior, probe) && ShoreExit.dry(feet, probe)) return true;
        if (probe.at(feet.down()) == ShoreExit.Cell.WATER)
            return probe.at(feet) == ShoreExit.Cell.OPEN && probe.at(feet.up()) == ShoreExit.Cell.OPEN;
        if (!ShoreExit.dry(feet, probe)) return false;
        for (var side : Direction.Type.HORIZONTAL) {
            var adjacent = feet.offset(side);
            if (probe.at(adjacent) == ShoreExit.Cell.WATER || probe.at(adjacent.down()) == ShoreExit.Cell.WATER)
                return true;
        }
        return false;
    }

    // Reaching a dark landing can expose the next flight. Try a short,
    // reversible rise along the requested bearing before retracing the pass.
    Pathfinder.Plan leaveCover(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                              BlockPos feet, int tick, double bearing, SurfaceCourse course) {
        if (!nearExterior(feet, tick)) return null;
        if (gain(exterior, feet, bearing) >= 2 && course.allowsPassage(Vec3d.ofBottomCenter(feet), bearing, tick)) {
            var rise = new UphillRoute().plan(paths, sight, player, feet, feet.getY() + 3,
                Math.cos(bearing), Math.sin(bearing), false,
                p -> gain(feet, p, bearing) >= -.5 && !course.revisits(p, tick));
            if (useful(rise, feet, bearing) && !avoids(rise.bestNode(), tick)
                    && ShoreExit.continuation(rise.bestNode(), bearing, p -> TaskRunner.terrainCell(sight.getObserved(p)))) {
                begin(feet, rise.bestNode(), tick);
                bypassedEntrance = exterior;
                return rise;
            }
        }
        return walkOut(paths, sight, player, feet, tick);
    }

    Pathfinder.Plan walkOut(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                            BlockPos feet, int tick) {
        if (!nearExterior(feet, tick)) return null;
        var plan = paths.search(sight, player, feet, Pathfinder.Goal.near(exterior, 0), WALK);
        if (!plan.complete() || plan.isEmpty() || plan.steps().size() > 22) return null;
        for (var step : plan.steps()) {
            var p = step.to();
            if (!step.toBreak().isEmpty() || !step.toPlace().isEmpty()
                    || Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ())) return null;
        }
        begin(feet, exterior, tick);
        leavingCover = true;
        exterior = null;
        return plan;
    }

    private void retire(BlockPos site, int radiusSquared, boolean landed, int tick) {
        retired[rejected++ % retired.length] = new Retired(site.toImmutable(), radiusSquared, landed, tick + 1200);
    }

    /** A local touchdown isn't a new exit. Don't walk back across it on the next order. */
    void arrived(int tick) {
        // A failed rise can still use the old way back. After touchdown,
        // don't undo the climb just because the next tread is still dim.
        if (exterior != null && exterior.equals(bypassedEntrance)) exterior = null;
        retire(origin, 9, true, tick);
        retire(destination, 9, true, tick);
        clear();
    }

    void failed(BlockPos goal, int tick) {
        rejectedRoute(origin, goal, tick);
    }

    void rejectedRoute(BlockPos from, BlockPos goal, int tick) {
        // A failed short step shouldn't retire the entire adjacent hillside.
        retire(goal, from != null && from.getSquaredDistance(goal) < 25 ? 2 : 25, false, tick);
        clear();
    }

    boolean avoids(BlockPos goal, int tick) {
        for (Retired r : retired) {
            if (r == null || tick >= r.until) continue;
            // Do not blacklist the next observed riser above a successful landing.
            if (r.landed && goal.getY() >= r.site.getY() + 2) continue;
            if (r.site.getSquaredDistance(goal) <= r.radiusSquared) return true;
        }
        return false;
    }

    void begin(BlockPos feet, BlockPos goal, int tick) {
        origin = feet.toImmutable();
        replanned = false;
        destination = goal.toImmutable();
        best = remaining(feet);
        lastGain = tick;
    }

    boolean retryEdge() {
        if (replanned) return false;
        replanned = true;
        return true;
    }

    double heading() {
        return Math.atan2(destination.getZ() - origin.getZ(), destination.getX() - origin.getX());
    }

    private double remaining(BlockPos feet) {
        return Math.hypot(feet.getX() - destination.getX(), feet.getZ() - destination.getZ())
            + 1.5 * Math.abs(feet.getY() - destination.getY());
    }

    boolean advancing(BlockPos feet, int tick) {
        double distance = remaining(feet);
        if (distance + .75 <= best) {
            best = distance;
            lastGain = tick;
        }
        return tick - lastGain < 120;
    }

    static boolean island(int wideWaterSectors, int dryRunouts) {
        return wideWaterSectors >= 6 && dryRunouts == 0;
    }

    static boolean belowRim(BlockPos feet, ShoreExit.Probe probe) {
        // A shelf on the wall of an open shaft can see full daylight
        // with no dry exit in sight. The upper rim need not be visible.
        if (feet.getY() < 64 && !usableBank(feet, probe)
                && (feet.getY() < 60 || exposedLip(feet, probe))) return true;
        int high = 0;
        BlockPos.Mutable cell = new BlockPos.Mutable();
        for (int i = 0; i < 12; i++) {
            double angle = i * Math.PI / 6;
            for (int r = 5; r <= 15; r += 5) {
                int x = feet.getX() + (int) Math.round(Math.cos(angle) * r);
                int z = feet.getZ() + (int) Math.round(Math.sin(angle) * r);
                if (floor(cell, x, z, feet.getY() + 4, feet.getY() + 12, probe)) {
                    if (++high >= 2) return true;
                    break;
                }
            }
        }
        return false;
    }

    private static boolean exposedLip(BlockPos feet, ShoreExit.Probe probe) {
        for (var dir : Direction.Type.HORIZONTAL) {
            var edge = feet.offset(dir);
            if (probe.at(edge) == ShoreExit.Cell.OPEN && probe.at(edge.down()) == ShoreExit.Cell.OPEN
                    && probe.at(edge.down(2)) == ShoreExit.Cell.OPEN) return true;
        }
        return false;
    }

    // At least one nearby landing must offer a way out to the side.
    // A single row of stairs back down into the shaft is not a bank.
    static boolean usableBank(BlockPos feet, ShoreExit.Probe probe) {
        for (var dir : Direction.Type.HORIZONTAL) {
            var first = ShoreExit.tread(feet, dir, probe);
            if (first == null || first.getY() < feet.getY()) continue;
            var left = ShoreExit.tread(first, dir.rotateYCounterclockwise(), probe);
            var right = ShoreExit.tread(first, dir.rotateYClockwise(), probe);
            if (left != null && left.getY() >= feet.getY() || right != null && right.getY() >= feet.getY())
                return true;
        }
        return false;
    }

    private static boolean floor(BlockPos.Mutable cell, int x, int z, int low, int high, ShoreExit.Probe probe) {
        for (int y = high; y >= low; y--) {
            if (probe.at(cell.set(x, y - 1, z)) == ShoreExit.Cell.SOLID
                    && probe.at(cell.set(x, y + 1, z)) == ShoreExit.Cell.OPEN
                    && probe.at(cell.set(x, y, z)) == ShoreExit.Cell.OPEN) return true;
        }
        return false;
    }

    static double gain(BlockPos from, BlockPos to, double axis) {
        return (to.getX() - from.getX()) * Math.cos(axis) + (to.getZ() - from.getZ()) * Math.sin(axis);
    }

    /** Judge the whole route against the request, never just against a local turn.
     * Allow a short flank, but don't fund long crossings parallel to the bank. */
    static boolean advances(BlockPos from, BlockPos to, double axis) {
        double distance = Math.hypot(to.getX() - from.getX(), to.getZ() - from.getZ());
        double forward = gain(from, to, axis);
        return distance > 0 && forward >= .5 && (distance < 4 || forward >= distance * .5);
    }

    /** A set of acceptable landings gives A* a choice of approaches. An ordinary
     * stair and a short contour compete with cuts and placements on actual cost.
     * The destination must be witnessed ground with room to continue beyond it. */
    Pathfinder.Goal onward(BlockPos feet, double axis, SurfaceCourse course, ShoreExit.Probe probe,
                           int tick, boolean walking) {
        double east = Math.cos(axis), south = Math.sin(axis);
        Vec3d from = Vec3d.ofBottomCenter(feet);
        return new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                int dx = x - feet.getX(), dz = z - feet.getZ();
                double along = dx * east + dz * south;
                int rise = y - feet.getY();
                if (along < (walking ? 5 : 7) && (rise < 2 || along < 3)) return false;
                if (walking && rise < -2) return false;
                BlockPos end = new BlockPos(x, y, z);
                return advances(feet, end, axis) && !avoids(end, tick) && !course.revisits(end, tick)
                    && course.allowsWater(from, Math.atan2(dz, dx), tick)
                    && ShoreExit.dry(end, probe) && ShoreExit.continuation(end, axis, probe);
            }
            public double heuristic(int x, int y, int z) {
                int dx = x - feet.getX(), dz = z - feet.getZ();
                return 4.2 * Math.max(0, 7 - dx * east - dz * south)
                    + 2 * Math.abs(dx * south - dz * east);
            }
            public boolean allowsStep(Pathfinder.Step step) {
                BlockPos to = step.to();
                int dx = to.getX() - feet.getX(), dz = to.getZ() - feet.getZ();
                double along = dx * east + dz * south;
                // A failed face still permits a different initial edge around it.
                if (step.from().equals(feet) && (dx != 0 || dz != 0)
                        && !course.allowsPassage(from, Math.atan2(dz, dx), tick)) return false;
                return (!walking || to.getY() >= feet.getY() - 2)
                    && along >= -2 && along <= 13 && Math.abs(dx * south - dz * east) <= 6
                    && to.getY() <= feet.getY() + 8;
            }
            public boolean acceptsPartial(int x, int y, int z) { return false; }
        };
    }

    // Cover or a sighted lower bank can indicate a one-step descent. Recheck
    // only this adjacent one-step landing, never the columns beyond it.
    // The local check neither records hidden material nor prices a longer path.
    Pathfinder.Step coveredLanding(Perception sight, BlockPos feet, BlockPos site, Pathfinder.Step proposal,
                                    SurfaceCourse course, int tick, Function<BlockPos, BlockState> live) {
        if (proposal.kind() != Pathfinder.MoveKind.BRIDGE || !proposal.from().equals(feet)
                || feet.getManhattanDistance(proposal.to()) != 1) return null;
        var landing = proposal.to().down();
        if (landing.equals(checkedLanding) && tick - checkedAt < 40 || avoids(landing, tick)
                || course.revisits(landing, tick) || landing.getSquaredDistance(site) >= feet.getSquaredDistance(site))
            return null;
        var cover = sight.getObserved(landing);
        double bearing = Math.atan2(landing.getZ() - feet.getZ(), landing.getX() - feet.getX());
        var beyond = landing.add(proposal.to().subtract(feet));
        boolean runout = ShoreExit.dry(beyond, p -> TaskRunner.terrainCell(sight.getObserved(p)));
        if (!Pathfinder.dry(cover) || !cover.isReplaceable()
                || site.getY() > feet.getY() && !runout
                || cover.isAir() && !runout && site.getY() != landing.getY()
                || !Pathfinder.dry(sight.getObserved(landing.up())) || !Pathfinder.dry(sight.getObserved(landing.up(2)))
                || !Perception.isSolidSupport(sight.getObserved(feet.down()))
                || !course.allowsPassage(Vec3d.ofBottomCenter(feet), bearing, tick)
                || Pathfinder.isAdjacentToOpenLavaDrop(sight, landing.getX(), landing.getY(), landing.getZ())) return null;
        var support = sight.getObserved(landing.down());
        if (support != null && !Perception.isSolidSupport(support)) return null;
        checkedLanding = landing;
        checkedAt = tick;
        if (live.apply(landing) != cover || !Pathfinder.dry(live.apply(landing.up()))
                || !Perception.isSolidSupport(live.apply(landing.down()))) return null;
        return new Pathfinder.Step(feet, landing, Pathfinder.MoveKind.DROP, List.of(), List.of(), 8.7);
    }

    /**
     * Sparse sight can prove a high deck all the way across while proving
     * only the first few lower treads. Walk to a useful nearer landing if
     * it passes the first proposed build and has a witnessed way onward.
     * The next approach still owes the original waypoint or interaction.
     */
    Pathfinder.Plan groundApproach(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                   BlockPos feet, BlockPos site, BlockPos buildFrom, boolean climbing,
                                   SurfaceCourse course, int tick) {
        double dx = site.getX() - feet.getX(), dz = site.getZ() - feet.getZ();
        double distance = Math.hypot(dx, dz);
        if (distance < 1 || !Perception.isSolidSupport(sight.getObserved(feet.down()))
                || !Pathfinder.dry(sight.getObserved(feet)) || !Pathfinder.dry(sight.getObserved(feet.up()))) return null;
        double bearing = Math.atan2(dz, dx);
        double east = dx / distance, south = dz / distance;
        double needed = buildFrom == null ? 2 : Math.max(2, gain(feet, buildFrom, bearing) + .75);
        Vec3d from = Vec3d.ofBottomCenter(feet);
        ShoreExit.Probe probe = pos -> TaskRunner.terrainCell(sight.getObserved(pos));
        var goal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                return x == site.getX() && y == site.getY() && z == site.getZ();
            }
            public double heuristic(int x, int y, int z) {
                return 4.2 * Math.hypot(x - site.getX(), z - site.getZ()) + 2.8 * Math.abs(y - site.getY());
            }
            public boolean allowsStep(Pathfinder.Step step) {
                var to = step.to();
                int x = to.getX() - feet.getX(), z = to.getZ() - feet.getZ();
                double along = x * east + z * south;
                if (along < -1 || along > Math.min(10, distance + 1) || Math.abs(z * east - x * south) > 3
                        || to.getY() < feet.getY() - 2 || to.getY() > feet.getY() + 4
                        || step.from().equals(feet) && !course.allowsPassage(from, Math.atan2(z, x), tick)) return false;
                return ShoreExit.dry(to, probe)
                    && !Pathfinder.isAdjacentToOpenLavaDrop(sight, to.getX(), to.getY(), to.getZ());
            }
            public boolean acceptsPartial(int x, int y, int z) {
                BlockPos end = new BlockPos(x, y, z);
                return gain(feet, end, bearing) >= needed && y >= site.getY() - 1
                    && (!climbing || y > feet.getY()) && end.getSquaredDistance(site) < feet.getSquaredDistance(site)
                    && !avoids(end, tick) && !course.revisits(end, tick)
                    && ShoreExit.continuation(end, bearing, probe);
            }
        };
        var walk = paths.search(sight, player, feet, goal, WALK);
        if (walk.isEmpty() || walk.steps().size() > 14) return null;
        if (walk.complete()) return useful(walk, feet, bearing) ? walk : null;
        // A two-block drop into a dead-end pit may require the very bridge
        // we're considering. Keep the span unless the way out was proved.
        for (var step : walk.steps()) if (step.from().getY() - step.to().getY() > 1) return null;
        var approach = new Pathfinder.Plan(walk.steps(), true, walk.bestNode(), true);
        return useful(approach, feet, bearing) ? approach : null;
    }

    /** Avoid a long out-and-back disguised by a good final position. A real
     * rise can spend extra steps on a switchback without losing the destination. */
    static boolean useful(Pathfinder.Plan path, BlockPos feet, double axis) {
        if (path == null || !path.complete() || path.isEmpty() || !advances(feet, path.bestNode(), axis)) return false;
        int rise = Math.max(0, path.bestNode().getY() - feet.getY());
        double length = 0;
        int blocks = 0;
        for (var step : path.steps()) {
            blocks += step.toPlace().size();
            length += Math.hypot(step.to().getX() - step.from().getX(), step.to().getZ() - step.from().getZ());
        }
        double along = gain(feet, path.bestNode(), axis);
        return length <= 4 + 2 * along + rise && blocks <= Math.min(12, Math.ceil(along) + rise);
    }

    /** A two-high lip often needs just one head cut or a temporary step.
     * Prefer its witnessed upper tread to a long route along the hillside.
     * The pathfinder must still prove the entire ascent from the current feet. */
    private BlockPos nearbyRise(BlockPos feet, double heading, BlockPos waypoint, SurfaceCourse course,
                                ShoreExit.Probe probe, int tick) {
        Vec3d from = Vec3d.ofBottomCenter(feet);
        double best = .45;
        BlockPos choice = null;
        for (Direction side : Direction.Type.HORIZONTAL) {
            double angle = Math.atan2(side.getOffsetZ(), side.getOffsetX());
            double alignment = Math.cos(heading - angle);
            if (alignment <= best || !course.allows(from, angle, tick)) continue;
            BlockPos face = feet.offset(side);
            if (probe.at(face) != ShoreExit.Cell.SOLID || probe.at(face.up()) != ShoreExit.Cell.SOLID) continue;
            for (int rise = 2; rise <= 3; rise++) {
                BlockPos lip = face.up(rise);
                if (!ShoreExit.dry(lip, probe)) continue;
                BlockPos beyond = lip.offset(side);
                BlockPos goal = ShoreExit.dry(beyond, probe) ? beyond : lip;
                if (avoids(goal, tick) || waypoint != null && goal.getSquaredDistance(waypoint) >= feet.getSquaredDistance(waypoint)) break;
                choice = goal;
                best = alignment;
                break;
            }
            // The body observation can establish a single stair even if the
            // head cell above the crest isn't visible yet. Keep the solid
            // footing and let the observed route check the one cut.
            if (alignment > best && probe.at(face.up(2)) == ShoreExit.Cell.OPEN
                    && probe.at(feet.up(2)) == ShoreExit.Cell.OPEN && !avoids(face.up(), tick)
                    && (waypoint == null || face.up().getSquaredDistance(waypoint) < feet.getSquaredDistance(waypoint))) {
                choice = face.up();
                best = alignment;
            }
        }
        return choice;
    }

    // The passage planner permits two blocks of total descent. Offer a short
    // flight down the slope, not a distant floor seen across an unknown gap.
    private BlockPos downhill(BlockPos feet, double heading, BlockPos waypoint, SurfaceCourse course,
                              ShoreExit.Probe probe, int tick) {
        Vec3d from = Vec3d.ofBottomCenter(feet);
        double best = .45;
        BlockPos choice = null;
        for (Direction side : Direction.Type.HORIZONTAL) {
            double angle = Math.atan2(side.getOffsetZ(), side.getOffsetX());
            double alignment = Math.cos(heading - angle);
            if (alignment <= best || !course.allows(from, angle, tick)) continue;
            BlockPos step = feet;
            for (int d = 1; d <= 4; d++) {
                BlockPos next = step.offset(side);
                if (!ShoreExit.dry(next, probe)) {
                    if (step.getY() <= feet.getY() - 2 || probe.at(next.up()) != ShoreExit.Cell.OPEN
                            || !ShoreExit.dry(next.down(), probe)) break;
                    next = next.down();
                }
                step = next;
                if (d < 2 || step.getY() >= feet.getY() || ShoreExit.tread(step, side, probe) == null
                        || avoids(step, tick) || course.revisits(step, tick)
                        || waypoint != null && step.getSquaredDistance(waypoint) >= feet.getSquaredDistance(waypoint)) continue;
                choice = step;
                best = alignment;
            }
        }
        return choice;
    }

    BlockPos select(BlockPos feet, double heading, BlockPos waypoint, boolean climbing,
                    SurfaceCourse course, ShoreExit.Probe probe, int tick) {
        Vec3d from = Vec3d.ofBottomCenter(feet);
        BlockPos.Mutable cell = new BlockPos.Mutable();
        double remaining = waypoint == null ? 0 : feet.getSquaredDistance(waypoint);
        double forwardX = Math.cos(heading), forwardZ = Math.sin(heading);
        if (waypoint != null && remaining <= 26 * 26 && !avoids(waypoint, tick)
                && floor(cell, waypoint.getX(), waypoint.getZ(), waypoint.getY(), waypoint.getY(), probe)) {
            return waypoint;
        }
        BlockPos riseTarget = nearbyRise(feet, heading, waypoint, course, probe, tick);
        if (riseTarget != null) return riseTarget;
        if (!climbing) {
            BlockPos descent = downhill(feet, heading, waypoint, course, probe, tick);
            if (descent != null) return descent;
        }
        remaining = Math.sqrt(remaining);
        BlockPos choice = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < 24; i++) {
            double angle = i * Math.PI / 12;
            if (!course.allows(from, angle, tick)) continue;
            double alignment = Math.cos(angle - heading);
            if (alignment < .45) continue;
            double direction = 40 * alignment + course.headingScore(from, angle);
            double dx = Math.cos(angle), dz = Math.sin(angle);
            for (int r : RANGES) {
                int x = feet.getX() + (int) Math.round(dx * r);
                int z = feet.getZ() + (int) Math.round(dz * r);
                if (!floor(cell, x, z, feet.getY() - 1, feet.getY() + (climbing ? 12 : 5), probe)
                        || avoids(cell, tick) || course.revisits(cell, tick)) continue;
                double gain = waypoint == null ? (x - feet.getX()) * forwardX + (z - feet.getZ()) * forwardZ
                    : remaining - Math.sqrt(cell.getSquaredDistance(waypoint));
                if (gain < 1 || waypoint == null && !advances(feet, cell, heading)) continue;
                int rise = cell.getY() - feet.getY();
                double score = direction + .5 * gain - .9 * Math.abs(r - 14) + (climbing ? rise : -Math.abs(rise))
                    + course.outwardGain(from, cell);
                if (score > bestScore) {
                    bestScore = score;
                    choice = cell.toImmutable();
                }
            }
        }
        return choice;
    }
}
