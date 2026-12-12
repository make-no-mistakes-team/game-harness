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

    boolean active() { return lastWater != null; }
    boolean inChannel() { return swimming; }
    double heading() { return heading; }
    boolean avoidsReturn(int tick, double candidate) {
        return tick < inlandUntil && Math.cos(candidate - heading) < -0.25;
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
            heading = bearing;
            swimFrom = null;
            stepsAlongWall = 0;
        }
        if (wet) {
            dryTicks = 0;
            lastWater = feet;
            for (int i = 0; i < 2 && probe.at(lastWater.up()) == Cell.WATER; i++) lastWater = lastWater.up();
        }
        if (!wet && grounded) {
            dryTicks++;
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
