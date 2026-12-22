package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** One directional request owns the feet until the next request or tick.
 * The final safety pass may change the keys without submitting another request. */
final class Locomotion {
    enum Mode { IDLE, WALK, ROUTE, RELATIVE, LANDING, BOAT }
    private enum State { ACCEPTING, REFLEX, RELEASED }

    record Keys(int forward, int right, boolean jump, boolean sprint, boolean sneak) {
        static final Keys NONE = new Keys(0, 0, false, false, false);

        Keys {
            sprint = sprint && forward > 0 && !sneak;
        }

        boolean moving() { return forward != 0 || right != 0 || jump; }

        int mask() {
            return (forward > 0 ? 1 : forward < 0 ? 2 : 0) | (right < 0 ? 4 : right > 0 ? 8 : 0)
                | (jump ? 16 : 0) | (sprint ? 32 : 0) | (sneak ? 64 : 0);
        }

        Keys jump(boolean value) { return new Keys(forward, right, value, sprint, sneak); }
        Keys sprint(boolean value) { return new Keys(forward, right, jump, value, sneak); }
        Keys sneak(boolean value) { return new Keys(forward, right, jump, sprint, value); }

        Vec3d direction(float yaw) {
            double radians = Math.toRadians(yaw);
            double sin = Math.sin(radians), cos = Math.cos(radians);
            double length = forward != 0 && right != 0 ? Math.sqrt(.5) : 1;
            return new Vec3d((-forward * sin - right * cos) * length, 0,
                (forward * cos - right * sin) * length);
        }
    }

    record Course(float bearing, double distance) {}
    record Outcome(int tick, Stride intent, Keys applied, Vec3d delta, boolean reflex,
                   FootingGuard.Action guard, MotionProgress.Sample progress) {
        boolean blocked() {
            return progress.status() == MotionProgress.Status.PINNED
                || progress.status() == MotionProgress.Status.GUARDED;
        }
    }

    record Stride(Mode mode, Keys keys, BlockPos landing, boolean committed,
                  double distance, float bearing, boolean allowLook, boolean guide) {
        static final Stride IDLE = new Stride(Mode.IDLE, Keys.NONE, null, false, 0, Float.NaN, false, false);
        boolean runway() { return mode == Mode.ROUTE && keys.sprint(); }
        boolean close() { return distance < 3.25 && mode != Mode.RELATIVE; }
        boolean walking() {
            return (mode == Mode.WALK || mode == Mode.ROUTE) && !committed && !keys.jump && !keys.sneak;
        }
    }

    record Body(Vec3d pos, Vec3d velocity, float yaw, float health, boolean grounded,
                boolean wet, boolean sprinting, boolean interrupted) {}

    private final FootingGuard footing;
    private final Perception sight;
    private final Motor.WorkStance stance;
    private final Motor.SprintCadence gait = new Motor.SprintCadence();
    private Stride requested = Stride.IDLE;
    private State state = State.ACCEPTING;
    private Keys applied;
    private int replacements;
    private FootingGuard.Action guard;
    private String pace;
    private Course course;
    private final MotionProgress progress = new MotionProgress();
    private Outcome outcome;
    private Body source;
    private int sourceTick = -1;
    private Vec3d start, previous;
    private float heading;

    Locomotion(FootingGuard footing, Perception sight, Motor.WorkStance stance) {
        this.footing = footing;
        this.sight = sight;
        this.stance = stance;
    }

    void beginTick() {
        beginTick(-1, null, false, false);
    }

