package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** Local search for a particular request, using only observations from the current life.
 * A missed frame isn't a failed approach. Only a fresh sighting can authorize an attack. */
final class ChatHunt {
    private static final int MEMORY = 90;
    private static final int SEARCH = 360;
    private static final int BLOCKED = 120;
    private Vec3d origin, contact;
    private float heading;
    private int seen = -1, entity = -1, searching, obstructed, looking;
    private boolean directed;

    void start(Vec3d place, float yaw, Integer bearing) {
        origin = place;
        heading = yaw + (bearing == null ? 0 : bearing);
        directed = bearing != null;
        contact = null;
        entity = seen = -1;
        searching = obstructed = looking = 0;
    }

    boolean started() { return origin != null; }

    void sighted(int id, Vec3d pos, int tick) {
        if (entity != id || contact == null || contact.squaredDistanceTo(pos) > 4) obstructed = 0;
        entity = id;
        seen = tick;
        contact = pos;
        searching = looking = 0;
    }

    boolean recent(int tick) { return contact != null && tick >= seen && tick - seen <= MEMORY; }

    boolean preferred(int id, int tick) { return recent(tick) && id == entity; }

    boolean blocked() { return ++obstructed >= BLOCKED; }
    void advanced() { obstructed = 0; }

    record Search(Vec3d look, BlockPos returnTo, String failure) {}

    Search search(Vec3d here, Vec3d speaker, int tick, boolean mayApproach) {
        if (++searching > SEARCH)
            return new Search(null, null, contact == null ? "hunt_missing" : "hunt_lost");
        // Look back at the last witnessed position. Never fetch the current position of a hidden mob.
        if (recent(tick) && searching <= 45) {
            Vec3d aim = contact.add(0, 1, 0);
            return new Search(aim, null, null);
        }
        Vec3d center = recent(tick) ? contact : origin;
        if (!directed && contact == null && speaker != null && speaker.squaredDistanceTo(origin) < 32 * 32)
            center = speaker;
        double distance = center.subtract(here).horizontalLengthSquared();
        if (distance > 4 * 4 && distance < 48 * 48 && mayApproach)
            return new Search(center.add(0, 1, 0), BlockPos.ofFloored(center), null);
        // Inspect distinct sectors from a stable heading rather than wandering toward resources.
        if (looking == 0 && !directed && distance > .25)
            heading = (float) Math.toDegrees(Math.atan2(here.x - center.x, center.z - here.z));
        if (looking >= 120) return new Search(null, null, !mayApproach ? "unsafe"
                : contact == null ? "hunt_missing" : "hunt_lost");
        int sector = looking++ / 20;
        float yaw = MathHelper.wrapDegrees(heading + sector * 60);
        return new Search(here.add(0, 1.4, 0).add(Vec3d.fromPolar(0, yaw).multiply(9)), null, null);
    }
}
