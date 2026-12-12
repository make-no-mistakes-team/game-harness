package io.gameharness.survival;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A water jump loses fluid contact well before touchdown. Own the whole crossing of the lip. */
final class ShoreExit {
    enum Cell { OPEN, WATER, SOLID, BLOCKED }
    interface Probe { Cell at(BlockPos p); }
    record Step(BlockPos target, boolean jump, BlockPos cut) {}

    private final Map<BlockPos, Integer> failed = new HashMap<>();
    private BlockPos lastWater;
    private BlockPos entry;
    private int entryTick;
    private int glanceUntil, nextGlance;
    private int scanRow;
    private double glanceBearing;
    private Vec3d runout;
    private BlockPos target;
    private BlockPos swimFrom;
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

    boolean active() { return lastWater != null; }
    boolean inChannel() { return swimming; }
    double heading() { return heading; }
    boolean arrived() { return arrived; }
    BlockPos recentWater(int tick) { return tick - entryTick < 200 ? entry : null; }

    boolean surveying(int tick) { return tick < glanceUntil; }
    double surveyBearing() { return glanceBearing; }

    /** A few surface samples justify looking at the far lip, never walking into the gap. */
    Vec3d survey(BlockPos feet, double bearing, int tick, Probe probe) {
        if (surveying(tick)) return runout;
        if (tick < nextGlance) return null;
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
        glanceUntil = tick + 10;
        nextGlance = tick + 100;
        glanceBearing = bearing;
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
        double dx = Math.cos(bearing), dz = Math.sin(bearing);
        boolean alongX = Math.abs(dx) >= Math.abs(dz);
        double stride = 1 / Math.max(Math.abs(dx), Math.abs(dz));
        int width = Math.min(Math.abs(dx), Math.abs(dz)) * stride > 0.25 ? 2 : 1;
        for (int row = start; row < start + 3 && row <= 27; row++) {
            double distance = row * stride;
            BlockPos center = BlockPos.ofFloored(pos.x + dx * distance, level, pos.z + dz * distance);
            for (int side = -width; side <= width; side++) {
                BlockPos p = alongX ? center.add(0, 0, side) : center.add(side, 0, 0);
                if (sight.getObserved(p) == null) {
                    // A ray to the water surface can hit the front lip instead of
                    // the next dry tread. Look at the top of that tread as well.
                    Vec3d base = Vec3d.ofBottomCenter(p);
                    sight.inspectChannelPoint(base.add(0, 0.88, 0));
                    if (sight.getObserved(p) == null) sight.inspectChannelPoint(base.add(0, 0.99, 0));
                }
                for (int dy = 1; dy <= 2; dy++) {
                    BlockPos air = p.up(dy);
                    if (sight.getObserved(air) == null) sight.inspectChannelPoint(Vec3d.ofCenter(air));
                }
                if (Perception.isSolidSupport(sight.getObserved(p.up())) && sight.getObserved(p.up(3)) == null) {
                    sight.inspectChannelPoint(Vec3d.ofCenter(p.up(3)));
                }
            }
        }
    }

    /** A planned crossing hands off the lip and runout, never a new search for the nearest shore. */
    void land(BlockPos bank, double bearing, int tick) {
        plannedBank = bank;
        entry = null;
        crossingHeading = bearing;
        arrived = false;
        glanceUntil = 0;
        heading = bearing;
        lastWater = bank;
        dryTicks = stepsAlongWall = 0;
        swimming = carving = false;
        aim(bank, bank, tick);
    }

    boolean avoidsReturn(int tick, double candidate) {
        return tick < inlandUntil && Math.cos(candidate - (arrived ? crossingHeading : heading)) < -0.25;
    }

    void reject(int tick) {
        if (target != null) failed.put(target, tick + 140);
        target = null;
        carving = swimming = false;
    }

    private static double projection(Direction dir, double heading) {
        return dir.getOffsetX() * Math.cos(heading) + dir.getOffsetZ() * Math.sin(heading);
    }

