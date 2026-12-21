package io.gameharness.survival;

import java.util.ArrayDeque;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Choose a ground position from observed terrain and recent sightings while a target is out of sight. */
final class ArenaSearch {
    enum Focus { DRAGON, CRYSTAL, SURVEY }

    private final MinecraftClient client;
    private final Perception perception;
    private final DragonSight sight;
    private final TowerSurvey towerSurvey = new TowerSurvey();
    private final ArrayDeque<Vec3d> visited = new ArrayDeque<>();
    private Vec3d fountain, destination, origin, lastProgress, failedDirection, towerLead;
    private int chosenAt, advancedAt, nextSearch, blockedUntil;
    private Focus focus;
    private float restYaw;
    private boolean inspecting;
    private String reason = "looking for safe ground";

    ArenaSearch(MinecraftClient client, Perception perception, DragonSight sight) {
        this.client = client;
        this.perception = perception;
        this.sight = sight;
    }

    void observe(int tick) {
        var player = client.player;
        Vec3d pos = player.getPos();
        if (origin == null) origin = pos;
        if (player.isOnGround() && (visited.isEmpty() || horizontal(pos, visited.getLast()) > 4)) {
            visited.addLast(pos);
            if (visited.size() > 72) visited.removeFirst();
        }
        // Keep only witnessed landmarks. A pillar is a reason to check a different
        // angle, never evidence of a crystal on top of it.
        if (tick % 6 != 0) return;
        Vec3d eye = player.getEyePos();
        for (int offset : new int[]{0, -20, 20, -40, 40}) {
            Vec3d ray = Vec3d.fromPolar(0, player.getYaw() + offset);
            if (ray.dotProduct(player.getRotationVec(1)) < .4) continue;
            var hit = cast(eye, eye.add(ray.multiply(sight.range())));
            if (hit.getType() != HitResult.Type.BLOCK) continue;
            BlockPos block = hit.getBlockPos();
            var state = client.world.getBlockState(block);
            if (state.isOf(Blocks.BEDROCK)) fountain = hit.getPos();
        }
    }

    private BlockHitResult cast(Vec3d from, Vec3d to) {
        return client.world.raycast(new RaycastContext(from, to, RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.ANY, client.player));
    }

    String reason() { return reason; }

    /** Hold a useful heading through brief target loss and model updates. */
    Vec3d choose(Focus wanted, int tick) {
        var player = client.player;
        Vec3d here = player.getPos();
        Vec3d crystal = wanted == Focus.CRYSTAL ? sight.recentCrystal() : null;
        Vec3d leadNow = wanted == Focus.CRYSTAL ? crystal != null ? crystal
                : towerSurvey.choose(here, sight.towerLandmarks(), sight.clearedCrystals(), tick) : null;
        if (towerLead != null && (leadNow == null || horizontal(towerLead, leadNow) > 7)
                || towerLead == null && leadNow != null) destination = null;
        towerLead = leadNow;
        if (destination != null && horizontal(here, lastProgress) > .85) {
            advancedAt = tick;
            lastProgress = here;
        }
        boolean stalled = destination != null && tick - advancedAt > 18;
        if (stalled) {
            failedDirection = bearing(here, destination);
            blockedUntil = tick + 65;
        }
        if (!stalled && destination != null && focus == wanted && tick - chosenAt < 84
                && horizontal(here, destination) > 1.7 && !sight.unsafe(destination)) return destination;
        destination = null;
        if (tick < nextSearch) return null;
        focus = wanted;
        nextSearch = tick + 6;
        Vec3d track = wanted == Focus.CRYSTAL ? null : sight.recentDragon();
        Vec3d anchor = fountain != null ? fountain : origin;
        boolean tower = towerLead != null;
        Vec3d lead = tower ? towerLead : track != null ? track : anchor;
        double spacing = tower ? 20 : 8;
        boolean closeIn = horizontal(here, lead) > spacing + 3;
        Vec3d forward = Vec3d.fromPolar(0, player.getYaw());
        Vec3d preferred = closeIn ? bearing(here, lead) : forward;
        double best = Double.NEGATIVE_INFINITY;
        // A visible top face gives a destination. Each stride still needs the motor's footing check.
        for (int angle : new int[]{0, -30, 30, -55, 55, -75, 75}) {
            Vec3d direction = Vec3d.fromPolar(0, player.getYaw() + angle);
            if (tick < blockedUntil && direction.dotProduct(failedDirection) > .72) continue;
            for (double depth : new double[]{-.75, .5, 1.7, 3.2}) {
                Vec3d candidate = floor(here, direction, depth);
                if (candidate == null || horizontal(here, candidate) < 3 || sight.unsafe(candidate)) continue;
                if (closeIn && direction.dotProduct(preferred) < -.1) continue;
                if (!tower && track == null
                        && !keepsContact(here, candidate, anchor, sight.range())) continue;
                double score = score(here, candidate, lead, spacing, visited) + 2 * direction.dotProduct(preferred);
                for (var entity : perception.visibleLiving()) {
                    if (entity instanceof PlayerEntity && entity != player)
                        score -= Math.max(0, 7 - horizontal(candidate, entity.getPos()));
                }
                if (score > best) {
                    best = score;
                    destination = candidate;
                }
            }
        }
        // A wall or a drop can hide every candidate. Retrace a short, already walked segment.
        if (destination == null && inspecting && tick - chosenAt > 28) {
            var path = visited.descendingIterator();
            while (path.hasNext()) {
                var previous = path.next();
                double away = horizontal(here, previous);
                if (away >= 3 && away < 9 && !sight.unsafe(previous)) {
                    destination = previous;
                    break;
                }
            }
        }
        if (destination != null) {
            reason = tower ? "checking an uncleared tower from new ground" : track != null ? "closing on the last dragon sighting"
                    : fountain != null ? "seeking a view of the fountain" : "moving to check open ground";
            lastProgress = here;
            advancedAt = chosenAt = tick;
            inspecting = false;
        } else {
            if (!inspecting) {
                restYaw = closeIn ? yaw(preferred) : player.getYaw();
                chosenAt = tick;
                inspecting = true;
            }
            reason = "checking footing for a new approach";
        }
        return destination;
    }

