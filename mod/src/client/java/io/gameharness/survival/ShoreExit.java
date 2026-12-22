package io.gameharness.survival;

import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A water jump loses fluid contact well before touchdown. Own the whole crossing of the lip. */
final class ShoreExit {
    enum Cell { OPEN, WATER, SOLID, BLOCKED }
    interface Probe {
        Cell at(BlockPos p);
        default double risk(BlockPos bank) { return 0; }
    }

    /** Prefer a dry exit away from witnessed danger without turning the
     * only way out into a wall. Surfacing keeps its normal priority. */
    static Probe bankChoices(Probe terrain, PolarBearSafety bears, boolean submerged, int air) {
        var families = bears.families();
        var warning = bears.warning();
        if (submerged || air < 250 || families.isEmpty() && warning == null) return terrain;
        return new Probe() {
            public Cell at(BlockPos p) { return terrain.at(p); }

            public double risk(BlockPos bank) {
                double risk = PolarBearSafety.cost(families, bank);
                if (warning != null) risk = Math.max(risk, 8 * (9 - Math.sqrt(bank.getSquaredDistance(warning))));
                // Two banks can be equally far from the adult while only
                // one would put the swimmer shoulder to shoulder with a cub.
                double cubSpace = 3;
                for (var pair : families) cubSpace = Math.min(cubSpace, Math.sqrt(bank.getSquaredDistance(pair.cub())));
                return risk + 8 * (3 - cubSpace);
            }
        };
    }
    record Step(BlockPos target, boolean jump, BlockPos cut) {}

    private final Map<BlockPos, Integer> failed = new HashMap<>();
    private BlockPos lastWater;
    private BlockPos entry;
    private int entryTick;
    private int glanceUntil, nextGlance;
    private boolean checkedLaunch;
    private int scanRow;
    private double glanceBearing;
    private BlockPos glanceFrom;
    private Vec3d runout;
    private BlockPos target;
    private BlockPos swimFrom;
    private final BlockPos[] channelTrail = new BlockPos[16];
    private int visits;
    private BlockPos cutting;
    private float bestCut;
    private int stepsAlongWall;
    private double heading;
    private int dryTicks;
    private double bestDistance;
    private int progressTick;
    private int inlandUntil;
    private boolean carving;
    private boolean swimming;
    private BlockPos plannedBank;
    private double crossingHeading;
    private boolean arrived;
    private static final int REPAIR_AT = 60;
    private Vec3d effortOrigin;
    private int effort, lastEffortTick, lastCrack = -100;
    private boolean repairing, changedStance;
    private final Set<BlockPos> tried = new HashSet<>();

    int stalledTicks() { return repairing && dryTicks < 3 ? effort : 0; }
    boolean blocked() { return stalledTicks() >= 180 && target == null; }
    BlockPos waterline() { return lastWater; }

    private void resetEffort(Vec3d pos) {
        effortOrigin = pos;
        effort = 0;
        repairing = changedStance = false;
        tried.clear();
    }

    private void watch(Vec3d pos, int tick) {
        if (effortOrigin == null || Math.hypot(pos.x - effortOrigin.x, pos.z - effortOrigin.z) >= 2.5)
            resetEffort(pos);
        if (tick != lastEffortTick && tick - lastCrack > 2) effort++;
        lastEffortTick = tick;
        // A new task, a new steering target and the two sides of a cell seam
        // all share this clock. Don't break a productive swing.
        if (effort >= REPAIR_AT && !repairing && tick - lastCrack > 2
                && (!carving || tick - progressTick >= 20)) {
            repairing = true;
            if (target != null) reject(tick);
        }
    }

    boolean active() { return lastWater != null; }
    boolean inChannel() { return swimming; }
    double heading() { return heading; }
    boolean arrived() { return arrived; }
    BlockPos recentWater(int tick) { return tick - entryTick < 200 ? entry : null; }
    double steering() {
        return swimming ? Math.atan2(target.getZ() - swimFrom.getZ(), target.getX() - swimFrom.getX()) : heading;
    }

    boolean surveying(int tick) { return tick < glanceUntil; }
    double surveyBearing() { return glanceBearing; }

