package io.gameharness.survival;

import java.util.SplittableRandom;
import net.minecraft.screen.slot.Slot;

/** One gesture in GUI-scaled coordinates with natural human speed, curve, and landing variability. */
final class AgentGuiPointer {
    private static final long VELOCITY_SAMPLE_NANOS = 24_000_000L;
    private static final double LOG_2 = Math.log(2);

    private final SplittableRandom rng;

    AgentGuiPointer() { this(new SplittableRandom()); }

    AgentGuiPointer(SplittableRandom rng) { this.rng = rng; }

    private double left, top, width, height, insetX, insetY;
    private double scaleX, scaleY;
    private double fromX, fromY;
    private long frame, sampleAt, start;
    private double elapsed, preview;
    private double sampleX, sampleY;
    private boolean planned, crossed;
    private Transfer transfer;
    boolean settled;
    double x, y, landingX, landingY, vx, vy;

    void reset() {
        planned = crossed = settled = false;
        transfer = null;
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
        start = sampleAt = frame = now;
        preview = elapsed = 0;
        vx = vy = 0;
        planned = true;
        transfer = null;
        crossed = false;
        if (inside(fromX, fromY)) {
            landingX = fromX;
            landingY = fromY;
            crossed = settled = true;
            return false;
        }
        settled = false;
        return true;
    }

    enum Reach { NORMAL, OPEN, QUICK_MOVE, BRISK, PRECISE }

    // During a multi-click exchange, let the hand start crossing the
    // inventory while the previous click settles. Keep the full contact
    // interval after the original start frame, even across a render hitch.
    void prepareSwap(long notBefore) {
        start = Math.max(frame, notBefore);
    }

    void planTransfer(long now, double fromX, double fromY, double left, double top,
                      double scaleX, double scaleY, double nextX, double nextY) {
        planTransfer(now, fromX, fromY, left, top, scaleX, scaleY, nextX, nextY, Reach.NORMAL);
    }

    void planTransfer(long now, double fromX, double fromY, double left, double top,
                      double scaleX, double scaleY, double nextX, double nextY, Reach reach) {
        double incomingX = vx, incomingY = vy;
        if (begin(now, fromX, fromY, left, top, 16, 16, scaleX, scaleY)) {
            transfer = new Transfer(reach, incomingX, incomingY, nextX, nextY);
        }
    }

    void plan(long now, double fromX, double fromY, double left, double top, double width, double height,
              double scaleX, double scaleY, boolean precise, double incomingVx, double incomingVy,
              double nextX, double nextY) {
        if (begin(now, fromX, fromY, left, top, width, height, scaleX, scaleY)) {
            transfer = new Transfer(precise ? Reach.PRECISE : Reach.BRISK, incomingVx, incomingVy, nextX, nextY);
        }
    }

    // Keep the fitted spread around the center while compressing the tails
    // smoothly into the safe interior. Clamping would pile presses on an edge.
    private static double insetOffset(double offset, double limit) {
        double normalized = offset / limit;
        return offset / Math.sqrt(Math.sqrt(1 + normalized * normalized * normalized * normalized));
    }

    /** One draw of a reach in GUI units and milliseconds. Fit timing against
     * log2(1 + span / directional width), then fit the early and late errors
     * along and across that movement. The correlations pair a slow reach with
     * a later speed peak and carry its miss into the smaller correction.
     * Sampling ends here. Render cadence never selects a different path. */
    private final class Transfer {
        private final boolean brisk;
        private final double first, second, motion, contact, startSecond, startLast, lead;
        private final double reachX, reachY, adjustX, adjustY, launchX, launchY;

