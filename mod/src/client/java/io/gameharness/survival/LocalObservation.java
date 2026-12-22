package io.gameharness.survival;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Function;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Optional observations during gaps between orders. Cleared on every visit
 * boundary. Neither a timer nor a fresh order id makes a view new. */
final class LocalObservation {
    static final int LOOK_TICKS = 24;
    private static final int MAX_VIEWS = 64;

    record Site(BlockPos pad, BlockPos focus, int frame, boolean lit, Block material) {}

    private final Set<Site> sites = new HashSet<>();
    private final Set<BlockPos> passages = new HashSet<>();
    private BlockPos passage;
    private BlockPos lastScout;
    private int nextPassageCheck;
    private int siteLooks;
    private int visitStart = -1;
    static final String EXITS = "seek:Nearby exits";
    static final String FOOTING = "seek:Check footing";
    final ExitWalk exits = new ExitWalk();

    void clear() {
        visitStart = -1;
        exits.reset();
        sites.clear();
        passages.clear();
        passage = lastScout = null;
        nextPassageCheck = siteLooks = 0;
    }

    boolean inspect(Site site) {
        if (site == null || sites.size() >= MAX_VIEWS) return false;
        // A missing observation cannot invalidate a previously seen cell.
        if (site.material() == null && sites.stream().anyMatch(old -> old.pad().equals(site.pad())
                && old.focus().equals(site.focus()) && old.frame() == site.frame() && old.lit() == site.lit())) return false;
        if (!sites.add(site)) return false;
        siteLooks = LOOK_TICKS;
        return true;
    }

    boolean takeSiteLook() {
        if (siteLooks == 0) return false;
        siteLooks--;
        return true;
    }

    boolean checkPassages(int tick) {
        if (tick < nextPassageCheck || passages.size() >= MAX_VIEWS) return false;
        nextPassageCheck = tick + 20;
        return true;
    }

    boolean inspectPassage(BlockPos focus) {
        if (focus == null || passages.size() >= MAX_VIEWS || passages.stream().anyMatch(old -> old.getSquaredDistance(focus) < 9))
            return false;
        passage = focus.toImmutable();
        passages.add(passage);
        return true;
    }

    BlockPos passage() { return passage; }

    boolean scout(BlockPos feet, boolean knownSite) {
        return !knownSite && (lastScout == null || feet.getSquaredDistance(lastScout) >= 16 * 16);
    }

    static boolean keepBank(PortalCaster.Quote price) {
        return price != null && (price.validSite() || price.inProgress() || PortalOptions.startable(price));
    }

    void endScout(BlockPos feet) { lastScout = feet.toImmutable(); }

    void beginTick(int tick) {
        if (visitStart < 0) visitStart = tick;
    }

    // Permission to approach only. Old treads cannot authorize a cut.
    // Every cell needed for this connection must belong to this visit.
    boolean canApproachMasonry(Perception sight, BlockPos feet, Predicate<BlockPos> allowed) {
        if (visitStart < 0) return false;
        Function<BlockPos, BlockState> read = p -> sight.witnessedSince(p, visitStart) ? sight.remembered(p) : null;
        Predicate<BlockPos> safe = p -> allowed.test(p) && LavaSearch.safeColumn(sight, p);
        if (!safe.test(feet) || !RoomTrail.floor(read.apply(feet.down()))
                || !Pathfinder.dry(read.apply(feet)) || !Pathfinder.dry(read.apply(feet.up()))) return false;
        Predicate<BlockPos> clue = p -> p.getSquaredDistance(feet) <= 24 * 24 && RoomTrail.clue(read.apply(p));
        Predicate<BlockPos> atMasonry = p -> {
            if (clue.test(p.down())) return true;
            for (var side : Direction.Type.HORIZONTAL) {
                var q = p.offset(side);
                if (clue.test(q) || clue.test(q.up())) return true;
            }
            return false;
        };
        return atMasonry.test(feet) || new RoomTrail().approach(feet, read, safe, atMasonry) != null;
    }

    // A resumed survey cannot rely on stale or combat-only terrain, even
    // when the same coordinates had been visited in a previous dimension.
    static boolean witnessedMasonry(Perception sight, BlockPos feet, int since) {
        for (var p : BlockPos.iterate(feet.add(-3, -2, -3), feet.add(3, 2, 3))) {
            if (feet.getSquaredDistance(p) <= 9 && sight.witnessedSince(p, since)
                    && RoomTrail.clue(sight.remembered(p))) return true;
        }
        return false;
    }

