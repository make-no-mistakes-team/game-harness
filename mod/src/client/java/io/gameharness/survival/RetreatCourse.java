package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** An escape survives a lost sight line, not a lost floor. Only live contact renews the lease. */
final class RetreatCourse {
    private int until = -1;
    private double dx, dz;
    private int checkpoint = -1;
    private double startX, startZ;
    private int failedBearings;
    private int failedAt;
    private ShoreExit shore;
    private int shoreTick;
    private int lostFloorTicks;
    private double originX, originZ;
    private double netX, netZ;
    private int started;
    private float gazeYaw;
    private double pendingX, pendingZ;
    private int pendingSince;
    private Vec3d guardSource;
    private int guardUntil;
    private boolean displaced;
    private int handoffUntil = -1;
    private Vec3d tridentSource;
    private int lastThrow = -100;
    private int lastPressure = -100;
    private int lastPursuit = -120;
    private Vec3d pursuedAt;
    private double landingX, landingY, landingZ;
    private int landingTick = -100;

    void expectLanding(Vec3d pos, CombatPlanner.Approach step, int tick) {
        landingX = Math.floor(pos.x + step.dx()) + .5;
        landingZ = Math.floor(pos.z + step.dz()) + .5;
        landingY = pos.y;
        landingTick = tick;
    }

    /** Ground decisions don't transfer to the player's airborne block Y. Steer
     * only to the witnessed tread, braking before momentum carries us past it. */
    Vec3d airControl(Vec3d pos, Vec3d velocity, int tick) {
        if (tick - landingTick > 13 || pos.y < landingY - 1.1) return null;
        double x = landingX - pos.x - velocity.x * 3;
        double z = landingZ - pos.z - velocity.z * 3;
        return x * x + z * z < .04 ? null : new Vec3d(x, 0, z);
    }

    /** The throw may be visible for less than the shield's warm-up. Keep its bearing
     * through the next volley, even if a different mob becomes the primary target. */
    void watchTrident(int tick, CombatPlanner.ThreatInfo thrower, Vec3d flight) {
        if (flight != null) {
            tridentSource = flight;
            lastThrow = tick;
        } else if (thrower != null && tick - lastThrow >= 3 && tick - thrower.memoryAgeTicks() > lastThrow) {
            tridentSource = new Vec3d(thrower.x(), thrower.y() + 1.4, thrower.z());
        } else if (tick - lastThrow > CombatPlanner.TRIDENT_GUARD_TICKS) {
            tridentSource = null;
        }
    }

    Vec3d tridentSource() { return tridentSource; }

    boolean betweenThrows(int tick) {
        return tick - lastThrow >= 3 && tick - lastThrow <= 16;
    }

    /** Vanilla tests the horizontal front half-plane. Aim between the outside
     * threats, not back and forth at each new nearest crossbow. If the spread
     * is too wide to cover, keep the flight (or primary) in front. */
    static Vec3d shieldAim(Vec3d pos, CombatPlanner.ThreatInfo primary,
                           List<CombatPlanner.ThreatInfo> threats, Vec3d flight) {
        Vec3d source = flight != null ? flight : new Vec3d(primary.x(), primary.y() + 1.4, primary.z());
        double dx = source.x - pos.x, dz = source.z - pos.z;
        double left = 0, right = 0;
        for (var t : threats) {
            if (t.occluded() || !t.kind().isRanged() && t.dist() > 3.2) continue;
            double x = t.x() - pos.x, z = t.z() - pos.z;
            double angle = Math.atan2(dx * z - dz * x, dx * x + dz * z);
            left = Math.min(left, angle);
            right = Math.max(right, angle);
        }
        if (right - left > Math.toRadians(150) || right - left < .01) return source;
        double mid = Math.atan2(dz, dx) + (left + right) * .5;
        return new Vec3d(pos.x + 5 * Math.cos(mid), pos.y + 1.4, pos.z + 5 * Math.sin(mid));
    }

    void guardLine(int tick, Vec3d pos, CombatPlanner.ThreatInfo focus,
                   List<CombatPlanner.ThreatInfo> threats, Vec3d flight) {
        // In a pincer there may be no common arc yet. Keep the exposed
        // attacker in front until a real shot, disappearance or closing melee
        // calls for switching, not each time two archers trade places by range.
        if (flight == null && threats.size() > 1 && focus.kind().isRanged() && guardSource(tick) != null) {
            double dx = guardSource.x - pos.x, dz = guardSource.z - pos.z;
            if (dx * (focus.x() - pos.x) + dz * (focus.z() - pos.z) < 0) {
                for (var t : threats) {
                    if (t.occluded() || !t.kind().isRanged()) continue;
                    double x = t.x() - pos.x, z = t.z() - pos.z;
                    if (dx * x + dz * z > .8 * Math.hypot(dx, dz) * Math.hypot(x, z)) {
                        focus = t;
                        break;
                    }
                }
            }
        }
        guard(tick, shieldAim(pos, focus, threats, flight));
    }

