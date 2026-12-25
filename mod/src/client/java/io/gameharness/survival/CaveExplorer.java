package io.gameharness.survival;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.registry.RegistryKey;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;

/**
 * Perception-honest cave mouth, ravine, and underground frontier explorer.
 *
 * Uses ONLY genuinely seen air/rock observations from Perception (never X-rays chunks):
 *  - Identifies surface cave mouths (shaded rock openings) and ravines (deep rocky chasms)
 *  - Tracks visited 4x4x4 sectors so underground exploration flows forward without loops
 *  - Scores unvisited cave frontiers to prioritize descending into genuinely deep caves
 *  - Leaves a dead end by an observed walk to a more useful search site
 *  - Transitions smoothly to deep underground mining if a cave reaches prime ore depth and dead-ends
 */
final class CaveExplorer {
    enum Mode {
        SURFACE_SCOUT,
        APPROACHING_ENTRANCE,
        EXPLORING_CAVE,
        EXITING_SHALLOW_CAVE,
        DEEP_BRANCH_MINE;

        String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    enum CaveVerdict {
        CONTINUE_EXPLORING,
        EXIT_SHALLOW_CAVE,
        TRANSITION_DEEP_MINE
    }

    /** A genuinely observed cave opening or ravine lip discovered from optical sight. */
    static final class Entrance {
        final BlockPos pos;
        int minSeenY;
        boolean ravineLike;
        boolean exhausted;
        int discoveredTick;
        int exhaustedTick = -1;
        int seenCount = 1;

        Entrance(BlockPos pos, int minSeenY, boolean ravineLike, int tick) {
            this.pos = pos.toImmutable();
            this.minSeenY = minSeenY;
            this.ravineLike = ravineLike;
            this.discoveredTick = tick;
        }
    }

    /** A player-carved underground staircase remembered across returns to surface and respawns. */
    static final class DugStaircase {
        BlockPos entryPos;
        BlockPos deepestPos;
        int lastUsedTick;

        DugStaircase(BlockPos entryPos, BlockPos deepestPos, int tick) {
            this.entryPos = entryPos.toImmutable();
            this.deepestPos = deepestPos.toImmutable();
            this.lastUsedTick = tick;
        }

        int depthDrop() {
            return entryPos.getY() - deepestPos.getY();
        }
    }

    /** Pure frontier candidate for unit-testable underground cave navigation scoring. */
    record FrontierCandidate(
        BlockPos pos,
        int skyLight,
        boolean hasSolidFloor,
        boolean nearHazard,
        boolean ravineLike
    ) {}

    private static final int SECTOR_SHIFT = 2; // 4x4x4 coarse visited buckets
    private static final double ENTRANCE_MERGE_HORIZ_SQ = 12.0 * 12.0;
    private static final int MAX_ENTRANCES = 48;
    private static final int MAX_FRONTIER_DIST = 72;

    private final Set<Long> visitedSectors = new HashSet<>();
    private final Set<Long> unreachableFrontiers = new HashSet<>();
    private final List<Entrance> entrances = new ArrayList<>();
    private final Map<RegistryKey<World>, List<DugStaircase>> staircasesByDimension = new HashMap<>();
    private List<DugStaircase> dugStaircases = stairsIn(World.OVERWORLD);
    private BlockPos activeStaircaseEntry;
    private BlockPos activeStaircaseDeepest;
    private int activeStaircaseStartBroken;
    private int activeStaircaseLastTick = -1000;

    private Mode mode = Mode.SURFACE_SCOUT;
    private Entrance activeEntrance;
    private BlockPos dropOrigin;
    private boolean lowerPool;
    private Pathfinder.Plan swim;
    private BlockPos caveEntryPos;
    private BlockPos lastOutside;
    private Departure departure;
    private record Departure(Pathfinder.Plan path, Entrance entrance, String purpose, int targetY, int until) {}
    private int caveEntryY = 64;
    private int caveDeepestY = 64;
    private int caveEnterTick = -1;
    private int lastNewSectorTick = -1;
    private int lastDeeperTick = -1;
    private int surfaceScoutStartTick = -1;
    private BlockPos activeFrontier;
    private int activeFrontierTicks;
    private int glanceTicks;
    private float glanceBaseYaw;
    private int exhaustedCaveCount;
    private int lastCaveExhaustedTick = -1000;
    private BlockPos exhaustedPocket;
    private BlockPos progressAnchor;
    private int progressCuts;
    private int stalledSearchTicks;
    private final List<Probe> probes = new ArrayList<>();
    private Probe probing;
    LavaSearch lava = new LavaSearch();
    private int lastSoundTurn = -100;
    private boolean brokenInFromDigging;

    private List<DugStaircase> stairsIn(RegistryKey<World> dimension) {
        return staircasesByDimension.computeIfAbsent(dimension, ignored -> new ArrayList<>());
    }

    void enterDimension(RegistryKey<World> dimension) {
        dugStaircases = stairsIn(dimension);
    }

    void resetForLife() {
        visitedSectors.clear();
        unreachableFrontiers.clear();
        entrances.clear();
        clearApproach();
        departure = null;
        lastOutside = null;
        mode = Mode.SURFACE_SCOUT;
        activeEntrance = null;
        caveEntryPos = null;
        caveEntryY = 64;
        caveDeepestY = 64;
        caveEnterTick = -1;
        lastNewSectorTick = -1;
        lastDeeperTick = -1;
        surfaceScoutStartTick = -1;
        activeFrontier = null;
        activeFrontierTicks = 0;
        glanceTicks = 0;
        exhaustedCaveCount = 0;
        lastCaveExhaustedTick = -1000;
        exhaustedPocket = null;
        progressAnchor = null;
        stalledSearchTicks = 0;
        probes.clear();
        probing = null;
        lava = new LavaSearch();
        lastSoundTurn = -100;
        brokenInFromDigging = false;
        // Clear active digging session on respawn, but intentionally KEEP dugStaircases so the agent can reuse them!
        activeStaircaseEntry = null;
        activeStaircaseDeepest = null;
        activeStaircaseStartBroken = 0;
        activeStaircaseLastTick = -1000;
    }