    static TaskRunner.Task bindMasonry(TaskRunner.Task requested, Perception sight, BlockPos feet, int since) {
        if (!StrongholdRooms.authorized(requested) || !witnessedMasonry(sight, feet, since)) return null;
        if ("portal_room".equals(requested.target()) || "portal_room:probe".equals(requested.target())) return requested;
        if (!"portal_room:roof".equals(requested.target())) return null;
        if (StrongholdRoof.witnessed(sight, feet, since)) return requested;
        // Bind once. An ordinary sighting later in this walk cannot restore
        // the missing roof permission, even if the same job is resumed.
        return new TaskRunner.Task(requested.id(), requested.kind(), "portal_room", requested.count(),
            null, requested.safeMode(), requested.source(), requested.prerequisite());
    }

    /** A one-shot opening or fallback walk. Each leg ends at a new
     * sight line. A visible head gap alone never supplies a landing. */
    static final class ExitWalk {
        private final LinkedHashSet<BlockPos> visited = new LinkedHashSet<>();
        private Pathfinder.Plan leg;
        private String owner;
        private int spent;

        void reset() {
            visited.clear();
            owner = null;
            spent = 0;
            leg = null;
        }

        boolean owns(Pathfinder.Plan plan) { return leg != null && leg == plan; }

        void start(String id, Pathfinder.Plan plan) {
            if (!id.equals(owner)) {
                owner = id;
                spent = 0;
            }
            leg = plan;
            spent += plan.steps().size();
            for (var step : plan.steps()) visited.add(step.from());
            visited.add(plan.bestNode());
            while (visited.size() > MAX_VIEWS * 2) visited.removeFirst();
        }

        static boolean tread(Perception sight, BlockPos p) {
            return FastSites.dry(sight.remembered(p.down()), sight.remembered(p), sight.remembered(p.up()))
                && LavaSearch.safeColumn(sight, p);
        }

        Pathfinder.Plan find(String id, Perception sight, Pathfinder paths, BlockPos from, Vec3d look,
                             int budget, Predicate<BlockPos> allowed) {
            int reach = Math.min(6, budget - (id.equals(owner) ? spent : 0));
            if (reach <= 0 || !tread(sight, from) || !allowed.test(from)) return null;
            var goal = new Pathfinder.Goal() {
                public boolean isSatisfied(int x, int y, int z) {
                    var p = new BlockPos(x, y, z);
                    // A known junction can connect to an unvisited side
                    // passage. Do not count the junction itself twice.
                    if (p.equals(from) || visited.contains(p)) return false;
                    for (var side : Direction.Type.HORIZONTAL) {
                        var next = p.offset(side);
                        var body = sight.getObserved(next);
                        var head = sight.getObserved(next.up());
                        if ((body == null || body.isAir()) && (head == null || head.isAir())
                                && (body == null || head == null || sight.getObserved(next.down()) == null))
                            return true;
                    }
                    return false;
                }

                public double heuristic(int x, int y, int z) {
                    double along = (x - from.getX()) * look.x + (z - from.getZ()) * look.z;
                    return Math.max(0, reach - along);
                }

                public boolean allowsStep(Pathfinder.Step step) {
                    var p = step.to();
                    var a = step.from();
                    if (p.getSquaredDistance(from) > 2 * reach * reach
                            || !allowed.test(p) || !tread(sight, p)
                            || !step.toBreak().isEmpty() || !step.toPlace().isEmpty()) return false;
                    // A step down must be reversible, including jump clearance.
                    return switch (step.kind()) {
                        case WALK -> true;
                        case STEP_UP -> Pathfinder.dry(sight.remembered(a.up(2)));
                        case DROP -> a.getY() - p.getY() == 1 && Pathfinder.dry(sight.remembered(p.up(2)));
                        default -> false;
                    };
                }
            };
            var plan = paths.search(sight, null, from, goal,
                new Pathfinder.Options(false, false, false, false, false, true, 1, 0));
            return plan.complete() && !plan.isEmpty() && plan.steps().size() <= reach ? plan : null;
        }
    }
}