    void beginTick(int tick, Vec3d pos, boolean grounded, boolean collided) {
        boolean measured = tick >= 0 && sourceTick + 1 == tick && source != null && applied != null
            && source.pos.squaredDistanceTo(pos) <= 4;
        if (measured) {
            var delta = pos.subtract(source.pos);
            boolean reflex = state == State.REFLEX;
            if (outcome != null && outcome.reflex != reflex) progress.reset();
            var keys = requested.keys;
            var sample = progress.observe(delta.x, delta.y, delta.z,
                keys.forward != 0 || keys.right != 0, grounded, collided, guard == FootingGuard.Action.BRAKE);
            outcome = new Outcome(sourceTick, requested, applied, delta, reflex, guard, sample);
        } else {
            progress.reset();
            outcome = null;
            if (tick >= 0) start = previous = null;
        }
        source = null;
        sourceTick = tick;
        if (applied == null) start = previous = null;
        course = null;
        state = State.ACCEPTING;
        requested = Stride.IDLE;
        applied = null;
        replacements = 0;
        guard = null;
        pace = null;
    }

    void release() {
        beginTick();
        start = previous = null;
        state = State.RELEASED;
        gait.reset();
        stance.reset();
    }

    // Work that was already issued may settle after a reflex. It cannot
    // redirect the escape or make a deliberate hold start walking.
    void protectReflex() {
        if (accepting()) state = State.REFLEX;
    }

    boolean accepting() { return state == State.ACCEPTING && applied == null; }
    Stride request() { return requested; }
    Keys keys() { return applied == null ? requested.keys : applied; }
    int replacements() { return replacements; }
    FootingGuard.Action guard() { return guard; }
    String pace() { return pace; }
    Course course() { return course; }
    Outcome outcome() { return outcome; }

    private void replace(Mode mode, Keys keys, BlockPos landing, double distance,
                         float bearing, boolean allowLook, boolean guide) {
        if (!accepting()) return;
        // A shielded sidestep can ask for its brace before its direction,
        // just as a swimmer can ask for a stroke before setting a target.
        // Once attached, neither modifier belongs to the replacement.
        if (requested.mode != Mode.IDLE) replacements++;
        else if (mode != Mode.BOAT) {
            if (requested.keys.sneak) keys = keys.sneak(true);
            if (requested.keys.jump) keys = keys.jump(true);
        }
        requested = new Stride(mode, keys, landing, false, distance, bearing, allowLook, guide);
        pace = null;
    }

    void toward(Mode mode, double distance, float desiredYaw, float yaw, boolean sprint,
                boolean jump, boolean sneak, BlockPos landing) {
        toward(mode, distance, desiredYaw, yaw, sprint, jump, sneak, landing, true);
    }

    void toward(Mode mode, double distance, float desiredYaw, float yaw, boolean sprint,
                boolean jump, boolean sneak, BlockPos landing, boolean allowLook) {
        if (!accepting()) return;
        var walk = distance < .05 ? new Motor.WalkKeys(0, 0) : Motor.walkKeys(desiredYaw, yaw);
        boolean steer = distance >= .85 && (mode == Mode.ROUTE || mode == Mode.WALK && sprint);
        replace(mode, new Keys(walk.forward(), walk.right(), jump, sprint, sneak),
            landing, distance, desiredYaw, allowLook, steer);
        if (mode == Mode.ROUTE) pace = !sprint ? "walk" : requested.runway() ? "runway" : "turn";
    }

    void relative(double x, double z, float yaw, boolean sprint, boolean jump) {
        replace(Mode.RELATIVE, relativeKeys(x, z, yaw, sprint, jump, false), null, Math.hypot(x, z),
            (float) Math.toDegrees(Math.atan2(-x, z)), false, false);
    }

    private static Keys relativeKeys(double x, double z, float yaw, boolean sprint, boolean jump, boolean sneak) {
        if (Math.hypot(x, z) < 1e-4) return new Keys(0, 0, jump, false, sneak);
        float desiredYaw = (float) (Math.toDegrees(Math.atan2(z, x)) - 90);
        double radians = Math.toRadians(MathHelper.wrapDegrees(desiredYaw - yaw));
        double forward = Math.cos(radians), right = Math.sin(radians);
        return new Keys(forward > .25 ? 1 : forward < -.25 ? -1 : 0,
            right > .28 ? 1 : right < -.28 ? -1 : 0, jump, sprint, sneak);
    }