    /**
     * Track a manually carved underground staircase so the strategist can reuse it after returning to surface
     * or respawning instead of digging a brand-new shaft from scratch.
     */
    void recordManualDescentProgress(BlockPos feet, int totalBlocksBroken, int currentTick) {
        if (feet == null) return;
        abandonProbeLeg();
        boolean expired = activeStaircaseEntry == null
            || (currentTick - activeStaircaseLastTick) > 600
            || activeStaircaseDeepest == null
            || feet.getSquaredDistance(activeStaircaseDeepest) > 28.0 * 28.0;
        if (expired) {
            // Check if we are resuming an existing recorded staircase near its entry or deepest point
            DugStaircase existing = findNearbyStaircase(feet, 16.0);
            if (existing != null) {
                activeStaircaseEntry = existing.entryPos;
                activeStaircaseDeepest = feet.getY() < existing.deepestPos.getY() ? feet.toImmutable() : existing.deepestPos;
                activeStaircaseStartBroken = Math.max(0, totalBlocksBroken - 20);
                existing.lastUsedTick = currentTick;
            } else {
                activeStaircaseEntry = feet.toImmutable();
                activeStaircaseDeepest = feet.toImmutable();
                activeStaircaseStartBroken = totalBlocksBroken;
            }
        }
        activeStaircaseLastTick = currentTick;
        if (feet.getY() > activeStaircaseEntry.getY()
                && Math.hypot(feet.getX() - activeStaircaseEntry.getX(), feet.getZ() - activeStaircaseEntry.getZ()) <= 16.0) {
            activeStaircaseEntry = feet.toImmutable();
        }
        if (feet.getY() < activeStaircaseDeepest.getY()) {
            activeStaircaseDeepest = feet.toImmutable();
        }
        int drop = activeStaircaseEntry.getY() - activeStaircaseDeepest.getY();
        int carved = totalBlocksBroken - activeStaircaseStartBroken;
        if (drop >= 10 && carved >= 12) {
            upsertDugStaircase(activeStaircaseEntry, activeStaircaseDeepest, currentTick);
        }
    }

    private DugStaircase findNearbyStaircase(BlockPos pos, double maxDist) {
        double maxSq = maxDist * maxDist;
        for (DugStaircase ds : dugStaircases) {
            if (ds.entryPos.getSquaredDistance(pos) <= maxSq || ds.deepestPos.getSquaredDistance(pos) <= maxSq) {
                return ds;
            }
        }
        return null;
    }

    private void upsertDugStaircase(BlockPos entry, BlockPos deepest, int currentTick) {
        for (DugStaircase ds : dugStaircases) {
            double hDist = Math.hypot(ds.entryPos.getX() - entry.getX(), ds.entryPos.getZ() - entry.getZ());
            if (hDist <= 14.0 || ds.deepestPos.getSquaredDistance(deepest) <= 18.0 * 18.0) {
                if (entry.getY() > ds.entryPos.getY()) ds.entryPos = entry.toImmutable();
                if (deepest.getY() < ds.deepestPos.getY()) ds.deepestPos = deepest.toImmutable();
                ds.lastUsedTick = currentTick;
                return;
            }
        }
        if (dugStaircases.size() >= 8) {
            // Evict shallowest/oldest staircase
            DugStaircase evict = dugStaircases.get(0);
            for (DugStaircase ds : dugStaircases) {
                if (ds.depthDrop() < evict.depthDrop()
                        || (ds.depthDrop() == evict.depthDrop() && ds.lastUsedTick < evict.lastUsedTick)) {
                    evict = ds;
                }
            }
            dugStaircases.remove(evict);
        }
        dugStaircases.add(new DugStaircase(entry, deepest, currentTick));
    }

    List<DugStaircase> dugStaircases() {
        return List.copyOf(dugStaircases);
    }

    static long sectorKey(int x, int y, int z) {
        return BlockPos.asLong(x >> SECTOR_SHIFT, y >> SECTOR_SHIFT, z >> SECTOR_SHIFT);
    }

    static long sectorKey(BlockPos pos) {
        return sectorKey(pos.getX(), pos.getY(), pos.getZ());
    }

    Mode mode() { return mode; }
    Entrance activeEntrance() { return activeEntrance; }
    BlockPos caveEntryPos() { return caveEntryPos; }
    BlockPos activeFrontier() { return activeFrontier; }
    int caveDeepestY() { return caveDeepestY; }
    int exhaustedCaveCount() { return exhaustedCaveCount; }
    int glanceTicks() { return glanceTicks; }
    float glanceBaseYaw() { return glanceBaseYaw; }

    void setMode(Mode next, int currentTick) {
        if (this.mode != next) {
            clearApproach();
            this.mode = next;
            departure = null;
            this.activeFrontier = null;
            this.activeFrontierTicks = 0;
            this.glanceTicks = 0;
            if (next == Mode.SURFACE_SCOUT) {
                this.surfaceScoutStartTick = currentTick;
            }
        }
    }

    /** Returning to land is not a failed entrance. Keep the map, not the last cave's live route. */
    void resumeSurfaceScout(int currentTick) {
        setMode(Mode.SURFACE_SCOUT, currentTick);
        activeEntrance = null;
        caveEntryPos = null;
        caveEnterTick = -1;
        brokenInFromDigging = false;
        if (surfaceScoutStartTick < 0) surfaceScoutStartTick = currentTick;
    }

    void beginGlance(float baseYaw, int ticks) {
        this.glanceBaseYaw = baseYaw;
        this.glanceTicks = ticks;
    }

    boolean tickGlance() {
        if (glanceTicks > 0) {
            glanceTicks--;
            return true;
        }
        return false;
    }

    /** Pure helper: true when genuinely underground/inside a rock-roofed cave (never surface forest/dark-oak shade!). */
    static boolean isInsideNaturalCave(int feetY, int skyLight, boolean hasRockRoofAbove) {
        if (feetY <= 52) return true;
        return skyLight <= 8 && hasRockRoofAbove;
    }

    /** Record player movement & update visited sectors + cave depth tracking. */
    void recordPlayerPosition(BlockPos feet, int skyLight, int currentTick) {
        recordPlayerPosition(feet, skyLight, skyLight <= 8, currentTick);
    }

    void recordPlayerPosition(BlockPos feet, int skyLight, boolean hasRockRoofAbove, int currentTick) {
        long sk = sectorKey(feet);
        if (visitedSectors.add(sk)) {
            lastNewSectorTick = currentTick;
        }
        // Also mark immediate neighboring vertical sector if standing at a slope
        visitedSectors.add(sectorKey(feet.getX(), feet.getY() + 1, feet.getZ()));

        boolean insideCave = isInsideNaturalCave(feet.getY(), skyLight, hasRockRoofAbove);
        if (!insideCave && skyLight >= 12 && !hasRockRoofAbove) lastOutside = feet.toImmutable();
        if (insideCave) {
            if (caveEnterTick < 0) {
                caveEnterTick = currentTick;
                caveEntryPos = feet.toImmutable();
                caveEntryY = feet.getY();
                caveDeepestY = feet.getY();
                lastDeeperTick = currentTick;
                lastNewSectorTick = currentTick;
            } else if (feet.getY() < caveDeepestY) {
                caveDeepestY = feet.getY();
                lastDeeperTick = currentTick;
            }
        }
    }