    /** A lateral change clears a narrow obstruction. Back up for a shallower angle to high targets. */
    Vec3d firingPosition(Vec3d aim) {
        var player = client.player;
        Vec3d here = player.getPos();
        Vec3d best = null;
        double value = Double.NEGATIVE_INFINITY;
        for (int angle : new int[]{55, -55, 75, -75}) {
            Vec3d direction = Vec3d.fromPolar(0, player.getYaw() + angle);
            for (double depth : new double[]{1.7, 3.2}) {
                Vec3d next = floor(here, direction, depth);
                if (next == null || !viableShot(here, next, aim, player.getEyeY() - here.y, sight.range())
                        || sight.unsafe(next)) continue;
                double score = score(here, next, aim, 22, visited);
                if (score > value) {
                    best = next;
                    value = score;
                }
            }
        }
        return best;
    }

    static boolean viableShot(Vec3d here, Vec3d next, Vec3d aim, double eyeHeight, double range) {
        double distance = next.add(0, eyeHeight, 0).distanceTo(aim);
        return horizontal(here, next) >= 2 && distance > 10 && distance <= range;
    }

    private Vec3d floor(Vec3d pos, Vec3d direction, double depth) {
        Vec3d eye = client.player.getEyePos();
        Vec3d end = pos.add(direction.multiply(16)).add(0, -depth, 0);
        if (end.subtract(eye).normalize().dotProduct(client.player.getRotationVec(1)) < .12) return null;
        var hit = cast(eye, end);
        if (hit.getType() != HitResult.Type.BLOCK || hit.getSide() != Direction.UP
                || !Perception.isSolidSupport(client.world.getBlockState(hit.getBlockPos()))) return null;
        return Vec3d.ofBottomCenter(hit.getBlockPos().up());
    }

    static double score(Vec3d here, Vec3d point, Vec3d focus, double spacing, Iterable<Vec3d> visited) {
        double score = .6 * horizontal(here, point) + .75 * (point.y - here.y)
                - 1.35 * Math.abs(horizontal(point, focus) - spacing);
        for (Vec3d old : visited) score -= Math.max(0, 6 - horizontal(old, point));
        return score;
    }

    static boolean keepsContact(Vec3d here, Vec3d candidate, Vec3d anchor, double radius) {
        double current = horizontal(here, anchor);
        return horizontal(candidate, anchor) <= (current <= radius ? radius : current - 1);
    }

    void look(Motor motor, int tick) {
        if (destination == null) {
            if (inspecting && towerLead != null && tick - chosenAt >= 14)
                motor.lookAtPoint(towerLead, Motor.LookMode.NORMAL);
            else if (inspecting) motor.lookAtAngles(restYaw + sweep(tick - chosenAt), 22, Motor.LookMode.NORMAL);
            return;
        }
        Vec3d direction = bearing(client.player.getPos(), destination);
        int elapsed = tick - chosenAt;
        // Look along the route first. A brief side glance never becomes a new sweep origin.
        if (towerLead != null && elapsed >= 9) {
            motor.lookAtPoint(towerLead, Motor.LookMode.NORMAL);
            return;
        }
        motor.lookAtAngles(yaw(direction) + sweep(elapsed), elapsed < 9 ? 10 : focus == Focus.CRYSTAL ? -34 : -16, Motor.LookMode.NORMAL);
    }

    static float sweep(int elapsed) {
        if (elapsed < 10 || elapsed >= 70) return 0;
        return (float) (30 * Math.sin((elapsed - 10) * Math.PI / 30));
    }

    static double horizontal(Vec3d from, Vec3d to) { return Math.hypot(to.x - from.x, to.z - from.z); }
    private static float yaw(Vec3d direction) { return (float) Math.toDegrees(Math.atan2(-direction.x, direction.z)); }
    static Vec3d bearing(Vec3d from, Vec3d to) { return new Vec3d(to.x - from.x, 0, to.z - from.z).normalize(); }
}