    void guard(int tick, Vec3d source) {
        guardSource = source;
        guardUntil = tick + 12;
        gazeYaw = Float.NaN;
        pendingX = pendingZ = 0;
    }

    Vec3d guardSource(int tick) { return tick < guardUntil ? guardSource : null; }

    /** Lowering the shield between shots needn't turn our back on the next one. */
    boolean watchingLine(int tick) {
        return guardSource != null && tick < guardUntil + 20;
    }

    boolean sustained(int tick, int ticks) { return steering() && tick - started >= ticks; }

    /** A dogleg or a single clear tread changes the keys immediately, not the
     * camera. Turn for a runway only once it survives several steps of motion. */
    float travelYaw(int tick, float yaw, boolean runway) {
        if (Float.isNaN(gazeYaw)) gazeYaw = yaw;
        if (!runway || pendingX * dx + pendingZ * dz < 0.9) {
            pendingX = runway ? dx : 0;
            pendingZ = runway ? dz : 0;
            pendingSince = tick;
        } else if (tick - pendingSince >= 5) {
            double angle = Math.toRadians(gazeYaw);
            if (-Math.sin(angle) * dx + Math.cos(angle) * dz < 0.95) {
                gazeYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            }
        }
        return gazeYaw;
    }

    void release(int tick) {
        guardSource = null;
        if (checkpoint < 0) return;
        // Even a short retreat around a corner must not send the next task
        // straight back to the threat. A turn at the wall isn't net travel.
        double distance = Math.hypot(netX, netZ);
        handoffUntil = distance >= 1.5 ? tick + 100 : -1;
        if (handoffUntil >= 0) {
            dx = netX / distance;
            dz = netZ / distance;
        }
        checkpoint = until = -1;
        displaced = false;
        failedBearings = lostFloorTicks = 0;
    }

    void counter(int tick) {
        release(tick);
        handoffUntil = -1;
        shore = null;
    }

    boolean seekingBank() { return shore != null; }

    Vec3d consumeHeading(int tick) {
        if (tick > handoffUntil) return null;
        handoffUntil = -1;
        return new Vec3d(dx, 0, dz);
    }

    boolean displaced() { return displaced; }

    /** A runner needs actual separation and sustained quiet before slowing for food. */
    boolean canRecover(int tick) {
        return displaced && tick >= until - 45;
    }

    /** A placement, shield hold or dodge can own the tick without calling follow().
     * Keep the last actual danger independent of the current steering course. */
    void watchPressure(int tick, Vec3d pos, List<CombatPlanner.ThreatInfo> contacts, boolean flightOrHit) {
        if (flightOrHit) lastPressure = tick;
        for (var threat : contacts) {
            if (threat.occluded()) continue;
            lastPressure = tick;
            if (!threat.kind().isRanged()) {
                lastPursuit = tick;
                pursuedAt = pos;
            }
        }
    }

    /** A fresh stop needs room for a whole gesture. Losing a pursuer behind the
     * camera for a few steps isn't enough. Count net travel from our last exposed
     * stance, without tracking an unseen mob or extending the wait on memory. */
    boolean quietForBite(int tick) { return tick - lastPressure >= 24; }

    boolean canStopForWork(int tick, Vec3d pos) {
        if (!quietForBite(tick)) return false;
        int elapsed = tick - lastPursuit;
        if (pursuedAt == null || elapsed >= 120) return true;
        // Account for ordinary melee closing speed while running and during a
        // roughly two-second recipe or swap followed by a bite.
        return Math.hypot(pos.x - pursuedAt.x, pos.z - pursuedAt.z) >= (elapsed + 40) * .14;
    }

    boolean handingOff(int tick) { return tick <= handoffUntil; }

    void reset() {
        lastPressure = -100;
        lastPursuit = -120;
        pursuedAt = null;
        landingTick = -100;
        guardSource = null;
        tridentSource = null;
        lastThrow = -100;
        handoffUntil = -1;
        displaced = false;
        until = checkpoint = -1;
        lostFloorTicks = 0;
        dx = dz = 0;
        failedBearings = 0;
        shore = null;
    }

    boolean active(int tick, double nearest) {
        if (failedBearings != 0 && tick - failedAt >= 50) failedBearings = 0;
        if (displaced && nearest == Double.POSITIVE_INFINITY && tick >= until - 35) return false;
        return SurvivalReflexes.shouldHoldFleeHysteresis(tick, until, nearest);
    }