        Transfer(Reach reach, double vx, double vy, double nextX, double nextY) {
            boolean precise = reach == Reach.PRECISE;
            brisk = precise || reach == Reach.BRISK;
            boolean opening = reach == Reach.OPEN;
            boolean quickMove = reach == Reach.QUICK_MOVE;
            double cx = left + width * .5, cy = top + height * .5;
            double dx = cx - fromX, dy = cy - fromY;
            double span = Math.hypot(dx, dy), ux = dx / span, uy = dy / span;
            double d = Math.min(3.4, Math.log1p(Math.max(Math.abs(dx) / width, Math.abs(dy) / height)) / LOG_2);
            double nx = nextX - cx, ny = nextY - cy, out = Math.max(1, Math.hypot(nx, ny));
            double turn = (ux * nx + uy * ny) / out, bend = (ux * ny - uy * nx) / out;

            double tempo = bounded(rng.nextGaussian(), 1.8);
            double rise = bounded(.54 * tempo + .84 * rng.nextGaussian(), 1.8);
            double along = 4.55 * rng.nextGaussian() + .48 * tempo - 1.46 + .53 * d;
            double across = 3.05 * rng.nextGaussian() - .38 * tempo + .38 * bend;
            if (opening) {
                along += 1.2;
                across += .80;
            }
            if (brisk) along += .20;
            double spread = precise ? .42 : 1;
            landingX = cx + insetOffset((ux * along - uy * across) * spread, width * .5 - insetX);
            landingY = cy + insetOffset((uy * along + ux * across) * spread, height * .5 - insetY);

            dx = landingX - fromX;
            dy = landingY - fromY;
            double distance = Math.hypot(dx, dy);
            double cross = bounded(rng.nextGaussian(), 1.85);
            if (brisk) {
                // Keep the short deadline for recovery and guarded swaps.
                motion = Math.clamp((103 + 26 * d) * (1 + .13 * tempo), 85, 210);
                first = motion;
                contact = motion * (precise ? .94 : .86);
                lead = .05;
                startSecond = second = startLast = 0;
                double lateral = Math.max(.04, (3.4 * d - 1.71) / span) * cross;
                reachX = -lateral * dy;
                reachY = lateral * dx;
                adjustX = adjustY = 0;
            } else {
                double alignment = Math.min(Math.abs(ux), Math.abs(uy)) < .2 ? -32 : 0;
                double median = 34 + 148 * d + alignment - 6 * turn - 10 * ux + 10 * uy;
                if (opening) median = 365 + 38 * d;
                if (quickMove) median -= 42;
                motion = Math.clamp(median + Math.min(102, median * .32) * tempo, 102, 560);
                first = Math.min(motion * .78, Math.max(Math.max(66, distance * .65),
                        (46 + 34 * d) * (1 + .21 * rise)));
                lead = Math.clamp(.05 + .066 * d + .09 * rise, .05, .35);
                startSecond = first * .92;
                second = Math.max(first + 16, motion * .79);
                startLast = motion * .58;
                contact = motion + Math.clamp((quickMove ? 43 : 52) + 30 * rng.nextGaussian(), 12, 125);
                // Bound extrapolation from large menu-opening distances.
                double scale = Math.min(1, 150 / distance);
                dx *= scale;
                dy *= scale;
                double forward = bounded(rng.nextGaussian(), 1.65);
                double reachAlong = Math.clamp(-.32 + .07 * d + .04 * turn + .26 * forward - .07 * tempo, -.46, .24);
                double reachAcross = (opening ? .24 : .138) * cross + .03 * bend - .04 * uy;
                double correctionAlong = Math.clamp(-.24 + .08 * d + .054 * forward + .122 * rng.nextGaussian(), -.26, .14);
                double correctionAcross = .046 * cross + .055 * bounded(rng.nextGaussian(), 1.9) + .02 * bend;
                reachX = reachAlong * dx - reachAcross * dy;
                reachY = reachAlong * dy + reachAcross * dx;
                double fine = Math.clamp((motion - first) / 160, 0, 1);
                adjustX = fine * (correctionAlong * dx - correctionAcross * dy);
                adjustY = fine * (correctionAlong * dy + correctionAcross * dx);
            }
            launchX = bounded(vx * first * .00035, 7);
            launchY = bounded(vy * first * .00035, 7);
        }

        private static double ease(double t) {
            t = Math.clamp(t, 0, 1);
            return t * t * (3 - 2 * t);
        }

        private static double smooth(double t) {
            t = Math.clamp(t, 0, 1);
            return t * t * t * (10 + t * (6 * t - 15));
        }

