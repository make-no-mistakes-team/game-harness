package io.gameharness.survival;

/** Separate sustained contact with a wall, a safety veto and travel
 * around the same patch. Only measured motion enters the distance totals. */
final class MotionProgress {
    enum Status { CLEAR, CONTACT, PINNED, GUARDED, CIRCLING }
    record Sample(Status status, int contacts, int vetoes, int active, double path, double net) {}

    private static final int WINDOW = 80;
    private final double[] x = new double[WINDOW], y = new double[WINDOW], z = new double[WINDOW];
    private final boolean[] requested = new boolean[WINDOW];
    private int count, index, active, contacts, vetoes, idle;
    private double dx, dy, dz, path, contactX, contactZ;

    void reset() {
        count = index = active = contacts = vetoes = idle = 0;
        dx = dy = dz = path = contactX = contactZ = 0;
    }

    Sample observe(double mx, double my, double mz, boolean attempt, boolean grounded,
                   boolean collision, boolean veto) {
        double moved = Math.hypot(mx, mz);
        if (attempt) idle = 0;
        else if (++idle >= 16) reset();

        if (attempt && grounded && collision && moved < .06 && Math.abs(my) < .02) {
            contacts++;
            contactX += mx;
            contactZ += mz;
            // Sliding along a wall toward an exit is still real movement.
            if (Math.hypot(contactX, contactZ) >= .18) contacts = 0;
        } else contacts = 0;
        if (contacts == 0) contactX = contactZ = 0;
        vetoes = attempt && grounded && veto && moved < .04 ? vetoes + 1 : 0;

        if (count == WINDOW) {
            dx -= x[index];
            dy -= y[index];
            dz -= z[index];
            path -= Math.hypot(x[index], z[index]);
            if (requested[index]) active--;
        } else count++;
        x[index] = mx;
        y[index] = my;
        z[index] = mz;
        requested[index] = attempt;
        index = (index + 1) % WINDOW;
        dx += mx;
        dy += my;
        dz += mz;
        path += moved;
        if (attempt) active++;

        double net = Math.hypot(dx, dz);
        Status status = Status.CLEAR;
        if (vetoes >= 4) status = Status.GUARDED;
        else if (contacts >= 10) status = Status.PINNED;
        else if (contacts >= 3) status = Status.CONTACT;
        // A series of jumps may put every observation boundary in the
        // air. This is evidence for the owner, never a veto on a landing.
        else if (count == WINDOW && active >= 44 && path >= 1
                && net < 1.5 && net * 2 < path && Math.abs(dy) < 1.5) status = Status.CIRCLING;
        return new Sample(status, contacts, vetoes, active, path, net);
    }
}
