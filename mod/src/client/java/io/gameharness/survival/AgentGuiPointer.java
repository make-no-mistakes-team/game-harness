package io.gameharness.survival;

import java.util.SplittableRandom;
import net.minecraft.screen.slot.Slot;

/** One gesture in GUI-scaled coordinates with natural human speed, curve, and landing variability. */
final class AgentGuiPointer {
    private static final long BASE_BRAKE_NANOS = 105_000_000L;
    private static final long VELOCITY_SAMPLE_NANOS = 24_000_000L;
    private static final double LOG_2 = Math.log(2);

    private final SplittableRandom rng;

    AgentGuiPointer() { this(new SplittableRandom()); }

    AgentGuiPointer(SplittableRandom rng) { this.rng = rng; }

    private double left, top, width, height, insetX, insetY;
    private double scaleX, scaleY;
    private double fromX, fromY, startControlX, startControlY, endControlX, endControlY, entryX, entryY;
    private long start, approachEnd, stop, brakeNanos, sampleAt;
    private double sampleX, sampleY;
    private boolean planned, crossed;
    private double pressDepth;
    boolean settled;
    double x, y, landingX, landingY, vx, vy;

    void reset() {
        planned = false;
    }

    void interrupt() {
        reset();
        vx = vy = 0;
    }

    boolean matches(double left, double top, double width, double height, double scaleX, double scaleY) {
        return planned && this.left == left && this.top == top && this.width == width && this.height == height
                && this.scaleX == scaleX && this.scaleY == scaleY;
    }

    void plan(long now, double fromX, double fromY, double left, double top, double width, double height,
              double scaleX, double scaleY, boolean precise, double incomingVx, double incomingVy,
              double nextX, double nextY) {
        this.left = left;
        this.top = top;
        this.width = width;
        this.height = height;
        this.scaleX = scaleX;
        this.scaleY = scaleY;
        insetX = Math.min(width * .23, Math.max(scaleX, width * .125));
        insetY = Math.min(height * .23, Math.max(scaleY, height * .125));
        this.fromX = x = sampleX = fromX;
        this.fromY = y = sampleY = fromY;
        sampleAt = start = now;
        vx = vy = 0;
        planned = true;
        crossed = false;
        if (inside(fromX, fromY)) {
            landingX = fromX;
            landingY = fromY;
            approachEnd = stop = now;
            settled = true;
            return;
        }
        settled = false;

        double anchorX = left + width * .5, anchorY = top + height * .5;
        double halfX = width * .5 - insetX, halfY = height * .5 - insetY;
        // A linked movement can favor the next cell. Keep a wider safety
        // margin on a discard or exchange. Choose the lane once per approach.
        double nx = nextX - anchorX, ny = nextY - anchorY;
        double out = Math.hypot(nx, ny);
        double bias = out == 0 || precise ? 0 : .3 / out;
        double spread = precise ? .35 : .65;
        anchorX += halfX * bounded(nx * bias + (rng.nextDouble() - rng.nextDouble()) * spread, .72);
        anchorY += halfY * bounded(ny * bias + (rng.nextDouble() - rng.nextDouble()) * spread, .72);
        double dx = anchorX - fromX, dy = anchorY - fromY;
        double distance = Math.hypot(dx, dy), ux = dx / distance, uy = dy / distance;
        // The chord accounts for approach angle and rectangle aspect, unlike horizontal width.
        double backward = chord(anchorX, anchorY, -ux, -uy);
        double forward = chord(anchorX, anchorY, ux, uy);
        boolean glide = Math.min(width, height) >= 12 && backward + forward >= 8;
        double landing = glide ? Math.min(precise ? 3 : 7, forward) * rng.nextDouble(.55, .85) : 0;
        double entry = glide ? -Math.min(7, backward) * rng.nextDouble(.65, .90) : 0;
        // Press partway through braking, inside the inset rectangle. Carry
        // momentum through a linked pass. Brake further on a turn or a
        // costly action. Repeated taps already in the slot have no approach.
        double carry = bounded((incomingVx * ux + incomingVy * uy) / 150, 1);
        double turn = out == 0 ? 0 : (nx * ux + ny * uy) / out;
        pressDepth = precise ? rng.nextDouble(.60, .82)
                : rng.nextDouble(.28, .72) - .06 * carry - .05 * turn;
        landingX = anchorX + ux * landing;
        landingY = anchorY + uy * landing;
        entryX = anchorX + ux * entry;
        entryY = anchorY + uy * entry;

        // Controlled human speed variability: triangular-ish effort spread from ~0.72x (deliberate) to ~1.44x (brisk flick)
        double speedFactor = 0.72 + 0.36 * (rng.nextDouble() + rng.nextDouble());
        // Occasional brisk flick (~15% chance) or slightly careful stroke (~12% chance)
        double moodRoll = rng.nextDouble();
        if (moodRoll < 0.15) speedFactor *= 1.16;
        else if (moodRoll > 0.88) speedFactor *= 0.84;

        double difficulty = Math.log1p(distance / (backward + forward)) / LOG_2;
        double baseApproachMs = Math.min(215, 48 + 25 * difficulty);
        long approach = (long) Math.max(42_000_000L, (baseApproachMs / speedFactor) * 1_000_000.0);
        brakeNanos = (long) Math.max(65_000_000L, (BASE_BRAKE_NANOS * (0.78 + rng.nextDouble() * 0.48)) / Math.sqrt(speedFactor));
        approachEnd = now + approach;
        stop = approachEnd + (glide ? brakeNanos : 0);

        // Match tangents at tail entry, carry release velocity, AND add subtle human wrist-arc curvature!
        double launchSpeed = Math.hypot(incomingVx, incomingVy);
        double launchFactor = launchSpeed == 0 ? 0 : Math.min(approach * (1e-9 / 3),
                Math.min(4, distance * .15) / launchSpeed);
        double perpX = -uy;
        double perpY = ux;
        double bowSign = rng.nextBoolean() ? 1.0 : -1.0;
        double bowMag = distance > 18.0 ? Math.min(26.0, distance * (0.045 + rng.nextDouble() * 0.105)) * bowSign : 0.0;
        double bowStartShare = 0.45 + rng.nextDouble() * 0.55;
        double bowEndShare = 0.35 + rng.nextDouble() * 0.65;

        startControlX = fromX + incomingVx * launchFactor + dx * (0.18 + rng.nextDouble() * 0.14) + perpX * bowMag * bowStartShare;
        startControlY = fromY + incomingVy * launchFactor + dy * (0.18 + rng.nextDouble() * 0.14) + perpY * bowMag * bowStartShare;

        double exitFactor = glide ? 2d * approach / (3 * brakeNanos) : 0;
        // Occasional subtle human overshoot & settle (~24% on longer strokes > 48px)
        double overshoot = (!precise && distance > 48.0 && rng.nextDouble() < 0.24)
            ? (2.5 + rng.nextDouble() * 4.2) : 0.0;
        endControlX = entryX - (landingX - entryX) * exitFactor + ux * overshoot + perpX * bowMag * bowEndShare;
        endControlY = entryY - (landingY - entryY) * exitFactor + uy * overshoot + perpY * bowMag * bowEndShare;
    }