    void cancelSurvey() { glanceUntil = 0; }

    /** A few surface samples justify looking at the far lip, never walking into the gap. */
    Vec3d survey(BlockPos feet, double bearing, int tick, Probe probe) {
        return survey(feet, bearing, tick, probe, false);
    }

    Vec3d survey(BlockPos feet, double bearing, int tick, Probe probe, boolean boat) {
        if (surveying(tick)) return runout;
        // A newly supplied boat needs a hull-width look even where the
        // recent survey for a walkable far bank came up empty.
        boolean newLaunch = boat && !checkedLaunch;
        if (!newLaunch && tick < nextGlance) return null;
        // A failed look at the same stretch of shore shouldn't turn us back
        // from an inland detour. A different bearing or bank is new evidence.
        if (!newLaunch && glanceFrom != null && tick < nextGlance + 300 && feet.getSquaredDistance(glanceFrom) <= 36
                && Math.cos(bearing - glanceBearing) > .9) return null;
        double dx = Math.cos(bearing), dz = Math.sin(bearing);
        int samples = 0, distance = 0, level = feet.getY();
        BlockPos previous = feet, water = null;
        for (int d = 1; d <= 25; d++) {
            BlockPos p = feet.add((int) Math.round(dx * d), level - feet.getY(), (int) Math.round(dz * d));
            if (p.equals(previous)) continue;
            previous = p;
            if (samples == 0) {
                if (d > 4) return null;
                // Missing air samples must not suppress the *look*. Only a fully
                // witnessed breathable lane can subsequently authorize travel.
                for (int i = 0; i < 2 && probe.at(p) != Cell.WATER && probe.at(p) != Cell.SOLID; i++) p = p.down();
            }
            if (probe.at(p) == Cell.WATER) {
                water = p;
                level = p.getY();
                samples++;
                distance = d + 2;
            } else if (samples > 0 && probe.at(p) == Cell.SOLID) {
                distance = d + 1;
                break;
            }
        }
        if (water == null || samples == 1 && probe.at(water.east()) != Cell.WATER && probe.at(water.west()) != Cell.WATER
                && probe.at(water.north()) != Cell.WATER && probe.at(water.south()) != Cell.WATER) return null;
        checkedLaunch = boat;
        glanceUntil = tick + (boat ? 16 : 10);
        nextGlance = tick + 100;
        glanceBearing = bearing;
        glanceFrom = feet.toImmutable();
        scanRow = 0;
        runout = new Vec3d(feet.getX() + 0.5 + distance * dx, level + 1, feet.getZ() + 0.5 + distance * dz);
        return runout;
    }

    /** Spend the look on consecutive bands: the usual sparse fan can skip an
     * entire water tile, particularly at the shallow angle to a distant lip. */
    Vec3d focus(Vec3d pos) {
        if (scanRow != 0) return runout;
        return new Vec3d(pos.x + 3 * Math.cos(glanceBearing), runout.y, pos.z + 3 * Math.sin(glanceBearing));
    }

    void inspectRunout(Vec3d pos, float yaw, float pitch, int tick, Perception sight) {
        if (!surveying(tick) || Math.cos(Math.toRadians(yaw + 90) - glanceBearing) < 0.9) return;
        if (scanRow == 0) {
            if (pitch < 22) return;
            glanceUntil = tick + 10;
        }
        inspectBand(pos, (int) Math.floor(runout.y) - 1, glanceBearing, 1 + scanRow * 3, sight);
        scanRow++;
    }

    static void inspectBand(Vec3d pos, int level, double bearing, int start, Perception sight) {
        // The normal ray samples air at whole distances. Verify the exact
        // in-view cells over the nearby launch lane.
        inspectBand(pos, level, bearing, start, p -> sight.getObserved(p) != null,
            p -> Perception.isSolidSupport(sight.getObserved(p)),
            start <= 10 ? sight::inspectWaterline : sight::inspectChannelPoint);
    }