    void boat(boolean forward, boolean back, boolean left, boolean right) {
        replace(Mode.BOAT, new Keys(Boolean.compare(forward, back), Boolean.compare(right, left),
            false, false, false), null, 0, Float.NaN, false, false);
    }

    void jump() { modify(requested.keys.jump(true), requested.committed); }
    void sneak(boolean down) { modify(requested.keys.sneak(down), requested.committed); }
    void commitLaunch() { modify(requested.keys, true); }

    private void modify(Keys keys, boolean committed) {
        if (!accepting()) return;
        requested = new Stride(requested.mode, keys, requested.landing, committed,
            requested.distance, requested.bearing, requested.allowLook, requested.guide);
    }

    private Keys recover(Body body, Keys keys) {
        var water = footing.waterContact();
        return relativeKeys(water.getX() + .5 - body.pos.x - 3 * body.velocity.x,
            water.getZ() + .5 - body.pos.z - 3 * body.velocity.z, body.yaw, false, keys.jump, keys.sneak);
    }

    // Keep a useful stride through small changes of bearing. Any
    // replacement chord or coast needs room for the whole body first,
    // and still goes through the independent live guard below.
    private Keys continueWalk(Body body, Keys keys) {
        if (outcome == null || outcome.reflex || !requested.walking() || !outcome.intent.walking()
                || !keys.moving()) return keys;
        var pos = body.pos;
        var v = body.velocity;
        double radians = Math.toRadians(requested.bearing);
        double dx = -Math.sin(radians), dz = Math.cos(radians);
        if (outcome.progress.contacts() >= 3 && requested.distance <= 1.65) {
            var from = FootingGuard.groundedCell(pos, sight::getObserved);
            var to = BlockPos.ofFloored(pos.x + dx * requested.distance, from.getY(), pos.z + dz * requested.distance);
            if (Math.hypot(pos.x + dx * requested.distance - to.getX() - .5,
                    pos.z + dz * requested.distance - to.getZ() - .5) <= .12) {
                var correction = RouteExecutor.cornerClearance(from, to, pos, v, sight::getObserved);
                if (correction != null) {
                    var target = correction.subtract(pos);
                    return relativeKeys(target.x, target.z, body.yaw, false, false, false);
                }
            }
        }
        if (body.interrupted || !outcome.applied.moving() || outcome.applied.sneak) return keys;
        // Normal ground drag leaves about 2.2 times the incoming velocity
        // after key-up. Release into a close target or a definite reversal
        // only if that coast is safe. A reversal gets at most one quiet tick.
        double x = v.x * 2.2, z = v.z * 2.2;
        boolean arriving = requested.distance < .4
            && Math.hypot(x - dx * requested.distance, z - dz * requested.distance) < .075;
        boolean reversing = v.x * dx + v.z * dz < -.065
            && outcome.delta.x * dx + outcome.delta.z * dz < -.08;
        if ((arriving && v.horizontalLengthSquared() > .0004 || reversing)
                && StridePassage.level(sight, pos, x, z)) return Keys.NONE;

        if (requested.distance < 1.8 || Math.abs(MathHelper.wrapDegrees(
                requested.bearing - outcome.intent.bearing)) > 8) return keys;
        var old = outcome.applied;
        if (old.forward == keys.forward && old.right == keys.right) return keys;
        var prior = old.direction(body.yaw);
        if (prior.x * dx + prior.z * dz >= Math.cos(Math.toRadians(24))
                && StridePassage.level(sight, pos, x + .62 * prior.x, z + .62 * prior.z)) {
            return new Keys(old.forward, old.right, false, keys.sprint, false);
        }
        return keys;
    }