    /**
     * Ingest genuinely observed cave/ravine air cells from Perception.
     * Clusters surface cave mouths and ravines without duplicating nearby points.
     */
    void ingestObservations(Collection<Perception.CaveSight> sights, BlockPos playerFeet, int playerSkyLight, int currentTick) {
        if (sights == null || sights.isEmpty()) return;
        boolean playerOnSurface = playerSkyLight >= 12 && playerFeet.getY() >= 54;
        for (Perception.CaveSight s : sights) {
            BlockPos pos = s.pos();
            // Surface cave mouth: shaded opening near surface, OR deep ravine visible from surface
            boolean isSurfaceEntrance = s.ravineLike()
                || (playerOnSurface && s.skyLight() <= 10 && pos.getY() <= playerFeet.getY() + 6 && pos.getY() >= playerFeet.getY() - 28);
            if (!isSurfaceEntrance) continue;
            if (visitedSectors.contains(sectorKey(pos))) continue;
            registerEntrance(pos, s.minFloorY(), s.ravineLike(), currentTick);
        }
    }

    private void registerEntrance(BlockPos pos, int minFloorY, boolean ravineLike, int currentTick) {
        // Never spawn a fresh entrance right beside an already-exhausted shallow cave pocket!
        if (!ravineLike && isNearExhaustedEntrance(pos, 16.0)) {
            return;
        }
        Entrance nearest = null;
        double bestSq = ENTRANCE_MERGE_HORIZ_SQ;
        for (Entrance e : entrances) {
            double dx = e.pos.getX() - pos.getX();
            double dz = e.pos.getZ() - pos.getZ();
            double dSq = dx * dx + dz * dz;
            if (dSq < bestSq && Math.abs(e.pos.getY() - pos.getY()) <= 16) {
                bestSq = dSq;
                nearest = e;
            }
        }
        if (nearest != null) {
            nearest.seenCount++;
            if (minFloorY < nearest.minSeenY) nearest.minSeenY = minFloorY;
            if (ravineLike) nearest.ravineLike = true;
            return;
        }
        if (entrances.size() >= MAX_ENTRANCES) {
            // Evict oldest exhausted entrance first, otherwise farthest entrance
            Entrance evict = null;
            for (Entrance e : entrances) {
                if (e.exhausted && (evict == null || e.exhaustedTick < evict.exhaustedTick)) {
                    evict = e;
                }
            }
            if (evict != null) entrances.remove(evict);
            else entrances.remove(0);
        }
        entrances.add(new Entrance(pos, minFloorY, ravineLike, currentTick));
    }

    /** Pick the most promising unexhausted cave mouth or ravine to investigate from the surface. */
    Entrance pickBestSurfaceEntrance(BlockPos playerFeet) {
        Entrance best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Entrance e : entrances) {
            if (e.exhausted || isVisitedOrUnreachable(e.pos)) continue;
            double dist = Math.sqrt(e.pos.getSquaredDistance(playerFeet));
            if (dist > 72.0) continue;
            double score = scoreEntrance(playerFeet, e);
            if (score > bestScore) {
                bestScore = score;
                best = e;
            }
        }
        return best;
    }

    static double scoreEntrance(BlockPos playerFeet, Entrance e) {
        double dist = Math.sqrt(e.pos.getSquaredDistance(playerFeet));
        double depthHint = Math.max(0, playerFeet.getY() - e.minSeenY);
        double score = 0.0;
        if (e.ravineLike) score += 26.0;                 // Massive ravines are prime fast-descent goldmines!
        score += Math.min(35.0, depthHint * 2.1);        // Deeper visible openings rank much higher
        score += Math.min(10.0, e.seenCount * 1.4);      // Larger multi-ray openings beat 1-block shadows
        score -= dist * 0.65;                            // Prefer closer entrances when similarly deep
        return score;
    }

    void beginApproachEntrance(Entrance entrance, int currentTick) {
        if (activeEntrance != entrance) clearApproach();
        this.activeEntrance = entrance;
        setMode(Mode.APPROACHING_ENTRANCE, currentTick);
        if (surfaceScoutStartTick < 0) surfaceScoutStartTick = currentTick;
    }

    void beginExploringCave(BlockPos entryPos, int currentTick) {
        beginExploringCave(entryPos, currentTick, false);
    }

    void beginExploringCave(BlockPos entryPos, int currentTick, boolean fromUndergroundDigging) {
        this.caveEntryPos = entryPos.toImmutable();
        this.caveEntryY = entryPos.getY();
        this.caveDeepestY = entryPos.getY();
        this.caveEnterTick = currentTick;
        this.lastNewSectorTick = currentTick;
        this.lastDeeperTick = currentTick;
        this.brokenInFromDigging = fromUndergroundDigging;
        setMode(Mode.EXPLORING_CAVE, currentTick);
    }

    boolean canBreakIntoCave(int currentTick) {
        return (currentTick - lastCaveExhaustedTick) >= 400;
    }

    // A cooldown alone lets the same wall win again when the next plan arrives.
    // A newly exposed lower passage need not wait for the full scouting cooldown.
    boolean readyForLead(BlockPos feet, int currentTick) {
        return exhaustedPocket == null || feet.getY() <= exhaustedPocket.getY() - 3
            || feet.getSquaredDistance(exhaustedPocket) >= (canBreakIntoCave(currentTick) ? 9 : 36);
    }

    // Count only search work, not time spent fighting, crafting or waiting for gear.
    // Nearby Y targets, replans, jumping in place and task handoffs are not progress.
    void trackSearchProgress(BlockPos feet, int confirmedCuts) {
        if (progressAnchor == null || confirmedCuts != progressCuts || feet.getSquaredDistance(progressAnchor) >= 4) {
            progressAnchor = feet.toImmutable();
            progressCuts = confirmedCuts;
            stalledSearchTicks = 0;
        } else {
            stalledSearchTicks++;
        }
    }

    boolean searchStalled() { return stalledSearchTicks >= 60; }
    boolean takeSearchBlockage() {
        if (stalledSearchTicks < 120) return false;
        // A later order may now have better gear. Keep the failed pocket retired,
        // but don't fail every subsequent order on its first tick.
        stalledSearchTicks = 0;
        return true;
    }

    boolean hasLavaLead(Perception sight, BlockPos feet, int tick) {
        return lava.available(sight, feet, tick);
    }

    boolean turnStairTowardSound(BlockPos feet, BlockPos end, double bearing, int tick) {
        if (tick - lastSoundTurn < 100 || (end.getX() - feet.getX()) * Math.cos(bearing)
                + (end.getZ() - feet.getZ()) * Math.sin(bearing) > -1) return false;
        lastSoundTurn = tick;
        return true;
    }

