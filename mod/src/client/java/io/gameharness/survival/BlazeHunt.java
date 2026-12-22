package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;

import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A physical hunt can spend a lull closing along a corridor. No shot timer
 * is inferred from a pack. Every visible firing lane has to agree. */
final class BlazeHunt {
    enum Action { GUARD, ADVANCE, FLANK, STRIKE, COLLECT }
    record Move(Action action, Approach step) {}

    private int started = -1, progress, lastHot = -100, target = -1;
    private double bestRange;
    private float lowestHealth;
    private int watchStart = -1, watchingAt = -1, lastContact = -100;
    Pathfinder.Plan approach;
    final BlazeAccess access = new BlazeAccess();
    final CombatCourse course = new CombatCourse();
    final CombatPeek peek = new CombatPeek();
    private int siteStart = -1, lastSeen = -100, lastFocus = -1, checks, retries;
    private Vec3d failedAt;
    private Vec3d bearing;
    private int bearingTick, lookUntil = -1;

    /** A defensive turn can outlast the pursuit timer. Retain only the
     * direction to inspect. Never bind a new quarry or renew an approach. */
    void rememberBearing(List<ThreatInfo> hazards, int tick) {
        var seen = hazards.stream().filter(t -> !t.occluded() && t.kind() == ThreatKind.BLAZE && t.firingLine())
            .min(java.util.Comparator.comparingDouble(ThreatInfo::dist)).orElse(null);
        if (seen == null) return;
        bearing = new Vec3d(seen.x(), seen.y() + .9, seen.z());
        bearingTick = tick;
        lookUntil = -1;
    }

    Vec3d lookAfterDefense(Vec3d from, int tick) {
        if (bearing == null || tick - bearingTick > 60 || from.squaredDistanceTo(bearing) > 28 * 28) return null;
        if (lookUntil < 0) lookUntil = tick + 16;
        return tick < lookUntil ? bearing : null;
    }

    /** A spawner is a place to return to, not a grant to follow a hidden
     * entity. Direct hunts may acquire a different visible Blaze after
     * losing their first one. Encounter grants remain entity-specific. */
    void observeSite(int tick, Vec3d pos, HuntPursuit pursuit, List<ThreatInfo> threats) {
        if (siteStart < 0) siteStart = tick;
        if (!atSite(tick)) return;
        ThreatInfo nearest = null, current = null;
        for (var t : threats) {
            if (t.occluded() || t.kind() != ThreatKind.BLAZE || t.dist() > 16) continue;
            if (nearest == null || t.dist() < nearest.dist()) nearest = t;
            if (pursuit.tracking() && pursuit.accepts(t.entityId(), tick)) current = t;
        }
        if (exhausted(tick) && failedAt == null) failedAt = pos;
        if (nearest == null) return;
        if (current == null && tick - lastSeen >= 6 || current != null && nearest.dist() < 3 && current.dist() > 5)
            pursuit.forgetQuarry();
        var seen = pursuit.tracking() ? current : nearest;
        if (seen == null) return;
        if (failedAt != null && retries < 2 && (failedAt.squaredDistanceTo(pos) >= 4
                || seen.entityId() != lastFocus || tick - lastSeen > 40)) {
            started = target = -1;
            failedAt = null;
            retries++;
        }
        lastFocus = seen.entityId();
        lastSeen = tick;
    }

    boolean atSite(int tick) { return siteStart >= 0 && tick - siteStart < 820; }

    /** Count only foreground inspections. Defensive ticks are neither
     * evidence of an empty site nor an unlimited extension of the hunt. */
    boolean inspect(int tick) {
        if (!atSite(tick) || checks >= 48) return false;
        watchingAt = tick;
        checks++;
        return true;
    }

    boolean watching(int tick) { return tick == watchingAt; }

    void defeated(int tick) {
        course.reset();
        bearing = null;
        progress = tick;
        target = -1;
    }

    void collected() {
        course.reset();
        bearing = null;
        started = watchStart = target = siteStart = -1;
        failedAt = null;
        checks = retries = 0;
        approach = null;
    }

    /** Give a quiet, observed spawner a bounded watch. Losing sight or
     * returning from a retreat does not restart the waiting budget. */
    boolean watch(int tick) {
        if (watchStart < 0) watchStart = tick;
        if (tick - watchStart >= 820) return false;
        watchingAt = tick;
        if (tick - lastContact > 40 && !exhausted(tick)) started = target = -1;
        return true;
    }