    Stroke stroke(long now, Slot[] slots) {
        return new Stroke(now, slots, x, y, left, top, vx, vy, rng);
    }

    /** One time-parametrized Hermite spline. Neighboring legs share velocity,
     * not a separate launch and stop at each cell. Times are in milliseconds. */
    static final class Stroke {
        private final double[] px, py, tx, ty, time;
        private int leg;
        private long frame;
        private double elapsed, until;
        double x, y;

        Stroke(long now, Slot[] slots, double startX, double startY, double left, double top,
               double vx, double vy, SplittableRandom rng) {
            frame = now;
            int n = slots.length;
            px = new double[n];
            py = new double[n];
            tx = new double[n];
            ty = new double[n];
            time = new double[n];
            x = px[0] = startX;
            y = py[0] = startY;
            // A correlated drift across the stroke, not independently jittered targets.
            double angle = rng.nextDouble(Math.PI * 2), radius = rng.nextDouble(1.5, 3.5);
            double dx = radius * Math.cos(angle), dy = radius * Math.sin(angle);
            double bow = rng.nextDouble(1.0, 2.4) * (rng.nextBoolean() ? 1 : -1);
            double pace = rng.nextDouble(.20, .30); // scaled pixels per ms
            for (int i = 1; i < n; i++) {
                double arc = bow * Math.sin(Math.PI * i / (n - 1));
                px[i] = left + slots[i].x - slots[0].x + 8 + dx - dy * arc / radius;
                py[i] = top + slots[i].y - slots[0].y + 8 + dy + dx * arc / radius;
                double distance = Math.hypot(px[i] - px[i - 1], py[i] - py[i - 1]);
                double weight = 1 + (i == 1 ? .23 : 0) + (i == n - 1 ? .26 : 0);
                time[i] = time[i - 1] + Math.max(55, distance * weight / pace);
            }
            for (int i = 1; i < n - 1; i++) {
                boolean corner = slots[i - 1].x != slots[i + 1].x && slots[i - 1].y != slots[i + 1].y;
                double gain = (corner ? .76 : 1.06) / (time[i + 1] - time[i - 1]);
                tx[i] = (px[i + 1] - px[i - 1]) * gain;
                ty[i] = (py[i + 1] - py[i - 1]) * gain;
            }
            // Carry some incoming motion and ease out along the last leg. The
            // transverse bow keeps even a short two-cell swipe visibly curved.
            for (int i = 0; i < n; i += n - 1) {
                int a = i == 0 ? 0 : n - 2, b = a + 1;
                double ax = px[b] - px[a], ay = py[b] - py[a];
                double dt = time[b] - time[a], gain = i == 0 ? .55 : .32;
                double bend = (i == 0 ? bow : -bow) * 2 / Math.hypot(ax, ay);
                tx[i] = (gain * ax - bend * ay) / dt;
                ty[i] = (gain * ay + bend * ax) / dt;
            }
            tx[0] += bounded(vx * .00022, .038);
            ty[0] += bounded(vy * .00022, .038);
        }