    static boolean dry(BlockPos feet, Probe probe) {
        return probe.at(feet.down()) == Cell.SOLID && probe.at(feet) == Cell.OPEN && probe.at(feet.up()) == Cell.OPEN;
    }

    private static BlockPos tread(BlockPos from, Direction dir, Probe probe) {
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
                if (probe.at(next) == Cell.WATER && probe.at(next.up()) == Cell.OPEN) continue;
                if (probe.at(next) == Cell.SOLID) {
                    if (probe.at(next.offset(dir.getOpposite()).up(2)) != Cell.OPEN) break;
                    next = next.up();
                }
                if (dry(next, probe) && failed.getOrDefault(next, 0) <= tick) {
                    double score = projection(dir, bearing) * 2 - d;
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
            BlockPos next = tread(feet, dir, probe);
            if (next == null || failed.getOrDefault(next, 0) > tick) continue;
            double gain = horizontal(next, lastWater) - horizontal(feet, lastWater);
            if (gain < 0) continue;
            double s = projection(dir, heading) + gain;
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
        if (!swimming && horizontal(feet, goal) > 0) {
            heading = Math.atan2(goal.getZ() - feet.getZ(), goal.getX() - feet.getX());
        }
        progressTick = tick;
        bestDistance = Double.POSITIVE_INFINITY;
    }

    private void seek(BlockPos water, int tick, Probe probe) {
        failed.values().removeIf(until -> until <= tick);
        BlockPos bank = findBank(water, tick, heading, probe);
        if (bank != null) {
            aim(water, bank, tick);
            return;
        }
        BlockPos channel = null, wall = null;
        double best = Double.NEGATIVE_INFINITY, bestWall = Double.NEGATIVE_INFINITY;
        for (Direction dir : Direction.Type.HORIZONTAL) {
            BlockPos p = water.offset(dir);
            double score = projection(dir, heading) - (p.equals(swimFrom) ? 3 : 0);
            if (probe.at(p) == Cell.WATER && probe.at(p.up()) == Cell.OPEN
                    && !failed.containsKey(p) && score > best) {
                channel = p;
                best = score;
            }
            if (probe.at(p) == Cell.SOLID && probe.at(p.up()) == Cell.SOLID
                    && (probe.at(p.up(2)) == Cell.OPEN || probe.at(p.up(2)) == Cell.SOLID)
                    && !failed.containsKey(p.up()) && score > bestWall) {
                wall = p.up();
                bestWall = score;
            }
        }
        // Try a channel along the bank first; if boxed in, carve head then feet above the waterline.
        if (wall != null && (channel == null || best < -0.5 || stepsAlongWall >= 3 || failed.size() >= 2)) {
            carving = true;
            aim(water, wall, tick);
        } else if (channel != null) {
            stepsAlongWall = wall == null ? 0 : stepsAlongWall + 1;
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
            plannedBank = null;
            glanceUntil = 0;
            entry = feet;
            entryTick = tick;
            heading = bearing;
            swimFrom = null;
            stepsAlongWall = 0;
        }
        if (wet) {
            dryTicks = 0;
            arrived = false;
            lastWater = surface(feet, probe);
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
            if (swimming && wet && horizontal(target, feet) == 0) {
                swimming = false;
                target = null;
            } else if (tick - progressTick >= (carving ? 110 : 24)
                    || !swimming && !carving && !dry(target, probe) || distance > 7) {
                reject(tick);
            }
        }
        if (target == null && wet) seek(lastWater, tick, probe);
        if (target == null) return new Step(null, wet || !grounded, null);
        if (carving) {
            if (probe.at(target.up()) == Cell.SOLID) return new Step(target, true, target.up());
            if (probe.at(target) == Cell.SOLID) return new Step(target, true, target);
            carving = false;
        }
        return new Step(target, wet || !grounded || target.getY() > feet.getY(), null);
    }
}
