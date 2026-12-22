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

    record Stride(Mode mode, Keys keys, BlockPos landing, boolean committed, boolean close, float course) {
        static final Stride IDLE = new Stride(Mode.IDLE, Keys.NONE, null, false, false, Float.NaN);
        boolean runway() { return mode == Mode.ROUTE && keys.sprint(); }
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

    Locomotion(FootingGuard footing, Perception sight, Motor.WorkStance stance) {
        this.footing = footing;
        this.sight = sight;
        this.stance = stance;
    }

    void beginTick() {
        state = State.ACCEPTING;
        requested = Stride.IDLE;
        applied = null;
        replacements = 0;
        guard = null;
        pace = null;
    }

    void release() {
        beginTick();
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

    private void replace(Mode mode, Keys keys, boolean close, BlockPos landing, float course) {
        if (!accepting()) return;
        // A shielded sidestep can ask for its brace before its direction,
        // just as a swimmer can ask for a stroke before setting a target.
        // Once attached, neither modifier belongs to the replacement.
        if (requested.mode != Mode.IDLE) replacements++;
        else if (mode != Mode.BOAT) {
            if (requested.keys.sneak) keys = keys.sneak(true);
            if (requested.keys.jump) keys = keys.jump(true);
        }
        requested = new Stride(mode, keys, landing, false, close, course);
        pace = null;
    }

    void toward(Mode mode, double distance, float desiredYaw, float yaw, boolean sprint,
                boolean jump, boolean sneak, BlockPos landing) {
        if (!accepting()) return;
        var walk = distance < .05 ? new Motor.WalkKeys(0, 0) : Motor.walkKeys(desiredYaw, yaw);
        boolean steer = distance >= .85 && (mode == Mode.ROUTE || mode == Mode.WALK && sprint);
        replace(mode, new Keys(walk.forward(), walk.right(), jump, sprint, sneak), distance < 3.25,
            landing, steer ? desiredYaw : Float.NaN);
        if (mode == Mode.ROUTE) pace = !sprint ? "walk" : requested.runway() ? "runway" : "turn";
    }

    void relative(double x, double z, float yaw, boolean sprint, boolean jump) {
        replace(Mode.RELATIVE, relativeKeys(x, z, yaw, sprint, jump, false), false, null, Float.NaN);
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
            false, false, false), false, null, Float.NaN);
    }

    void jump() { modify(requested.keys.jump(true), requested.committed); }
    void sneak(boolean down) { modify(requested.keys.sneak(down), requested.committed); }
    void commitLaunch() { modify(requested.keys, true); }

    private void modify(Keys keys, boolean committed) {
        if (!accepting()) return;
        requested = new Stride(requested.mode, keys, requested.landing, committed, requested.close, requested.course);
    }

    private Keys recover(Body body, Keys keys) {
        var water = footing.waterContact();
        return relativeKeys(water.getX() + .5 - body.pos.x - 3 * body.velocity.x,
            water.getZ() + .5 - body.pos.z - 3 * body.velocity.z, body.yaw, false, keys.jump, keys.sneak);
    }

    Keys resolve(Body body, boolean working, boolean onPad, boolean closeTarget) {
        if (state == State.RELEASED) return Keys.NONE;
        if (applied != null) return applied;
        Keys keys = requested.keys;
        boolean atWork = working && body.grounded && !body.wet && !requested.committed
            && !keys.jump && requested.landing == null;
        if (!atWork) stance.reset();
        if (requested.committed) {
            footing.reset();
        } else if (!body.wet && !body.grounded && footing.recovering(body.pos)) {
            keys = recover(body, keys);
        } else {
            var d = keys.direction(body.yaw);
            if (state == State.ACCEPTING && body.grounded && !body.wet && !working && !onPad
                    && !keys.jump && Float.isFinite(requested.course)) {
                keys = StridePassage.guide(sight, body, requested.course, keys, d);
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
                    && ((requested.close || closeTarget) && !requested.runway() || keys.jump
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
        applied = keys;
        return keys;
    }

    void vetoJump() { applied = keys().jump(false); }
}