    double dirX() { return dx; }
    double dirZ() { return dz; }
    boolean backtracks(double x, double z) {
        return netX * x + netZ * z < -Math.max(1.5, 0.6 * Math.hypot(netX, netZ));
    }

    boolean steering() { return checkpoint >= 0; }

    boolean blocked(double x, double z) {
        return failedBearings != 0 && (failedBearings & (1 << (sector(x, z) & 15))) != 0;
    }

    private static int sector(double x, double z) {
        return (int) Math.round(Math.atan2(z, x) * 8 / Math.PI);
    }

    boolean inspectFloor() {
        return checkpoint >= 0 && failedBearings == 0 && ++lostFloorTicks <= 6;
    }

    /** Deliberate item use isn't a failed movement attempt or new hostile contact. */
    void pause(int tick) {
        if (checkpoint >= 0) checkpoint = tick;
    }

    /** A dry escape probe rejects every water tread. Keep moving along a witnessed
     * channel instead, including the airborne ticks between the water and the lip. */
    ShoreExit.Step bankStep(Vec3d pos, boolean wet, boolean grounded, int tick,
                            List<CombatPlanner.ThreatInfo> threats, ShoreExit.Probe terrain) {
        if (shore != null && tick - shoreTick > 12) shore = null;
        if (shore == null) {
            if (!wet) return null;
            shore = new ShoreExit();
        }
        shoreTick = tick;
        var danger = CombatPlanner.pickPrimaryThreat(threats);
        double bearing = tridentSource != null ? Math.atan2(pos.z - tridentSource.z, pos.x - tridentSource.x)
            : danger == null ? Math.atan2(dz, dx) : Math.atan2(pos.z - danger.z(), pos.x - danger.x());
        ShoreExit.Probe safe = p -> {
            // A flight only establishes a bearing. Reject routes back into
            // the volley without assuming the projectile owner's position.
            if (tridentSource != null) {
                double sx = tridentSource.x - pos.x, sz = tridentSource.z - pos.z;
                if ((p.getX() + .5 - pos.x) * sx + (p.getZ() + .5 - pos.z) * sz > .75 * Math.hypot(sx, sz))
                    return ShoreExit.Cell.BLOCKED;
            }
            for (var t : threats) {
                double range = Math.hypot(p.getX() + 0.5 - t.x(), p.getZ() + 0.5 - t.z());
                if (range < (t.kind() == CombatPlanner.ThreatKind.CREEPER ? 5 : 3.5)
                        && range + 0.5 < Math.hypot(pos.x - t.x(), pos.z - t.z())) return ShoreExit.Cell.BLOCKED;
            }
            return terrain.at(p);
        };
        var step = shore.tick(pos, wet, grounded, tick, bearing, safe);
        if (step == null) {
            shore = null;
            return null;
        }
        if (step.target() == null) return step;
        // Never start carving under fire. A channel can change even when its
        // destination remains dry; recheck the shoulders before committing.
        if (step.cut() != null || wet && !ShoreExit.clearLane(pos, Vec3d.ofBottomCenter(step.target()),
                ShoreExit.surface(BlockPos.ofFloored(pos), terrain).getY(), 0.3, false, safe)) {
            shore.reject(tick);
            return new ShoreExit.Step(null, wet, null);
        }
        return step;
    }

    void follow(CombatPlanner.EscapeAssessment route, int tick, double x, double z, boolean contact) {
        if (checkpoint < 0) {
            started = tick;
            gazeYaw = Float.NaN;
            pendingX = pendingZ = 0;
            originX = x;
            originZ = z;
            handoffUntil = -1;
        }
        netX = x - originX;
        netZ = z - originZ;
        if (!displaced && Math.hypot(netX, netZ) >= 5) displaced = true;
        lostFloorTicks = 0;
        if (contact || until < 0) until = tick + 90;
        // Credit progress along the attempted course, never an arrow knocking
        // us back a block or two, or a shuffle across the same corner.
        // Shield walking covers only about 0.04 blocks/tick.
        boolean guarding = tridentSource != null || guardSource(tick) != null;
        if (checkpoint < 0 || (x - startX) * dx + (z - startZ) * dz >= (guarding ? 0.8 : 1.3)) {
            checkpoint = tick;
            startX = x;
            startZ = z;
            failedBearings = 0;
        } else if (tick - checkpoint >= (guarding ? 26 : 10)) {
            checkpoint = tick;
            startX = x;
            startZ = z;
            if (failedBearings == 0) failedAt = tick;
            // Exclude the attempted direction and either neighboring 22.5° sector.
            int bearing = sector(dx, dz);
            for (int i = bearing - 1; i <= bearing + 1; i++) failedBearings |= 1 << (i & 15);
        }
        dx = route.dirX();
        dz = route.dirZ();
    }
}