        boolean finished() { return leg == time.length - 1; }

        // A hitch must not skip hit-tests or teleport the displayed cursor across
        // the recipe. Deliver the intervening drag samples before drawing this frame.
        boolean sample(long now) {
            if (frame != now) {
                until = Math.min(time[time.length - 1], elapsed + Math.min(42, (now - frame) * 1e-6));
                frame = now;
            }
            if (elapsed >= until || finished()) return false;
            int i = leg, j = i + 1;
            elapsed = Math.min(until, Math.min(time[j], elapsed + 9));
            double dt = time[j] - time[i], t = (elapsed - time[i]) / dt, u = 1 - t;
            double blend = t * t * (3 - 2 * t), a = dt * t * u * u, b = -dt * t * t * u;
            x = px[i] + (px[j] - px[i]) * blend + a * tx[i] + b * tx[j];
            y = py[i] + (py[j] - py[i]) * blend + a * ty[i] + b * ty[j];
            if (elapsed >= time[j]) leg++;
            return true;
        }
    }

    private double chord(double x, double y, double ux, double uy) {
        double horizontal = ux > 0 ? (left + width - insetX - x) / ux
                : ux < 0 ? (left + insetX - x) / ux : Double.POSITIVE_INFINITY;
        double vertical = uy > 0 ? (top + height - insetY - y) / uy
                : uy < 0 ? (top + insetY - y) / uy : Double.POSITIVE_INFINITY;
        return Math.min(horizontal, vertical);
    }

    private static double bounded(double value, double limit) {
        return Math.max(-limit, Math.min(limit, value));
    }

    void advance(long now) {
        if (now >= stop) {
            x = landingX;
            y = landingY;
            settled = true;
        } else if (now >= approachEnd) {
            double remaining = (double) (stop - now) / Math.max(1L, brakeNanos);
            double depth = 1 - remaining * remaining;
            if (!crossed && depth >= pressDepth) {
                // Sample contact itself even if adjacent frames straddle it.
                // A pending server result can continue through the rest of the glide.
                depth = pressDepth;
                crossed = true;
            }
            x = entryX + (landingX - entryX) * depth;
            y = entryY + (landingY - entryY) * depth;
        } else {
            double t = (double) (now - start) / (approachEnd - start), u = 1 - t;
            double a = u * u * u, b = 3 * u * u * t, c = 3 * u * t * t, d = t * t * t;
            x = a * fromX + b * startControlX + c * endControlX + d * entryX;
            y = a * fromY + b * startControlY + c * endControlY + d * entryY;
        }
    }

    boolean inside(double x, double y) {
        return x >= left + insetX && x < left + width - insetX
                && y >= top + insetY && y < top + height - insetY;
    }

    void observe(long now, double x, double y) {
        long elapsed = now - sampleAt;
        if (elapsed < VELOCITY_SAMPLE_NANOS) return;
        double perSecond = 1e9 / elapsed;
        vx = (x - sampleX) * perSecond;
        vy = (y - sampleY) * perSecond;
        sampleX = x;
        sampleY = y;
        sampleAt = now;
    }

    boolean ready() {
        return planned && (crossed || settled) && inside(x, y);
    }
}