    static void inspectBand(Vec3d pos, int level, double bearing, int start, Predicate<BlockPos> known,
                            Predicate<BlockPos> solid, Consumer<Vec3d> cast) {
        double dx = Math.cos(bearing), dz = Math.sin(bearing);
        boolean alongX = Math.abs(dx) >= Math.abs(dz);
        double stride = 1 / Math.max(Math.abs(dx), Math.abs(dz));
        double slope = Math.min(Math.abs(dx), Math.abs(dz)) * stride;
        int width = start <= 10 ? BoatCrossing.surveyWidth(slope) : slope > .25 ? 2 : 1;
        for (int row = start; row < start + 3 && row <= 27; row++) {
            double distance = row * stride;
            BlockPos center = BlockPos.ofFloored(pos.x + dx * distance, level, pos.z + dz * distance);
            for (int side = -width; side <= width; side++) {
                BlockPos p = alongX ? center.add(0, 0, side) : center.add(side, 0, 0);
                if (!known.test(p)) {
                    // A ray to the water surface can hit the front lip instead of
                    // the next dry tread. Look at the top of that tread as well.
                    Vec3d base = Vec3d.ofBottomCenter(p);
                    cast.accept(base.add(0, 0.88, 0));
                    if (!known.test(p)) cast.accept(base.add(0, 0.99, 0));
                }
                for (int dy = 1; dy <= 2; dy++) {
                    BlockPos air = p.up(dy);
                    if (!known.test(air)) cast.accept(Vec3d.ofCenter(air));
                }
                if (solid.test(p.up()) && !known.test(p.up(3))) {
                    cast.accept(Vec3d.ofCenter(p.up(3)));
                }
            }
        }
    }

    /** A planned crossing hands off the lip and runout, never a new search for the nearest shore. */
    void land(BlockPos bank, double bearing, int tick) {
        plannedBank = bank;
        resetEffort(null);
        entry = null;
        crossingHeading = bearing;
        arrived = false;
        glanceUntil = 0;
        heading = bearing;
        lastWater = bank;
        dryTicks = visits = stepsAlongWall = 0;
        swimming = carving = false;
        aim(bank, bank, tick);
    }

    boolean avoidsReturn(int tick, double candidate) {
        return tick < inlandUntil && Math.cos(candidate - (arrived ? crossingHeading : heading)) < -0.25;
    }

    void reject(int tick) {
        if (target != null) {
            failed.put(target, tick + 140);
            if (repairing) tried.add(target);
        }
        target = null;
        carving = swimming = false;
    }

    /** Water slows mining. Give progress on this particular face time to
     * finish, but not a repeated aim or a fresh swing on the same uncut face. */
    void cutting(BlockPos cut, int tick, float progress) {
        if (!cut.equals(cutting)) {
            cutting = cut;
            bestCut = 0;
            progressTick = tick;
        }
        if (progress > bestCut) {
            bestCut = progress;
            lastCrack = progressTick = tick;
        }
    }

    private static double projection(Direction dir, double heading) {
        return dir.getOffsetX() * Math.cos(heading) + dir.getOffsetZ() * Math.sin(heading);
    }

    static boolean dry(BlockPos feet, Probe probe) {
        return probe.at(feet.down()) == Cell.SOLID && probe.at(feet) == Cell.OPEN && probe.at(feet.up()) == Cell.OPEN;
    }

    static BlockPos tread(BlockPos from, Direction dir, Probe probe) {
        BlockPos next = from.offset(dir);
        if (dry(next, probe)) return next;
        if (dry(next.up(), probe) && probe.at(from.up(2)) == Cell.OPEN) return next.up();
        if (dry(next.down(), probe) && probe.at(next.up()) == Cell.OPEN) return next.down();
        return null;
    }

    static boolean continuation(BlockPos bank, double bearing, Probe probe) {
        for (Direction dir : Direction.Type.HORIZONTAL) {
            if (projection(dir, bearing) > 0.25 && tread(bank, dir, probe) != null) return true;
        }
        return false;
    }

    static BlockPos surface(BlockPos feet, Probe probe) {
        if (probe.at(feet) == Cell.OPEN && probe.at(feet.down()) == Cell.WATER) return feet.down();
        for (int i = 0; i < 2 && probe.at(feet.up()) == Cell.WATER; i++) feet = feet.up();
        return feet;
    }