        void advance(double elapsed, double screenWidth, double screenHeight) {
            crossed = elapsed >= contact;
            if (elapsed >= motion) {
                x = landingX;
                y = landingY;
                settled = true;
                return;
            }
            // Stretch just the visible path over the additional frames.
            double pathTime = preview > 0 && elapsed < contact
                ? (elapsed + preview) * contact / (contact + preview) : elapsed;
            double t = Math.clamp(pathTime / first, 0, 1);
            double launch = t * (1 - t) * (1 - t);
            double progress = .1 * ease(t * 2) + .9 * smooth((t - lead) / (1 - lead));
            double primary, correction;
            if (brisk) {
                double remaining = Math.max(0, 1 - progress);
                progress = 1 - remaining * Math.sqrt(remaining);
                primary = 4 * progress * (1 - progress);
                correction = 0;
            } else {
                double follow = smooth((elapsed - startSecond) / (second - startSecond));
                primary = progress - follow;
                correction = follow - ease((elapsed - startLast) / (motion - startLast));
            }
            x = boundedPath(fromX + (landingX - fromX) * progress,
                reachX * primary + adjustX * correction + launchX * launch, screenWidth);
            y = boundedPath(fromY + (landingY - fromY) * progress,
                reachY * primary + adjustY * correction + launchY * launch, screenHeight);
        }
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
        private double elapsed, until, frameX, frameY;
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
            // The first touch predicts the lane through the next cells.
            // Measured releases often continue beyond the grid. Carry the
            // direction but constrain the release to the intended last slot.
            double ux = (slots[1].x - slots[0].x) / 18d;
            double uy = (slots[1].y - slots[0].y) / 18d;
            double startAlong = (x - left - 8) * ux + (y - top - 8) * uy;
            double startSide = (y - top - 8) * ux - (x - left - 8) * uy;
            double pace = 1 + .26 * bounded(rng.nextGaussian(), 1.4) / Math.sqrt(Math.max(1, n - 2));
            int turns = 0;
            for (int i = 1; i < n - 1; i++) if (corner(slots, i)) turns++;
            double lead = Math.clamp(2.7 + 4.92 * (n - 1) - 9.89 * turns
                    - .59 * startAlong - .29 * startSide, 1.5, 5.5);
            double across = bounded(-1.11 + .33 * (n - 1) - .84 * turns + .58 * startSide, 4);
            for (int i = 1; i < n; i++) {
                double along = i == n - 1 ? lead : 0;
                double lateral = i == n - 1 ? across : startSide * .58;
                double dx = (slots[i].x - slots[i - 1].x) / 18d;
                double dy = (slots[i].y - slots[i - 1].y) / 18d;
                px[i] = left + slots[i].x - slots[0].x + 8 + along * dx - lateral * dy;
                py[i] = top + slots[i].y - slots[0].y + 8 + along * dy + lateral * dx;
                double distance = Math.hypot(px[i] - px[i - 1], py[i] - py[i - 1]);
                // Share the fitted turn cost between the legs of each elbow.
                double before = i == 1 ? 32 - 2.91 * startAlong : corner(slots, i - 1) ? 60 : 0;
                double after = i == n - 1 ? 31 : corner(slots, i) ? 60 : 0;
                time[i] = time[i - 1] + Math.max(distance / .44, (33 + before + after) * pace);
            }
            for (int i = 1; i < n - 1; i++) {
                double gain = (corner(slots, i) ? .76 : 1.76) / (time[i + 1] - time[i - 1]);
                tx[i] = (px[i + 1] - px[i - 1]) * gain;
                ty[i] = (py[i + 1] - py[i - 1]) * gain;
            }
            for (int i = 0; i < n; i += n - 1) {
                int a = i == 0 ? 0 : n - 2, b = a + 1;
                double ax = px[b] - px[a], ay = py[b] - py[a];
                double dt = time[b] - time[a], gain = i == 0 ? 1.07 : .15;
                double bend = (i == 0 ? 1 : -1) * (n == 2 ? 5 : 3) * Math.tanh(startSide) / Math.hypot(ax, ay);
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
                frameX = x;
                frameY = y;
                frame = now;
            }
            if (elapsed >= until || finished()) return false;
            int i = leg, j = i + 1;
            // Register the originating cell even at its leading edge.
            double next = Math.min(until, Math.min(time[j], elapsed + (elapsed == 0 ? 2 : 8)));
            double dt = time[j] - time[i], t = (next - time[i]) / dt;
            if (time.length == 2) t = .2 * t + .8 * t * t * (3 - 2 * t);
            double u = 1 - t;
            double blend = t * t * (3 - 2 * t), a = dt * t * u * u, b = -dt * t * t * u;
            double nx = px[i] + (px[j] - px[i]) * blend + a * tx[i] + b * tx[j];
            double ny = py[i] + (py[j] - py[i]) * blend + a * ty[i] + b * ty[j];
            // Leave any remaining travel for the next render. Every accepted
            // substep is delivered to vanilla in order.
            if (Math.hypot(nx - frameX, ny - frameY) >= 17) {
                until = elapsed;
                return false;
            }
            x = nx;
            y = ny;
            elapsed = next;
            if (elapsed >= time[j]) leg++;
            return true;
        }
    }

    private static double bounded(double value, double limit) {
        return Math.max(-limit, Math.min(limit, value));
    }

    // Reduce curvature near the window edge without sliding along it.
    // A reachable endpoint remains unchanged, including noncentral clicks.
    private static double boundedPath(double direct, double offset, double size) {
        if (!Double.isFinite(size)) return direct + offset;
        double room = Math.max(0, (offset < 0 ? direct : size - direct) - .5);
        if (Math.abs(offset) <= .6 * room) return direct + offset;
        if (room == 0) return direct;
        double excess = Math.abs(offset) / room - .6;
        return direct + Math.copySign(room * (.6 + .4 * Math.tanh(excess / .4)), offset);
    }

    void advance(long now) {
        advance(now, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
    }

    void advance(long now, double screenWidth, double screenHeight) {
        if (!planned || now <= frame) return;
        if (transfer == null) {
            frame = now;
            return;
        }
        // Rescue swaps still use their shorter reach, but a render stall
        // cannot turn the entire transfer into one unseen click.
        double dt = Math.min(42, (now - frame) * 1e-6);
        if (frame < start) {
            double span = Math.hypot(landingX - fromX, landingY - fromY);
            preview += dt * Math.clamp((span - 25) / 55, 0, 1);
        } else elapsed += dt;
        frame = now;
        transfer.advance(elapsed, screenWidth, screenHeight);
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
        return planned && frame >= start && crossed && inside(x, y);
    }
}