    Keys resolve(Body body, boolean working, boolean onPad, boolean closeTarget) {
        if (state == State.RELEASED) return Keys.NONE;
        if (applied != null) return applied;
        source = body;
        Keys keys = requested.keys;
        boolean atWork = working && body.grounded && !body.wet && !requested.committed
            && !keys.jump && requested.landing == null;
        if (!atWork) stance.reset();
        if (requested.committed) {
            footing.reset();
        } else if (!body.wet && !body.grounded && footing.recovering(body.pos)) {
            keys = recover(body, keys);
        } else {
            if (state == State.ACCEPTING && body.grounded && !body.wet && !working && !onPad)
                keys = continueWalk(body, keys);
            var d = keys.direction(body.yaw);
            if (state == State.ACCEPTING && body.grounded && !body.wet && !working && !onPad
                    && keys.moving() && !keys.jump && requested.guide) {
                keys = StridePassage.guide(sight, body, requested.bearing, keys, d);
                if (keys != requested.keys) d = keys.direction(body.yaw);
            }
            if (atWork) keys = keys.sneak(stance.hold(footing, body.pos, body.velocity, d.x, d.z, keys.sneak, onPad));
            guard = footing.check(body.pos, body.velocity, d.x, d.z, body.wet, keys.jump,
                requested.landing, body.grounded, body.health);
            keys = switch (guard) {
                case FREE -> keys;
                case WALK -> keys.sprint(false);
                case BRAKE -> Keys.NONE.sneak(true);
                case EDGE -> new Keys(keys.forward, keys.right, false, false, true);
                case RECOVER -> recover(body, keys);
                case STEER -> relativeKeys(footing.steering().x, footing.steering().z, body.yaw, false, false, keys.sneak);
            };
            if (!body.wet && body.grounded && keys.sprint && !body.sprinting
                    && ((requested.close() || closeTarget) && !requested.runway() || keys.jump
                        || !Motor.clearRunway(sight, body.pos, d.x, d.z))) {
                keys = keys.sprint(false);
                if (pace != null) pace = "launch_blocked";
            }
        }
        if (body.wet || requested.committed) {
            gait.reset();
        } else {
            boolean candidate = keys.sprint && (body.grounded || body.sprinting);
            keys = keys.sprint(gait.sprint(candidate, body.sprinting, body.interrupted, requested.runway()));
            if (pace != null && candidate) pace = keys.sprint ? "sprint" : "arming";
            // Vanilla continues sprinting after key-up until forward is released.
            if (Motor.releaseSprint(body.sprinting, keys.sprint, false) && body.grounded)
                keys = new Keys(Math.min(0, keys.forward), keys.right, false, false, keys.sneak);
        }
        updateCourse(body, keys, working || onPad);
        applied = keys;
        return keys;
    }

    void vetoJump() { applied = keys().jump(false); }

    // Measure a course from recent displacement to the intended point.
    // An adjacent steering target can be part of a much longer walk.
    // Never turn a momentary side correction into a camera instruction.
    private void updateCourse(Body body, Keys keys, boolean working) {
        if (!requested.allowLook || requested.committed || state != State.ACCEPTING || working || body.wet
                || keys.sneak || !keys.moving() || guard == FootingGuard.Action.STEER
                || requested.landing != null || requested.distance < .18) {
            start = previous = null;
            return;
        }
        var pos = body.pos;
        if (start == null || Math.abs(MathHelper.wrapDegrees(requested.bearing - heading)) > 55
                || previous.squaredDistanceTo(pos) > 2.25) {
            start = previous = pos;
            heading = requested.bearing;
            return;
        }
        var step = pos.subtract(previous);
        previous = pos;
        var travel = pos.subtract(start);
        double advance = travel.horizontalLength();
        if (advance < .35 || step.horizontalLength() < .02) return;
        if (advance > 2.5) {
            travel = travel.multiply(2.5 / advance);
            start = pos.subtract(travel);
        }
        double angle = Math.toRadians(requested.bearing);
        double dx = travel.x - requested.distance * Math.sin(angle);
        double dz = travel.z + requested.distance * Math.cos(angle);
        if (step.x * dx + step.z * dz <= 0) return;
        heading = (float) Math.toDegrees(Math.atan2(-dx, dz));
        course = new Course(heading, Math.hypot(dx, dz));
    }
}