    static boolean breathable(BlockPos water, Probe probe) {
        return probe.at(water) == Cell.WATER && probe.at(water.up()) == Cell.OPEN
            && probe.at(water.up(2)) == Cell.OPEN;
    }

    /** Sweep a square body along the actual bearing. Sampling just the center ray
     * skips a shoulder column where a diagonal grazes a corner. */
    static boolean clearLane(Vec3d from, Vec3d to, int waterY, double radius, boolean hull, Probe probe) {
        double dx = to.x - from.x, dz = to.z - from.z;
        boolean alongX = Math.abs(dx) >= Math.abs(dz);
        double start = alongX ? from.x : from.z, end = alongX ? to.x : to.z;
        double lateral = alongX ? from.z : from.x;
        if (start == end) return true;
        double slope = (alongX ? dz : dx) / (end - start);
        double lo = Math.min(start, end), hi = Math.max(start, end);
        for (int i = (int) Math.floor(lo - radius); i <= Math.floor(hi + radius); i++) {
            double a = lateral + (Math.max(lo, i - radius) - start) * slope;
            double b = lateral + (Math.min(hi, i + 1 + radius) - start) * slope;
            for (int j = (int) Math.floor(Math.min(a, b) - radius); j <= Math.floor(Math.max(a, b) + radius); j++) {
                BlockPos p = new BlockPos(alongX ? i : j, waterY, alongX ? j : i);
                if (breathable(p, probe)) continue;
                if (hull) return false;
                // A shoulder can overlap the launch tread or a low edge of the destination.
                if (dry(p.up(), probe) || dry(p, probe)) continue;
                if (from.y >= waterY + 2 && Math.abs(i + 0.5 - start) <= 4 && dry(p.up(2), probe)) continue;
                return false;
            }
        }
        return true;
    }

    /** Stop at the first non-water column on each ray: never target a lawn behind a cliff. */
    BlockPos findBank(BlockPos water, int tick, double bearing, Probe probe) {
        double best = Double.NEGATIVE_INFINITY;
        BlockPos bank = null;
        for (Direction dir : Direction.Type.HORIZONTAL) {
            for (int d = 1; d <= 6; d++) {
                BlockPos next = water.offset(dir, d);
                if (breathable(next, probe)) continue;
                if (probe.at(next) == Cell.SOLID) {
                    if (probe.at(next.offset(dir.getOpposite()).up(2)) != Cell.OPEN) break;
                    next = next.up();
                }
                if (dry(next, probe) && !tried.contains(next) && failed.getOrDefault(next, 0) <= tick) {
                    double score = projection(dir, bearing) * 4 - d - probe.risk(next);
                    if (tread(next, dir, probe) != null) score += 4;
                    if (score > best) {
                        best = score;
                        bank = next;
                    }
                }
                break;
            }
        }
        return bank;
    }

    private BlockPos inland(BlockPos feet, int tick, Probe probe) {
        BlockPos best = null;
        double score = Double.NEGATIVE_INFINITY;
        for (Direction dir : Direction.Type.HORIZONTAL) {
            if (arrived && projection(dir, crossingHeading) < -.25) continue;
            BlockPos next = tread(feet, dir, probe);
            if (next == null || failed.getOrDefault(next, 0) > tick) continue;
            double gain = horizontal(next, lastWater) - horizontal(feet, lastWater);
            if (gain < 0) continue;
            double s = projection(dir, heading) + gain - probe.risk(next);
            if (s > score) {
                best = next;
                score = s;
            }
        }
        return best;
    }

    private static double horizontal(BlockPos a, BlockPos b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }

    private void aim(BlockPos feet, BlockPos goal, int tick) {
        target = goal;
        cutting = null;
        if (!swimming && horizontal(feet, goal) > 0) {
            heading = Math.atan2(goal.getZ() - feet.getZ(), goal.getX() - feet.getX());
        }
        progressTick = tick;
        bestDistance = Double.POSITIVE_INFINITY;
    }

    private boolean visited(BlockPos p) {
        for (int i = 0; i < Math.min(visits, channelTrail.length); i++) {
            BlockPos old = channelTrail[i];
            if (old.getX() == p.getX() && old.getZ() == p.getZ()) return true;
        }
        return false;
    }