    static boolean knownSite(Perception sight, BlockPos feet, BlockPos at) {
        if (at == null || feet.getSquaredDistance(at) > BlazeAccess.RANGE * BlazeAccess.RANGE) return false;
        var block = sight.getObserved(at);
        return block != null && block.isOf(Blocks.SPAWNER);
    }

    static boolean site(Perception sight, BlockPos feet, BlockPos at) {
        return knownSite(sight, feet, at) && Encounter.exit(sight, feet, at);
    }

    static boolean lookout(Perception sight, BlockPos feet, BlockPos at) {
        if (feet.getSquaredDistance(at) > 10 || Math.abs(feet.getY() - at.getY()) > 1
                || !Encounter.exit(sight, feet, at)) return false;
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.6, 0);
        var ray = Vec3d.ofCenter(at).subtract(eye);
        int n = (int) Math.ceil(ray.length() * 3);
        for (int i = 1; i < n; i++) {
            var p = BlockPos.ofFloored(eye.add(ray.multiply((double) i / n)));
            if (!p.equals(at) && !Pathfinder.dry(sight.getObserved(p))) return false;
        }
        return true;
    }

    static Pathfinder.Plan walk(Pathfinder paths, Perception sight, BlockPos feet, BlockPos at) {
        return BlazeAccess.walk(paths, sight, feet, at, false);
    }

    boolean pursuing(int tick) { return started >= 0 && !exhausted(tick); }

    boolean exhausted(int tick) {
        return siteStart >= 0 && !atSite(tick) || started >= 0 && (tick - started >= 260 || tick - progress >= 75);
    }

    private boolean progress(int tick, int id, double reach, float health) {
        if (exhausted(tick)) return false;
        if (started < 0) started = progress = tick;
        if (target != id) {
            target = id;
            bestRange = reach;
            lowestHealth = health;
        } else if (reach < bestRange - .55 || health < lowestHealth - .1f) {
            progress = tick;
            bestRange = reach;
            lowestHealth = Math.min(lowestHealth, health);
        }
        return true;
    }

    static boolean equipped(CombatStance stance, float health, int food, double weapon, boolean shield) {
        return stance != CombatStance.FLEE && stance != CombatStance.SHELTER
            && health >= 14 && food > 6 && weapon >= 6.5 && shield;
    }

    /** A witnessed drop takes precedence. The caller must renew the sighting
     * and permission on every tick, including the tick of the actual swing. */
    Move choose(int tick, Vec3d pos, float yaw, ThreatInfo quarry, float health, double reach,
                Vec3d drop, List<ThreatInfo> hazards, boolean flight, boolean blocking,
                CellProbe probe, Predicate<BlockPos> safe, Predicate<BlockPos> wall) {
        if (drop == null && (quarry == null || quarry.occluded()
                || quarry.kind() != ThreatKind.BLAZE || !quarry.firingLine())) return null;
        var feet = RangedCover.groundedFeet(pos, probe);
        if (pos.y - feet.getY() >= .75 || !safe.test(feet)) return null;
        Vec3d goal = drop != null ? drop : new Vec3d(quarry.x(), quarry.y(), quarry.z());
        if (drop != null && (pos.distanceTo(drop) > 7 || !safe.test(BlockPos.ofFloored(drop)))) return null;
        int attackers = 0;
        boolean hot = false, focus = false;
        for (var t : hazards) {
            if (t.occluded()) {
                if (t.memoryAgeTicks() <= 16 && (t.rangedDrawing() || t.dist() < 5)
                        && !ShieldRetreat.screened(pos, t, wall)) return null;
                continue;
            }
            if (t.kind() != ThreatKind.BLAZE) {
                if (t.firingLine() || t.dist() < 10 || t.blastRisk()) return null;
                continue;
            }
            if (!t.firingLine()) continue;
            if (++attackers > 3) return null;
            boolean selected = drop == null && t.entityId() == quarry.entityId();
            if (selected) focus = true;
            if (!selected && t.dist() < 3.8) return null;
            // A Blaze can stay lit in point-blank melee. An actual flight
            // still takes priority over an otherwise ready swing.
            if (t.rangedDrawing() && (!selected || t.dist() >= 2)) hot = true;
        }
        if (attackers == 0 || drop == null && !focus) return null;
        boolean wide = !commonArc(pos, hazards);
        if (wide && (drop != null || quarry.dist() > 16 || !CombatCourse.facesPack(pos, yaw, hazards))) return null;
        boolean distant = drop == null && (quarry.dist() > 16 || Math.abs(goal.y - pos.y) > 2.75
            && Math.hypot(goal.x - pos.x, goal.z - pos.z) > 6);
        if (distant && attackers != 1) return null;
        lastContact = tick;
        approach = null;
        if (hot || flight) lastHot = tick;
        if (!progress(tick, drop == null ? quarry.entityId() : -2,
                drop == null ? reach : pos.distanceTo(drop), health)) return null;
        boolean lull = course.lull(tick, hot || flight);
        boolean guard = flight || hot || tick - lastHot <= 16 || wide && (reach > 2.92 || !lull);
        if (flight || guard && !blocking) return new Move(Action.GUARD, null);
        if (drop == null && reach <= 2.92) return new Move(guard ? Action.GUARD : Action.STRIKE, null);
        if (drop != null && pos.distanceTo(drop) <= .65) return new Move(Action.GUARD, null);
        if (distant) {
            var step = shelf(pos, yaw, quarry, probe, at -> safe.test(at) && !course.avoids(at, tick));
            if (step == null) step = course.detour(tick, pos, yaw, quarry, probe, safe);
            if (step != null) return new Move(guard ? Action.FLANK : Action.ADVANCE, step);
            return guard ? new Move(Action.GUARD, null) : null;
        }
        if (goal.y - pos.y > 2.75 || pos.y - goal.y > 4) return null;
        // Never spend a lull by closing on two melee threats together. A
        // side tread behind a jamb can remove a second line from view.
        Approach best = null;
        double score = Double.NEGATIVE_INFINITY;
        boolean flank = false;
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(yaw + 45 * i);
            double dx = -Math.sin(angle), dz = Math.cos(angle);
            Vec3d end = pos.add(dx, 0, dz);
            BlockPos to = BlockPos.ofFloored(end).withY(feet.getY());
            if (feet.equals(to) || (wide ? !CombatCourse.facesPack(end, yaw, hazards) : !commonArc(end, hazards))) continue;
            int y = dryStep(probe, feet.getX(), feet.getY(), feet.getZ(), to.getX(), to.getZ());
            if (y == feet.getY() - 1 && goal.y < pos.y - .5) {
                // Step down only to a witnessed landing with braking room
                // and enough clearance for the same step back up.
                var beyond = BlockPos.ofFloored(end.add(dx, 0, dz)).withY(y);
                to = to.down();
                if (beyond.equals(to) || !safe.test(beyond)
                        || dryStep(probe, to.getX(), y, to.getZ(), beyond.getX(), beyond.getZ()) != y
                        || dryStep(probe, to.getX(), y, to.getZ(), feet.getX(), feet.getZ()) != y + 1
                        || !safeLaunch(probe, to.getX(), y, to.getZ(), feet.getX(), feet.getZ(),
                            2 * feet.getX() - to.getX(), 2 * feet.getZ() - to.getZ())) continue;
                end = end.add(0, -1, 0);
            } else if (y == feet.getY() + 1) {
                // A fence, a tall ledge and a single traversable step are
                // different. Require room to brake, reverse and clear the head.
                to = to.up();
                var beyond = BlockPos.ofFloored(end.add(dx, 0, dz)).withY(y);
                if (beyond.equals(to) || !safe.test(beyond) || goal.y < pos.y - .5
                        || dryStep(probe, to.getX(), y, to.getZ(), beyond.getX(), beyond.getZ()) != y
                        || dryStep(probe, to.getX(), y, to.getZ(), feet.getX(), feet.getZ()) != y - 1
                        || !safeLaunch(probe, feet.getX(), feet.getY(), feet.getZ(), to.getX(), to.getZ(),
                            beyond.getX(), beyond.getZ())) continue;
                end = end.add(0, 1, 0);
            } else if (y != feet.getY()) continue;
            if (!safe.test(to) || course.avoids(to, tick)) continue;
            if (wide && y != feet.getY()) continue;
            if (y == feet.getY() && !CombatCourse.clearStride(pos, y, dx, dz, probe)) continue;
            double gain = pos.distanceTo(goal) - end.distanceTo(goal);
            boolean screened = false, exposed = false;
            for (var t : hazards) {
                if (t.occluded() || t.kind() != ThreatKind.BLAZE || !t.firingLine()
                        || drop == null && t.entityId() == quarry.entityId()) continue;
                if (ShieldRetreat.screened(end, t, wall)) screened = true;
                else if (Math.hypot(end.x - t.x(), end.z - t.z()) < 4) exposed = true;
            }
            if (exposed || gain < (screened ? -.15 : .35)) continue;
            double quality = gain + (screened ? 1.25 : 0);
            if (quality > score) {
                score = quality;
                best = new Approach(dx, dz, y > feet.getY(), false);
                flank = screened;
            }
        }
        if (best == null && attackers == 1 && drop == null)
            best = course.detour(tick, pos, yaw, quarry, probe, safe);
        if (best == null) return guard ? new Move(Action.GUARD, null) : null;
        return new Move(drop != null ? Action.COLLECT : guard || flank ? Action.FLANK : Action.ADVANCE, best);
    }

    /** A flying shooter may be above a succession of shelves. Check the
     * next two treads and a return instead of guessing the final floor.
     * A short horizontal gap still requires an actual fighting stance. */
    static Approach shelf(Vec3d pos, float yaw, ThreatInfo shooter, CellProbe probe, Predicate<BlockPos> safe) {
        double x = shooter.x() - pos.x, z = shooter.z() - pos.z;
        double range = Math.hypot(x, z);
        if (shooter.kind() != ThreatKind.BLAZE || shooter.occluded() || !shooter.firingLine()
                || range <= 6 || Math.abs(shooter.y() - pos.y) > Math.min(7, range * .65)) return null;
        var feet = RangedCover.groundedFeet(pos, probe);
        int y = feet.getY();
        if (!safe.test(feet) || !RangedCover.clearBody(probe, pos, y)) return null;
        Approach best = null;
        double score = .4;
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(yaw + 45 * i);
            double dx = -Math.sin(angle), dz = Math.cos(angle);
            double gain = (dx * x + dz * z) / range;
            if (gain < .4) continue;
            var next = BlockPos.ofFloored(pos.add(dx, 0, dz)).withY(y);
            var end = BlockPos.ofFloored(pos.add(2 * dx, 0, 2 * dz)).withY(y);
            if (feet.equals(next) || next.equals(end)) continue;
            int height = dryStep(probe, feet.getX(), y, feet.getZ(), next.getX(), next.getZ());
            if (height == Integer.MIN_VALUE || (height - y) * (shooter.y() - y) < 0
                    || !safe.test(next.withY(height))
                    || dryStep(probe, next.getX(), height, next.getZ(), feet.getX(), feet.getZ()) != y) continue;
            int beyond = dryStep(probe, next.getX(), height, next.getZ(), end.getX(), end.getZ());
            if (height == y && !CombatCourse.clearStride(pos, y, dx, dz, probe)) continue;
            if (beyond == Integer.MIN_VALUE || !safe.test(end.withY(beyond))
                    || beyond < height || height != y && beyond != height
                    || height < y && !safeLaunch(probe, next.getX(), height, next.getZ(), feet.getX(), feet.getZ(),
                        2 * feet.getX() - next.getX(), 2 * feet.getZ() - next.getZ())) continue;
            double quality = gain + (height == y ? 0 : .25);
            if (quality > score) {
                // Two supported level cells are walking room. Crouching
                // under an active shield here costs most of a volley.
                best = new Approach(dx, dz, height > y, height == y && beyond == y);
                score = quality;
            }
        }
        return best;
    }

    private static boolean commonArc(Vec3d pos, List<ThreatInfo> hazards) {
        for (var first : hazards) {
            if (first.occluded() || !first.firingLine()) continue;
            double dx = first.x() - pos.x, dz = first.z() - pos.z;
            for (var other : hazards) {
                if (other == first || other.occluded() || !other.firingLine()) continue;
                double x = other.x() - pos.x, z = other.z() - pos.z;
                if (dx * x + dz * z < .5 * Math.hypot(dx, dz) * Math.hypot(x, z)) return false;
            }
        }
        return true;
    }
}
