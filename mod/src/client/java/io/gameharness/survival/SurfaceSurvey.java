package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A survey belongs to the life, not to an individual (often short) model task. */
final class SurfaceSurvey {
    record Snapshot(String phase, int netBlocks, int requiredBlocks, int bearingDegrees, int blockedBearings) {}
    private static final int REQUIRED = 350;
    private Vec3d origin;
    private Vec3d previous;
    private int previousTick;
    private double landX, landZ;
    private int netBlocks;
    private int bestBlocks;
    private int ticksWithoutGain;
    private int blockedMask;
    private int lastObstruction;
    private double bearing;
    private boolean requested;
    private boolean impasse;
    private boolean poolFound;

    void request() { requested = true; }
    void poolFound(boolean found) { poolFound = found; }
    boolean pending() { return requested && !poolFound && netBlocks < REQUIRED && !impasse; }
    boolean underway() { return pending() && origin != null; }
    double bearing() { return bearing; }

    Snapshot snapshot() {
        String phase = poolFound ? "pool_found" : !requested ? "idle" : impasse ? "impasse"
            : netBlocks >= REQUIRED ? "complete" : origin == null ? "seeking_surface" : "surveying";
        return new Snapshot(phase, netBlocks, REQUIRED,
            Math.floorMod((int) Math.round(Math.toDegrees(bearing)), 360), Integer.bitCount(blockedMask));
    }

    void observe(Vec3d pos, int tick, boolean drySurface, double initialHeading) {
        if (!pending()) return;
        if (!drySurface) {
            previous = null;
            return;
        }
        if (origin == null) {
            origin = pos;
            bearing = initialHeading;
        }
        // Sum vectors, not steps. A loop cancels; a swim, a mine, or a discontinuous
        // relocation cannot make distant land count as ground we actually surveyed.
        if (previous != null && tick == previousTick + 1 && previous.squaredDistanceTo(pos) <= 4.0) {
            landX += pos.x - previous.x;
            landZ += pos.z - previous.z;
        }
        previous = pos;
        previousTick = tick;
        netBlocks = (int) Math.min(Math.hypot(landX, landZ), Math.hypot(pos.x - origin.x, pos.z - origin.z));
        if (netBlocks >= bestBlocks + 12) {
            bestBlocks = netBlocks;
            ticksWithoutGain = 0;
            blockedMask = 0;
            lastObstruction = 0;
        } else {
            ticksWithoutGain++;
        }
    }

    /** Only independent failed bearings with witnessed barriers count, never time or a single tree. */
    void obstruction(double heading, boolean landlocked) {
        if (!underway() || !landlocked || ticksWithoutGain - lastObstruction < 40) return;
        lastObstruction = ticksWithoutGain;
        blockedMask |= 1 << Math.floorMod((int) Math.round(heading * 4 / Math.PI), 8);
        impasse = ticksWithoutGain >= 480 && Integer.bitCount(blockedMask) >= 4;
    }

    // Keep an outward bias even around a wide inlet. Short obstacle sidesteps must not
    // cumulatively rotate the travel axis into a tour of the same patch of forest.
    double headingScore(Vec3d pos, double candidate) {
        if (!underway()) return 0;
        double dx = pos.x - origin.x, dz = pos.z - origin.z;
        double outward = dx * dx + dz * dz < 24 * 24 ? bearing : Math.atan2(dz, dx);
        return 36 * Math.cos(candidate - bearing) + 32 * Math.cos(candidate - outward);
    }

    static boolean lava(String target) {
        return "lava".equalsIgnoreCase(target) || "lava_pool".equalsIgnoreCase(target);
    }

    static boolean fallbackOrder(TaskRunner.TaskKind kind, String target) {
        return switch (kind) {
            case EXPLORE_CAVE -> lava(target);
            case DIG_DOWN -> !"diamond".equalsIgnoreCase(target) && !"iron".equalsIgnoreCase(target)
                && !"coal".equalsIgnoreCase(target);
            case DESCEND_DROP -> true;
            default -> false;
        };
    }

    static boolean overland(BlockPos feet, BlockPos dest) {
        return dest != null && feet.getY() >= 54 && dest.getY() >= 54;
    }
}