    /** Crossing the block boundary is too early to turn toward a higher
     * bank. The trailing shoulder can still be pinned under the old ceiling. */
    static boolean clearedSeam(Vec3d pos, BlockPos from, BlockPos end) {
        int dx = Integer.signum(end.getX() - from.getX()), dz = Integer.signum(end.getZ() - from.getZ());
        return (pos.x - end.getX() - .5) * dx + (pos.z - end.getZ() - .5) * dz >= -.15;
    }

    static boolean overheadClear(Vec3d pos, BlockPos water, Probe probe) {
        for (int x = (int) Math.floor(pos.x - .3); x < pos.x + .3; x++) {
            for (int z = (int) Math.floor(pos.z - .3); z < pos.z + .3; z++) {
                if (probe.at(new BlockPos(x, water.getY() + 2, z)) != Cell.OPEN) return false;
            }
        }
        return true;
    }

    /** Move to a different takeoff, including a previously crossed cell if
     * necessary. A blocked bank must not repeatedly recapture this lane. */
    private BlockPos lateral(BlockPos water, int tick, Probe probe) {
        double best = Double.NEGATIVE_INFINITY;
        BlockPos result = null;
        for (Direction side : Direction.Type.HORIZONTAL) {
            for (int n = 1; n <= 4; n++) {
                BlockPos lane = water.offset(side, n);
                if (!breathable(lane, probe)) break;
                if (tried.contains(lane)) continue;
                double away = Math.hypot(lane.getX() + .5 - effortOrigin.x, lane.getZ() + .5 - effortOrigin.z);
                double score = away + Math.abs(Math.sin(heading) * side.getOffsetX()
                    - Math.cos(heading) * side.getOffsetZ());
                if (findBank(lane, tick, heading, probe) != null) score += 5;
                if (score > best) {
                    result = lane;
                    best = score;
                }
            }
        }
        return result;
    }

    private void seek(BlockPos water, int tick, Probe probe) {
        failed.values().removeIf(until -> until <= tick);
        if (repairing && !changedStance && tried.size() < 5) {
            BlockPos alternate = lateral(water, tick, probe);
            if (alternate != null) {
                tried.add(alternate);
                swimFrom = water;
                swimming = true;
                aim(water, alternate, tick);
                return;
            }
        }
        BlockPos bank = findBank(water, tick, heading, probe);
        changedStance = false;
        if (bank != null) {
            aim(water, bank, tick);
            return;
        }
        BlockPos channel = null, wall = null;
        double best = Double.NEGATIVE_INFINITY, bestWall = Double.NEGATIVE_INFINITY;
        for (Direction dir : Direction.Type.HORIZONTAL) {
            BlockPos p = water.offset(dir);
            double score = projection(dir, heading);
            // Aim along a witnessed lane, not at each cell under the swimmer.
            // Backing out through a visited tile is useful only if it leads
            // to fresh water; a four-cell eddy is not four successful exits.
            for (int distance = 1; distance <= 4; distance++) {
                BlockPos lane = distance == 1 ? p : water.offset(dir, distance);
                if (!breathable(lane, probe) || failed.containsKey(lane)) break;
                if (visited(lane) || tried.contains(lane)) continue;
                double gain = score + distance * .1;
                if (gain > best) {
                    channel = lane;
                    best = gain;
                }
            }
            if (probe.at(p) == Cell.SOLID && probe.at(p.up()) == Cell.SOLID
                    && (probe.at(p.up(2)) == Cell.OPEN || probe.at(p.up(2)) == Cell.SOLID)
                    && !tried.contains(p.up()) && !failed.containsKey(p.up()) && score > bestWall) {
                wall = p.up();
                bestWall = score;
            }
        }
        // Try a channel along the bank first; if boxed in, carve head then feet above the waterline.
        if (wall != null && (repairing || channel == null || best < -0.5 || stepsAlongWall >= 3 || failed.size() >= 2)) {
            carving = true;
            aim(water, wall, tick);
        } else if (channel != null) {
            stepsAlongWall++;
            if (repairing) tried.add(channel);
            swimFrom = water;
            swimming = true;
            aim(water, channel, tick);
        }
    }