    static Direction branchDirection(Double bearing, Direction fallback) {
        if (bearing == null) return fallback;
        double x = Math.cos(bearing), z = Math.sin(bearing);
        if (Math.abs(x) > Math.abs(z)) return x > 0 ? Direction.EAST : Direction.WEST;
        return z > 0 ? Direction.SOUTH : Direction.NORTH;
    }

    // A partial plan that only walks back up our stairs is not a breakthrough.
    static boolean opensPassage(Pathfinder.Plan plan, BlockPos feet, BlockPos lead, int targetY) {
        if (plan.isEmpty()) return false;
        if (plan.complete()) return true;
        BlockPos end = plan.bestNode();
        int curGap = Math.abs(feet.getY() - targetY);
        int endGap = Math.abs(end.getY() - targetY);
        return end.getSquaredDistance(feet) >= 3 * 3 && end.getSquaredDistance(lead) < feet.getSquaredDistance(lead)
            && (curGap > 6 ? endGap <= curGap : endGap <= 22 && end.getY() <= feet.getY() + 2);
    }

    // Audio biases the next descending steps. It cannot satisfy a dig order, demand
    // a reversal into the previous tread, or authorize a cut or an unsafe landing.
    static Pathfinder.Goal stairGoal(BlockPos start, int targetY, Double bearing) {
        if (bearing == null) return Pathfinder.Goal.reachY(targetY);
        double dx = Math.cos(bearing), dz = Math.sin(bearing);
        return new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) { return y <= targetY; }
            public double heuristic(int x, int y, int z) {
                if (y <= targetY) return 0;
                double along = (x - start.getX()) * dx + (z - start.getZ()) * dz;
                return (y - targetY) * 42.0 + 8 * Math.max(0, 6 - along);
            }
        };
    }

    // Remember physical work by patch and layer, not by order id. An excursion or
    // a second staircase must not charge its unrelated cuts to the old gallery.
    private static final class Probe {
        final BlockPos origin;
        final Set<Direction> tried = EnumSet.noneOf(Direction.class);
        BlockPos waypoint;
        Direction heading;
        int initialCuts, legs;

        Probe(BlockPos feet, int targetY) {
            origin = new BlockPos(feet.getX(), targetY, feet.getZ());
        }

        boolean covers(BlockPos feet, int targetY) {
            return Math.abs(origin.getY() - targetY) <= 2 && origin.getSquaredDistance(feet) <= 20 * 20;
        }
    }

    void abandonProbeLeg() {
        if (probing != null) probing.waypoint = null;
    }

    BlockPos probeWaypoint(String target, int targetY, BlockPos feet, int cuts, Direction preferred, Perception sight) {
        int length = switch (target) {
            case "lava" -> targetY <= -51 ? 8 : 5;
            case "diamond" -> targetY <= -45 ? 7 : 0;
            case "iron" -> Math.abs(targetY - 16) <= 8 ? 7 : 0;
            case "coal" -> targetY >= 40 ? 7 : 0;
            default -> 0;
        };
        if (length == 0) return null;
        if (probing == null || !probing.covers(feet, targetY)) {
            abandonProbeLeg();
            probing = null;
            for (Probe probe : probes) {
                if (probe.covers(feet, targetY)) {
                    probing = probe;
                    break;
                }
            }
            if (probing == null) {
                if (probes.size() == 16) probes.removeFirst();
                probes.add(probing = new Probe(feet, targetY));
            }
        }
        Probe probe = probing;
        if (probe.waypoint != null) {
            if (feet.getSquaredDistance(probe.waypoint) > 2 && cuts - probe.initialCuts < length * 2) {
                return probe.waypoint;
            }
            probe.waypoint = null;
            probe.legs++;
        }
        if (probe.legs >= 2) return null;
        Direction direction = probe.heading == null ? preferred : probe.heading.rotateYClockwise();
        Direction best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < 4; i++, direction = direction.rotateYClockwise()) {
            if (probe.tried.contains(direction)) continue;
            BlockPos end = feet.offset(direction, length).withY(targetY);
            if (!LavaSearch.safeColumn(sight, feet.offset(direction)) || !LavaSearch.safeColumn(sight, end)) continue;
            int score = isVisitedOrUnreachable(end) ? -10 : 0;
            if (probe.heading != null && direction == probe.heading.getOpposite()) score -= 20;
            if (score > bestScore) {
                bestScore = score;
                best = direction;
            }
        }
        if (best == null) return null;
        probe.heading = best;
        probe.tried.add(best);
        probe.initialCuts = cuts;
        probe.waypoint = feet.offset(best, length).withY(targetY);
        return probe.waypoint;
    }

    BlockPos nearbyGlow(Perception sight, BlockPos feet, Set<BlockPos> skip, int tick) {
        BlockPos best = null;
        double bestSq = 28 * 28;
        for (var sample : sight.observedCaveLights()) {
            BlockPos light = sample.pos();
            double sq = feet.getSquaredDistance(light);
            if (sq <= 4.5 * 4.5 || sq > bestSq || skip.contains(light) || isVisitedOrUnreachable(light)) continue;
            if (!sample.recent(tick) || sq > sample.witness().getSquaredDistance(light)
                    || !Pathfinder.dry(sight.remembered(light)) || LavaSearch.explainedGlow(sight, light)) continue;
            // A ray may see the air above a tread. Apply the same gallery
            // check as an ordinary breakthrough when that tread is known.
            if (light.getY() == feet.getY() || light.getY() == feet.getY() + 1) {
                var stand = light.withY(feet.getY());
                if (plainReturn(sight, feet, stand, true)) continue;
            }
            best = light;
            bestSq = sq;
        }
        return best;
    }

    /** Transition cleanly from an exhausted/dead-end cave into deep manual digging without immediately re-entering the same pocket. */
    void finishCaveIntoDeepMine(BlockPos feet, int currentTick) {
        exhaustedPocket = feet.toImmutable();
        lastCaveExhaustedTick = currentTick;
        if (activeEntrance != null) markActiveEntranceExhausted(currentTick);
        // A failed approach is not a visit to every other shelf within sight.
        markFrontierUnreachable(activeFrontier);
        brokenInFromDigging = false;
        setMode(Mode.DEEP_BRANCH_MINE, currentTick);
    }

    boolean isBrokenInFromDigging() { return brokenInFromDigging; }

    boolean isNearExhaustedEntrance(BlockPos pos, double radius) {
        if (pos == null) return false;
        double rSq = radius * radius;
        for (Entrance e : entrances) {
            if (!e.exhausted) continue;
            double dx = e.pos.getX() - pos.getX();
            double dz = e.pos.getZ() - pos.getZ();
            if (dx * dx + dz * dz <= rSq && Math.abs(e.pos.getY() - pos.getY()) <= 18) {
                return true;
            }
        }
        return false;
    }

    /**
     * Completely seal off an exhausted shallow cave pocket (both around entry and around where exploration ended)
     * so its remaining edge cells never pull the player back down the same dead-end staircase.
     */
    void markCavePocketExhausted(Collection<Perception.CaveSight> sights, BlockPos feet, int currentTick) {
        BlockPos entryBeforeClear = caveEntryPos;
        exhaustedPocket = feet == null ? null : feet.toImmutable();
        markActiveEntranceExhausted(currentTick);
        if (feet != null) {
            boolean coveredFeet = false;
            for (Entrance e : entrances) {
                if (e.pos.getSquaredDistance(feet) <= 18.0 * 18.0) {
                    if (!e.exhausted) {
                        e.exhausted = true;
                        e.exhaustedTick = currentTick;
                    }
                    coveredFeet = true;
                }
            }
            if (!coveredFeet) {
                Entrance synthetic = new Entrance(feet, caveDeepestY, false, currentTick);
                synthetic.exhausted = true;
                synthetic.exhaustedTick = currentTick;
                entrances.add(synthetic);
            }
        }
        if (sights != null) {
            double sealSq = 16.0 * 16.0;
            for (Perception.CaveSight s : sights) {
                if ((feet != null && s.pos().getSquaredDistance(feet) <= sealSq)
                        || (entryBeforeClear != null && s.pos().getSquaredDistance(entryBeforeClear) <= sealSq)) {
                    visitedSectors.add(sectorKey(s.pos()));
                }
            }
        }
    }

    void markFrontierVisited(BlockPos pos) {
        if (pos == null) return;
        visitedSectors.add(sectorKey(pos));
        if (pos.equals(activeFrontier)) {
            activeFrontier = null;
            activeFrontierTicks = 0;
        }
    }

    void markActiveEntranceExhausted(int currentTick) {
        if (activeEntrance != null && !activeEntrance.exhausted) {
            activeEntrance.exhausted = true;
            activeEntrance.exhaustedTick = currentTick;
            exhaustedCaveCount++;
        } else if (caveEntryPos != null) {
            // Mark any entrance within 18m of where we entered as exhausted too
            boolean markedAny = false;
            for (Entrance e : entrances) {
                if (!e.exhausted && e.pos.getSquaredDistance(caveEntryPos) <= 18.0 * 18.0) {
                    e.exhausted = true;
                    e.exhaustedTick = currentTick;
                    markedAny = true;
                }
            }
            if (!markedAny && !isNearExhaustedEntrance(caveEntryPos, 18)) {
                Entrance synthetic = new Entrance(caveEntryPos, caveDeepestY, false, currentTick);
                synthetic.exhausted = true;
                synthetic.exhaustedTick = currentTick;
                entrances.add(synthetic);
            }
            exhaustedCaveCount++;
        }
        activeEntrance = null;
        lastCaveExhaustedTick = currentTick;
    }

    private void clearApproach() {
        dropOrigin = null;
        lowerPool = false;
        swim = null;
    }

    // Only the descent started for this approach may replace its old mouth.
    void startEntranceDrop(BlockPos feet) {
        if (mode == Mode.APPROACHING_ENTRANCE && activeEntrance != null)
            dropOrigin = feet.toImmutable();
    }

    boolean descendingToEntrance() {
        return mode == Mode.APPROACHING_ENTRANCE && activeEntrance != null && dropOrigin != null && !lowerPool;
    }

    boolean landedBelow(BlockPos feet, boolean dryGround, boolean swimming, int tick) {
        if (!descendingToEntrance()) return false;
        if (feet.getY() > dropOrigin.getY() - 3 || feet.getY() >= activeEntrance.pos.getY() - 2) {
            dropOrigin = null;
            return false;
        }
        if (dryGround) {
            beginExploringCave(feet, tick);
            return true;
        }
        // A pool can complete a waterfall or a clutch before the player
        // has reached a bank. Keep the lower search local until touchdown.
        if (swimming) lowerPool = true;
        else finishCaveIntoDeepMine(feet, tick);
        return false;
    }

    /** Shade can return at the old mouth. Check proximity to the selected
     * opening, including its height, after the player lands. */
    boolean atEntrance(BlockPos feet, boolean grounded) {
        return grounded && activeEntrance != null && !activeEntrance.exhausted
            && (feet.getSquaredDistance(activeEntrance.pos) <= 4.5 * 4.5
                || lowerPool && feet.getY() <= dropOrigin.getY() - 2);
    }

    // A swimmer can already be within range of the opening. The approach
    // still needs a place to land before it can return COMPLETE.
    static Pathfinder.Goal entranceGoal(BlockPos opening, Predicate<BlockPos> dry) {
        var vicinity = Pathfinder.Goal.near(opening, 2.8);
        return new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                return vicinity.isSatisfied(x, y, z) && dry.test(new BlockPos(x, y, z));
            }
            public double heuristic(int x, int y, int z) {
                return vicinity.heuristic(x, y, z);
            }
        };
    }

    private static boolean openWater(Perception sight, BlockPos p) {
        return WaterSearch.source(sight.getObserved(p)) && Pathfinder.dry(sight.getObserved(p.up()))
            && Pathfinder.dry(sight.getObserved(p.up(2)))
            && !sight.isNearKnownLava(p.getX(), p.getY(), p.getZ())
            && !Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ());
    }

    // Normal dry travel forbids swimming. Restrict this exception to a
    // swimmer who can see a complete, level surface route to a dry bank.
    Pathfinder.Plan swimToBank(Pathfinder paths, Perception sight, BlockPos feet, Predicate<BlockPos> avoid) {
        swim = null;
        BlockPos start = Pathfinder.dry(sight.getObserved(feet)) ? feet.down() : feet;
        if (mode != Mode.APPROACHING_ENTRANCE || activeEntrance == null || activeEntrance.exhausted
                || !openWater(sight, start) || avoid.test(start)) return null;
        var goal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                return safeTread(sight, new BlockPos(x, y, z));
            }
            public double heuristic(int x, int y, int z) {
                // One additional swim stroke toward the entrance can be
                // cheaper than landing on the wrong side of the channel.
                return lowerPool ? 0 : 18 * Math.hypot(activeEntrance.pos.getX() - x, activeEntrance.pos.getZ() - z);
            }
            public boolean allowsStep(Pathfinder.Step step) {
                var to = step.to();
                if (to.getManhattanDistance(start) > 6 || avoid.test(to)) return false;
                return switch (step.kind()) {
                    case SWIM -> to.getY() == start.getY() && openWater(sight, to);
                    case WALK, STEP_UP -> safeTread(sight, to);
                    default -> false;
                };
            }
            public boolean acceptsPartial(int x, int y, int z) { return false; }
        };
        var options = new Pathfinder.Options(false, false, false, false, false, true, 0, 0);
        var plan = paths.search(sight, null, start, goal, options);
        if (!plan.complete() || plan.isEmpty() || plan.steps().size() > 6) return null;
        swim = plan;
        return plan;
    }

    boolean swimming(Pathfinder.Plan path) { return swim != null && swim == path; }

    boolean clearSwim(Perception sight, BlockPos feet, Predicate<BlockPos> avoid) {
        if (swim == null || !safeTread(sight, swim.bestNode()) || avoid.test(swim.bestNode())) return false;
        boolean onLane = feet.equals(swim.bestNode()) || feet.down().equals(swim.bestNode());
        for (var step : swim.steps()) {
            var water = step.from();
            if (avoid.test(water) || !openWater(sight, water)) return false;
            if (feet.equals(water) || feet.down().equals(water)) onLane = true;
        }
        return onLane;
    }

    private static boolean safeTread(Perception sight, BlockPos p) {
        return LavaSurvey.tread(sight, p) && LavaSearch.safeColumn(sight, p)
            && !Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ());
    }

    // One sky-lit column at the top of a stair can still be a hole in the
    // ceiling. Check that the player can walk onward from the outside tread.
    private static boolean roomOutside(Perception sight, BlockPos p, BlockPos from) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos beyond = p.offset(side);
            if (!beyond.equals(from) && safeTread(sight, beyond)) return true;
        }
        return false;
    }

    /** The shallow verdict retires the current search. A different cave
     * must actually reduce the remaining depth gap. A higher requested
     * layer may instead use a known walk back outside. Neither permits
     * excavation on the strength of a shadow or a remembered entry. */
    Pathfinder.Plan departure(Perception sight, BlockPos feet, String purpose, int targetY, int tick,
                               Predicate<BlockPos> avoid) {
        if (feet.getY() < 54 || exhaustedCaveCount >= 2 || SurfaceSurvey.lava(purpose)
                || brokenInFromDigging || !safeTread(sight, feet)) return null;
        int gap = Math.abs(feet.getY() - targetY);
        if (gap < 3) return null;
        boolean higher = targetY > feet.getY() + 4;
        if (higher ? lastOutside == null : entrances.isEmpty()) return null;

        var walks = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, 32, Set.of(),
            (from, to) -> safeTread(sight, to) && !avoid.test(to));
        BlockPos destination = null;
        Entrance next = null;
        if (higher) {
            var walk = walks.get(lastOutside);
            if (walk != null && walk.distance() > 0 && Math.abs(lastOutside.getY() - targetY) <= gap - 3
                    && roomOutside(sight, lastOutside, walk.from())) destination = lastOutside;
        } else {
            int best = 0;
            for (var candidate : entrances) {
                if (candidate == activeEntrance || candidate.exhausted || isVisitedOrUnreachable(candidate.pos)) continue;
                BlockPos stand = observedTread(sight, candidate.pos);
                if (stand == null || !walks.containsKey(stand)) continue;
                int gain = gap - Math.abs(stand.getY() - targetY);
                // Discount a long climb for a marginal depth improvement.
                // Compare at most five dry strides per saved stair cut.
                int value = 5 * gain - walks.get(stand).distance();
                if (gain < 3 || stand.getY() > caveDeepestY - 3 || value <= best) continue;
                best = value;
                next = candidate;
                destination = stand;
            }
        }
        if (destination == null) return null;
        var path = PortalWorksite.path(walks, destination);
        // Keep the new entrance out of a broad rejection of the old one.
        if (higher) markCavePocketExhausted(sight.observedCaveSights(), feet, tick);
        else if (activeEntrance != null) markActiveEntranceExhausted(tick);
        setMode(Mode.EXITING_SHALLOW_CAVE, tick);
        departure = new Departure(path, next, purpose, targetY, tick + 300);
        return path;
    }

    /** A displaced route, changed request or failed walk releases the
     * detour. The original search can then continue from actual footing. */
    Mode advanceDeparture(Perception sight, BlockPos feet, String purpose, int targetY, int tick,
                          Pathfinder.Plan path, boolean grounded, boolean openSky, boolean failed) {
        var leg = departure;
        if (leg == null || leg.path() != path || !leg.purpose().equals(purpose) || leg.targetY() != targetY
                || failed || tick >= leg.until() || !safeTread(sight, path.bestNode())) {
            finishCaveIntoDeepMine(feet, tick);
        } else if (grounded && feet.equals(path.bestNode())) {
            if (leg.entrance() != null) {
                activeEntrance = leg.entrance();
                beginExploringCave(feet, tick);
            } else if (openSky && roomOutside(sight, feet, path.steps().getLast().from())) {
                resumeSurfaceScout(tick);
            } else finishCaveIntoDeepMine(feet, tick);
        }
        return mode;
    }

    void markFrontierUnreachable(BlockPos pos) {
        if (pos == null) return;
        unreachableFrontiers.add(sectorKey(pos));
        if (pos.equals(activeFrontier)) {
            activeFrontier = null;
            activeFrontierTicks = 0;
        }
    }

    boolean isVisitedOrUnreachable(BlockPos pos) {
        long sk = sectorKey(pos);
        return visitedSectors.contains(sk) || unreachableFrontiers.contains(sk);
    }

    void setActiveFrontier(BlockPos frontier) {
        this.activeFrontier = frontier == null ? null : frontier.toImmutable();
        this.activeFrontierTicks = 0;
    }

    int incrementFrontierTicks() {
        return ++activeFrontierTicks;
    }

    // A sight is air in front of rock. A wall face, ceiling or water column
    // alone does not give the navigator a destination.
    BlockPos observedTread(Perception perception, BlockPos pos) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        BlockState cell = perception.getObserved(pos);
        if (!Perception.isPassable(cell) || !cell.getFluidState().isEmpty()) return null;
        for (int drop = 0; drop <= 4; drop++) {
            BlockState below = perception.getObserved(x, y - drop - 1, z);
            if (below == null || !below.getFluidState().isEmpty()) return null;
            if (Perception.isSolidSupport(below)) {
                BlockState head = perception.getObserved(x, y - drop + 1, z);
                if (head != null && (!Perception.isPassable(head) || !head.getFluidState().isEmpty())) return null;
                BlockPos stand = pos.down(drop);
                if (isVisitedOrUnreachable(stand) || perception.isNearKnownLava(x, y - drop, z)) return null;
                return stand;
            }
            if (!Perception.isPassable(below)) return null;
        }
        return null;
    }

    BlockPos selectBestCaveFrontier(Perception perception, BlockPos playerFeet, float playerYawDeg, int targetOreY,
                                    Double audioBearingRad, BlockPos caveLightPos, int tick) {
        return chooseTread(perception.observedCaveSights(), perception, playerFeet, playerYawDeg, targetOreY,
            audioBearingRad, caveLightPos, brokenInFromDigging ? tick : -1);
    }

    BlockPos breakthrough(Collection<Perception.CaveSight> sights, Perception perception, BlockPos feet,
                          float yaw, int targetY, int tick) {
        return chooseTread(sights, perception, feet, yaw, targetY, null, null, tick);
    }

    // Looking back to throw away rubble can put our own two-high gallery
    // in the cave index. Leave an ongoing probe for a real opening, not
    // another glimpse down its level approach.
    private boolean plainReturn(Perception sight, BlockPos feet, BlockPos stand, boolean light) {
        if (stand.getY() != feet.getY()) return false;
        int dx = stand.getX() - feet.getX(), dz = stand.getZ() - feet.getZ();
        int behind = Math.abs(dx) + Math.abs(dz);
        if (behind < 3 || dx != 0 && dz != 0) return false;
        Direction heading = dx == 0 ? (dz < 0 ? Direction.SOUTH : Direction.NORTH)
            : dx < 0 ? Direction.EAST : Direction.WEST;
        boolean probingAhead = probing != null && probing.waypoint != null && probing.heading == heading;
        // A probe can finish before the next dispatch. Only call this a
        // return if the old pocket lies on the actual walk back to the sight.
        if (!probingAhead && (exhaustedPocket == null || feet.equals(exhaustedPocket)
                || feet.getManhattanDistance(exhaustedPocket) + stand.getManhattanDistance(exhaustedPocket) != behind))
            return false;
        for (int i = 1; i <= behind; i++) {
            var p = feet.offset(heading, -i);
            var roof = sight.getObserved(p.up(2));
            // A fresh unknown glow deserves a look. Suppress it only for
            // a confirmed two-high passage, never on a guess about the roof.
            if ((light || !probingAhead) && (!LavaSurvey.tread(sight, p) || !Perception.isSolidSupport(roof)))
                return false;
            if (Pathfinder.dry(roof)
                    || LavaSurvey.tread(sight, p.offset(heading.rotateYClockwise()))
                    || LavaSurvey.tread(sight, p.offset(heading.rotateYCounterclockwise()))) return false;
        }
        return true;
    }

    private BlockPos chooseTread(Collection<Perception.CaveSight> sights, Perception perception, BlockPos playerFeet,
                                 float playerYawDeg, int targetOreY, Double audioBearingRad, BlockPos caveLightPos,
                                 int diggingTick) {
        List<FrontierCandidate> cands = new ArrayList<>();
        for (Perception.CaveSight s : sights) {
            BlockPos pos = s.pos();
            if (isVisitedOrUnreachable(pos)) continue;
            double dSq = pos.getSquaredDistance(playerFeet);
            if (dSq < 3.0 * 3.0 || dSq > MAX_FRONTIER_DIST * MAX_FRONTIER_DIST) continue;
            if (diggingTick >= 0 && (dSq > 24 * 24 || diggingTick - s.tick() > 240)) continue;
            // Must be cave/underground air or ravine drop (not bright flat surface hills!)
            if (s.skyLight() > 11 && !s.ravineLike() && pos.getY() >= playerFeet.getY() - 3) continue;

            BlockPos stand = observedTread(perception, pos);
            if (stand == null) continue;
            if (diggingTick >= 0 || brokenInFromDigging) {
                if (!s.ravineLike() && diggingTick >= 0 && plainReturn(perception, playerFeet, stand, false)) continue;
                if (exhaustedPocket != null && s.tick() <= lastCaveExhaustedTick
                        && stand.getSquaredDistance(exhaustedPocket) < 6 * 6) continue;
                int gap = Math.abs(playerFeet.getY() - targetOreY);
                int remaining = Math.abs(stand.getY() - targetOreY);
                if (diggingTick >= 0) {
                    // Breaking into a cave while descending or branch-mining:
                    // reject climbing back up stale stairwell shelves, but always enter
                    // genuine descending or ore-depth caves instead of digging past them.
                    if (gap > 6 ? remaining > gap - 1 : remaining > 22) continue;
                } else {
                    // Already exploring a cave we broke into: follow its full connected
                    // passages across ore-bearing strata instead of quitting at +-6 blocks.
                    if (gap > 12 ? remaining > gap + 4 : remaining > 28) continue;
                }
            }
            cands.add(new FrontierCandidate(stand, s.skyLight(), true, false, s.ravineLike()));
        }
        return scoreBestFrontier(cands, playerFeet, playerYawDeg, targetOreY, audioBearingRad, caveLightPos);
    }

    /** Pure, unit-testable frontier scorer prioritizing deeper unvisited cave passages! */
    static BlockPos scoreBestFrontier(List<FrontierCandidate> candidates, BlockPos playerFeet,
                                      float playerYawDeg, int targetOreY) {
        return scoreBestFrontier(candidates, playerFeet, playerYawDeg, targetOreY, null, null);
    }

    /** Pure, unit-testable frontier scorer that also steers toward visible distant cave lights & lava audio cues. */
    static BlockPos scoreBestFrontier(List<FrontierCandidate> candidates, BlockPos playerFeet,
                                      float playerYawDeg, int targetOreY,
                                      Double audioBearingRad, BlockPos caveLightPos) {
        if (candidates == null || candidates.isEmpty()) return null;
        double yawRad = Math.toRadians(playerYawDeg + 90.0);
        double hx = Math.cos(yawRad);
        double hz = Math.sin(yawRad);
        double playerToLightDist = caveLightPos != null
            ? Math.sqrt(playerFeet.getSquaredDistance(caveLightPos)) : 0.0;
        double lx = caveLightPos != null ? (caveLightPos.getX() - playerFeet.getX()) : 0.0;
        double lz = caveLightPos != null ? (caveLightPos.getZ() - playerFeet.getZ()) : 0.0;
        double lHoriz = Math.hypot(lx, lz);

        BlockPos best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (FrontierCandidate c : candidates) {
            if (c.nearHazard() || !c.hasSolidFloor()) continue;
            BlockPos p = c.pos();
            double dx = p.getX() - playerFeet.getX();
            double dy = p.getY() - playerFeet.getY();
            double dz = p.getZ() - playerFeet.getZ();
            double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dist < 2.5) continue;
            // While still far above our target ore depth, do not chase upward cave shelves/overhangs
            // unless we are following an actual visible cave light source higher up.
            boolean allowUpwardForLight = caveLightPos != null && caveLightPos.getY() > playerFeet.getY() + 2;
            if (!allowUpwardForLight && playerFeet.getY() > targetOreY + 14 && dy > 4) continue;

            // Reward closing the depth gap, not overshooting it into an unrelated chasm.
            double depthWeight = playerFeet.getY() > targetOreY + 4 ? 3.8 : 1.6;
            double score = -Math.abs(p.getY() - targetOreY) * depthWeight;
            if (c.skyLight() == 0) score += 12.0;          // Genuine dark interior cave passage
            else if (c.skyLight() <= 6) score += 6.0;
            if (c.ravineLike()) score += 10.0;
            if (p.getY() <= targetOreY + 14) score += 14.0;// Already entering prime ore strata!

            // Smooth forward flow along tunnels (avoids ping-ponging)
            double horiz = Math.hypot(dx, dz);
            if (horiz > 0.5) {
                double dot = (dx * hx + dz * hz) / horiz;
                score += dot * 4.5;
                if (caveLightPos != null && lHoriz > 1.0) {
                    double dotLight = (dx * lx + dz * lz) / (horiz * lHoriz);
                    score += dotLight * 28.0;
                }
                if (audioBearingRad != null) {
                    double ax = Math.cos(audioBearingRad);
                    double az = Math.sin(audioBearingRad);
                    double dotAudio = (dx * ax + dz * az) / horiz;
                    score += dotAudio * 18.0;
                }
            }
            if (caveLightPos != null) {
                double candToLightDist = Math.sqrt(p.getSquaredDistance(caveLightPos));
                score += Math.max(-10.0, (playerToLightDist - candToLightDist) * 1.4);
            }
            score -= dist * 0.55;

            if (score > bestScore) {
                bestScore = score;
                best = p;
            }
        }
        return best;
    }

    /**
     * Pure, unit-testable verdict deciding whether an explored cave should continue,
     * be left as a shallow dead-end to scout for bigger caves/ravines, or transition
     * to deep underground branch mining because we are already deep underground!
     */
    static CaveVerdict classifyCaveVerdict(int currentY, int deepestY, int targetOreY,
                                           boolean hasUnvisitedFrontier,
                                           int ticksSinceNewSector, int ticksSinceDeeper,
                                           boolean hasVisibleTargetOre) {
        return classifyCaveVerdict(currentY, deepestY, targetOreY, hasUnvisitedFrontier,
            ticksSinceNewSector, ticksSinceDeeper, hasVisibleTargetOre, false);
    }

    static CaveVerdict classifyCaveVerdict(int currentY, int deepestY, int targetOreY,
                                           boolean hasUnvisitedFrontier,
                                           int ticksSinceNewSector, int ticksSinceDeeper,
                                           boolean hasVisibleTargetOre, boolean hasVisibleCaveLight) {
        if (hasVisibleTargetOre || (hasUnvisitedFrontier && hasVisibleCaveLight)) return CaveVerdict.CONTINUE_EXPLORING;
        int deepThreshold = targetOreY <= -20 ? -18 : 26;
        // Hard cap on lingering in a shallow horizontal cave pocket without descending deeper:
        // if we are still far above target depth and haven't gone a single block deeper in ~25s,
        // stop chasing horizontal ledges and either exit to scout or dig down!
        if (deepestY > deepThreshold && currentY > targetOreY + 18 && ticksSinceDeeper >= 500) {
            return CaveVerdict.EXIT_SHALLOW_CAVE;
        }
        if (hasUnvisitedFrontier && ticksSinceNewSector < 260) {
            return CaveVerdict.CONTINUE_EXPLORING;
        }
        // Still actively descending into deeper passages? Keep going!
        if (hasUnvisitedFrontier && ticksSinceDeeper < 220) {
            return CaveVerdict.CONTINUE_EXPLORING;
        }
        // Frontier exhausted or stalled inside this cave: check whether this cave actually got deep!
        if (deepestY <= deepThreshold || currentY <= deepThreshold) {
            return CaveVerdict.TRANSITION_DEEP_MINE;
        }
        return CaveVerdict.EXIT_SHALLOW_CAVE;
    }

    CaveVerdict evaluateCurrentCave(int currentY, int targetOreY, boolean hasUnvisitedFrontier,
                                    boolean hasVisibleTargetOre, int currentTick) {
        return evaluateCurrentCave(currentY, targetOreY, hasUnvisitedFrontier, hasVisibleTargetOre, false, currentTick);
    }

    CaveVerdict evaluateCurrentCave(int currentY, int targetOreY, boolean hasUnvisitedFrontier,
                                    boolean hasVisibleTargetOre, boolean hasVisibleCaveLight, int currentTick) {
        int sinceSector = lastNewSectorTick < 0 ? 0 : Math.max(0, currentTick - lastNewSectorTick);
        int sinceDeeper = lastDeeperTick < 0 ? 0 : Math.max(0, currentTick - lastDeeperTick);
        CaveVerdict v = classifyCaveVerdict(currentY, caveDeepestY, targetOreY, hasUnvisitedFrontier,
            sinceSector, sinceDeeper, hasVisibleTargetOre, hasVisibleCaveLight);
        // When we broke into an underground cave while already digging down, resume manual digging
        // right from our new location inside the cave instead of climbing all the way back to the surface!
        if (v == CaveVerdict.EXIT_SHALLOW_CAVE && brokenInFromDigging) {
            return CaveVerdict.TRANSITION_DEEP_MINE;
        }
        return v;
    }

    /** True if surface scouting has gone long enough without spotting any unexhausted cave/ravine to start digging down. */
    boolean surfaceScoutTimedOut(int currentTick, int maxScoutTicks) {
        if (surfaceScoutStartTick < 0) {
            surfaceScoutStartTick = currentTick;
            return false;
        }
        return (currentTick - surfaceScoutStartTick) >= maxScoutTicks;
    }

    int countUnexploredEntrances() {
        int c = 0;
        for (Entrance e : entrances) if (!e.exhausted && !isVisitedOrUnreachable(e.pos)) c++;
        return c;
    }

    int countUnvisitedFrontiers(Perception perception, BlockPos playerFeet) {
        return countNearbyUnvisitedFrontiers(perception, playerFeet, MAX_FRONTIER_DIST);
    }

    int countNearbyUnvisitedFrontiers(Perception perception, BlockPos playerFeet, double maxDist) {
        double maxSq = maxDist * maxDist;
        int c = 0;
        for (Perception.CaveSight s : perception.observedCaveSights()) {
            if (s.pos().getSquaredDistance(playerFeet) <= maxSq && !isVisitedOrUnreachable(s.pos())
                    && observedTread(perception, s.pos()) != null) {
                c++;
            }
        }
        return c;
    }

    int deepestObservedCaveY(Perception perception) {
        int min = caveDeepestY;
        for (Perception.CaveSight s : perception.observedCaveSights()) {
            if (s.minFloorY() < min) min = s.minFloorY();
        }
        return min;
    }
}
