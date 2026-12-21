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
    private Transfer transfer;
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

    private boolean begin(long now, double fromX, double fromY, double left, double top,
                          double width, double height, double scaleX, double scaleY) {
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
        transfer = null;
        crossed = false;
        if (inside(fromX, fromY)) {
            landingX = fromX;
            landingY = fromY;
            approachEnd = stop = now;
            crossed = settled = true;
            return false;
        }
        settled = false;
        return true;
    }

    /** A slot press has separate travel and confirmation times. A pass through
     * the target during an adjustment never authorizes an early press. */
    void planTransfer(long now, double fromX, double fromY, double left, double top,
                      double scaleX, double scaleY, double nextX, double nextY) {
        double incomingX = vx, incomingY = vy;
        if (!begin(now, fromX, fromY, left, top, 16, 16, scaleX, scaleY)) return;
        double cx = left + 8, cy = top + 8;
        double dx = cx - fromX, dy = cy - fromY;
        double distance = Math.hypot(dx, dy);
        double chord = 16 * distance / Math.max(Math.abs(dx), Math.abs(dy));
        double difficulty = Math.min(3.4, Math.log1p(distance / chord) / LOG_2);
        double next = Math.max(1, Math.hypot(nextX - cx, nextY - cy));
        double nearBias = (.24 - .08 * difficulty) / distance;
        landingX = cx + (8 - insetX) * Math.tanh(.70 * rng.nextGaussian()
                - nearBias * dx + .06 * (nextX - cx) / next);
        landingY = cy + (8 - insetY) * Math.tanh(.70 * rng.nextGaussian()
                - nearBias * dy + .06 * (nextY - cy) / next);
        transfer = new Transfer(rng, difficulty, landingX - fromX, landingY - fromY, incomingX, incomingY);
    }

    /** Three overlapping movements in the frame of the intended press.
     * Median slot-to-slot time is fitted against log2(1 + span / chord).
     * Earlier errors predict the direction of later corrections. Sample the
     * fitted residuals once per gesture so cadence cannot change the path.
     * All times here are milliseconds and distances are scaled GUI units. */
    private static final class Transfer {
        private final double first, second, motion, contact, startSecond, startLast;
        private final double reachX, reachY, adjustX, adjustY, launchX, launchY;

        Transfer(SplittableRandom rng, double d, double dx, double dy, double vx, double vy) {
            double tempo = bounded(rng.nextGaussian(), 1.8);
            // Bound extrapolation when a menu opens far from the cursor.
            double distance = Math.hypot(dx, dy);
            motion = Math.clamp((162 * d - 22) * (1 + tempo * .23), 102, 505);
            double launch = (42 + 31 * d) * (1 + tempo * .1 + bounded(rng.nextGaussian(), 1.8) * .14);
            first = Math.min(motion * .78, Math.max(Math.max(64, distance * .65), launch));
            startSecond = first * rng.nextDouble(.54, .82);
            second = Math.max(first + 16, motion * rng.nextDouble(.73, .86));
            startLast = motion * rng.nextDouble(.54, .69);
            contact = motion + Math.clamp(65 + 33 * rng.nextGaussian(), 24, 125);
            // Signed errors along and across the line of travel. The final
            // correction always ends at the original safe landing point.
            double scale = Math.min(1, 150 / distance);
            dx *= scale;
            dy *= scale;
            double forward = bounded(rng.nextGaussian(), 1.65), lateral = bounded(rng.nextGaussian(), 1.85);
            double a = Math.clamp(-.36 + .08 * d + .24 * forward, -.46, .21);
            double b = .138 * lateral;
            double c = Math.clamp(-.24 + .08 * d + .05 * forward + .109 * rng.nextGaussian(), -.26, .13);
            double e = .04 * lateral + .064 * bounded(rng.nextGaussian(), 1.9);
            reachX = a * dx - b * dy;
            reachY = a * dy + b * dx;
            adjustX = c * dx - e * dy;
            adjustY = c * dy + e * dx;
            launchX = bounded(vx * first * .00035, 7);
            launchY = bounded(vy * first * .00035, 7);
        }

        private static double ease(double t) {
            t = Math.clamp(t, 0, 1);
            return t * t * (3 - 2 * t);
        }

        void advance(AgentGuiPointer p, double elapsed) {
            if (elapsed >= motion) {
                p.x = p.landingX;
                p.y = p.landingY;
                p.settled = true;
                p.crossed = elapsed >= contact;
                return;
            }
            double t = Math.clamp(elapsed / first, 0, 1);
            double launch = t * (1 - t) * (1 - t);
            double a = t * t * t * (10 + t * (6 * t - 15));
            double b = ease((elapsed - startSecond) / (second - startSecond));
            double c = ease((elapsed - startLast) / (motion - startLast));
            p.x = p.fromX + (p.landingX - p.fromX) * a + reachX * (a - b) + adjustX * (b - c) + launchX * launch;
            p.y = p.fromY + (p.landingY - p.fromY) * a + reachY * (a - b) + adjustY * (b - c) + launchY * launch;
        }
    }

    void plan(long now, double fromX, double fromY, double left, double top, double width, double height,
              double scaleX, double scaleY, boolean precise, double incomingVx, double incomingVy,
              double nextX, double nextY) {
        if (!begin(now, fromX, fromY, left, top, width, height, scaleX, scaleY)) return;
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
            // Straight rows are a single swipe. Split the extra turning
            // time across the two legs that meet at each elbow.
            double pace = 1 + .26 * bounded(rng.nextGaussian(), 1.4);
            for (int i = 1; i < n; i++) {
                double arc = bow * Math.sin(Math.PI * i / (n - 1));
                px[i] = left + slots[i].x - slots[0].x + 8 + dx - dy * arc / radius;
                py[i] = top + slots[i].y - slots[0].y + 8 + dy + dx * arc / radius;
                double distance = Math.hypot(px[i] - px[i - 1], py[i] - py[i - 1]);
                double before = i == 1 ? 35 : corner(slots, i - 1) ? 64 : 0;
                double after = i == n - 1 ? 36 : corner(slots, i) ? 64 : 0;
                time[i] = time[i - 1] + Math.max(distance / .28, (31 + before + after) * pace);
            }
            for (int i = 1; i < n - 1; i++) {
                double gain = (corner(slots, i) ? .76 : 1.06) / (time[i + 1] - time[i - 1]);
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

        private static boolean corner(Slot[] slots, int i) {
            return slots[i - 1].x != slots[i + 1].x && slots[i - 1].y != slots[i + 1].y;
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
        if (!planned) return;
        if (transfer != null) {
            transfer.advance(this, (now - start) * 1e-6);
        } else if (now >= stop) {
            x = landingX;
            y = landingY;
            crossed = settled = true;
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
        return planned && crossed && inside(x, y);
    }
}