    Step tick(Vec3d pos, boolean wet, boolean grounded, int tick, double bearing, Probe probe) {
        BlockPos feet = BlockPos.ofFloored(pos);
        if (!active()) {
            if (!wet) return null;
            arrived = false;
            resetEffort(pos);
            plannedBank = null;
            glanceUntil = 0;
            entry = feet;
            entryTick = tick;
            heading = bearing;
            swimFrom = null;
            visits = stepsAlongWall = 0;
        }
        if (wet) {
            dryTicks = 0;
            arrived = false;
            if (swimming && (lastWater.getX() != feet.getX() || lastWater.getZ() != feet.getZ())) {
                channelTrail[visits++ % channelTrail.length] = lastWater;
            }
            lastWater = surface(feet, probe);
            watch(pos, tick);
        }
        if (!wet && grounded) {
            dryTicks++;
            if (plannedBank != null && horizontal(feet, plannedBank) <= 1.5
                    && Math.abs(feet.getY() - plannedBank.getY()) <= 1 && dry(feet, probe)) arrived = true;
            // Slabs, snow and leaves may not classify as a full dry tread. Real contact
            // still ends the swim, but cannot authorize a blind step beyond that footing.
            if (dryTicks >= 3 && (horizontal(feet, lastWater) >= 3 || !dry(feet, probe)) || dryTicks >= 24) {
                inlandUntil = tick + 100;
                lastWater = target = null;
                resetEffort(null);
                carving = swimming = false;
                return null;
            }
            if (target == null || target.getX() == feet.getX() && target.getZ() == feet.getZ()
                    || !dry(target, probe) || horizontal(target, lastWater) <= horizontal(feet, lastWater)) {
                carving = swimming = false;
                BlockPos next = inland(feet, tick, probe);
                if (next == null) {
                    target = null;
                    return new Step(null, false, null);
                }
                aim(feet, next, tick);
            }
        } else if (!wet) {
            dryTicks = 0;
        }
        if (target != null) {
            double distance = Math.hypot(pos.x - target.getX() - 0.5, pos.z - target.getZ() - 0.5);
            if (distance + 0.25 < bestDistance) {
                bestDistance = distance;
                progressTick = tick;
            }
            if (swimming && clearedSeam(pos, swimFrom, target)) {
                if (!wet) channelTrail[visits++ % channelTrail.length] = lastWater;
                swimming = false;
                changedStance = true;
                target = null;
            } else if (tick - progressTick >= (carving ? 110 : 24)
                    || swimming && !breathable(target, probe)
                    || !swimming && !carving && !dry(target, probe) || distance > 7) {
                reject(tick);
            }
        }
        // Reconsider fresh evidence before an ordinary takeoff. Keep the
        // old bank eligible in case the alternative closes. Never redirect
        // a committed crossing, airborne jump or productive cut here.
        if (wet && plannedBank == null && target != null && !swimming && !carving
                && probe.risk(target) > 0 && breathable(lastWater, probe)) {
            var alternate = findBank(lastWater, tick, heading, probe);
            if (alternate != null && probe.risk(alternate) + 4 < probe.risk(target)) {
                aim(lastWater, alternate, tick);
            }
        }
        if (target == null && wet) seek(lastWater, tick, probe);
        if (target == null) return new Step(null, wet || !grounded, null);
        if (carving) {
            Cell head = probe.at(target.up()), foot = probe.at(target);
            if (probe.at(target.down()) != Cell.SOLID || head != Cell.SOLID && head != Cell.OPEN
                    || foot != Cell.SOLID && foot != Cell.OPEN) {
                reject(tick);
                return new Step(null, true, null);
            }
            if (head == Cell.SOLID) return new Step(target, true, target.up());
            if (foot == Cell.SOLID) return new Step(target, true, target);
            carving = false;
        }
        if (wet && !overheadClear(pos, lastWater, probe)) {
            if (swimming && probe.at(lastWater.up()) == Cell.OPEN) return new Step(target, false, null);
            if (target.getY() > lastWater.getY() && breathable(lastWater, probe))
                return new Step(lastWater, false, null);
        }
        return new Step(target, wet || !grounded || target.getY() > feet.getY(), null);
    }
}
