package io.gameharness.survival;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.util.math.BlockPos;

/** A physical job can survive the failure of its current method. This
 * controller owns the job while the planner is away. It cannot grant an
 * attack, a new quantity, digging, construction or inventory manipulation. */
final class StandingWork {
    record Grant(String job, int radius, int ticks) {
        Grant {
            if (job == null || job.isBlank() || radius < 1 || radius > 24 || ticks < 1 || ticks > 1200)
                throw new IllegalArgumentException();
        }
    }

    private static int number(JsonObject o, String key) {
        var n = o.getAsJsonPrimitive(key);
        if (!n.isNumber()) throw new IllegalArgumentException();
        return n.getAsBigDecimal().intValueExact();
    }

    static boolean supports(TaskKind kind) {
        return switch (kind) {
            case EXPLORE, EXPLORE_CAVE, NAVIGATE, GATHER_WOOD, MINE_STONE,
                 MINE_ORE, GATHER_FLINT, SEARCH_ROOMS, HUNT_ENTITY, COLLECT_DROPS -> true;
            default -> false;
        };
    }

    static List<Grant> parse(JsonElement value, List<Task> tasks, boolean disabled) {
        if (value == null) return List.of();
        if (!value.isJsonArray() || value.getAsJsonArray().size() > tasks.size()) throw new IllegalArgumentException();
        var grants = new ArrayList<Grant>();
        var seen = new HashSet<String>();
        for (var entry : value.getAsJsonArray()) {
            var obj = entry.getAsJsonObject();
            if (disabled || !obj.keySet().equals(Set.of("job","radius","ticks","cuts","placements"))
                    || !obj.getAsJsonPrimitive("job").isString() || number(obj,"cuts") != 0
                    || number(obj,"placements") != 0) throw new IllegalArgumentException();
            String job = obj.get("job").getAsString();
            if (!seen.add(job) || tasks.stream().noneMatch(t -> job.equals(t.id()) && supports(t.kind())
                    && "model".equals(t.source()))) throw new IllegalArgumentException();
            grants.add(new Grant(job, number(obj,"radius"), number(obj,"ticks")));
        }
        return List.copyOf(grants);
    }

    record End(String outcome, String detail) {}
    enum Phase { EVALUATING, MOVING, OBSERVING, INTERRUPTED, EXHAUSTED }
    enum Method { RECOVER_DROP, REACH, RETURN_TO_VIEW, APPROACH_SOURCE, INSPECT }
    record Option(Method method, BlockPos at, Pathfinder.Plan path, ViewpointWalk.Result view, int entity,
                  BlockPos source) {
        Option(Method method, BlockPos at, Pathfinder.Plan path, ViewpointWalk.Result view, int entity) {
            this(method, at, path, view, entity, null);
        }
    }
    interface Opportunities {
        Option choose(Session goal);
        boolean valid(Session goal, Option option);
    }

    static final class Session {
        final Grant grant;
        final Task work;
        final BlockPos origin;
        final int start;
        final End original;
        private final Set<BlockPos> tried = new HashSet<>();
        Option current;
        boolean prepared;
        BlockPos lastView;
        Phase phase = Phase.EVALUATING;
        String reason;
        int attempts, arrived = -1, issued, advanced;
        private double best;
        private int reached;
        private final Set<List<BlockPos>> rejectedRoutes = new HashSet<>();

        Session(Grant grant, Task work, BlockPos origin, int tick, End original) {
            this.grant = grant;
            this.work = work;
            this.origin = origin;
            this.start = tick;
            this.original = original;
            reason = original.outcome;
        }

        boolean contains(BlockPos p) {
            return p.getSquaredDistance(origin) <= grant.radius * grant.radius;
        }

        boolean accepts(BlockPos p) { return contains(p) && !tried.contains(p); }

        void reject(String why) {
            if (current != null) {
                if (current.method == Method.REACH && arrived < 0)
                    rejectedRoutes.add(current.path.steps().stream().map(Pathfinder.Step::to).toList());
                else tried.add(current.at);
            }
            current = null;
            phase = Phase.EVALUATING;
            reason = why;
        }

        void exhaust(String why) {
            current = null;
            phase = Phase.EXHAUSTED;
            reason = why;
        }

        boolean choose(Opportunities options, BlockPos feet, int tick) {
            if (phase == Phase.EXHAUSTED) return false;
            if (tick - start >= grant.ticks || !contains(feet)) {
                exhaust("scope ended");
                return false;
            }
            if (current != null && !options.valid(this, current)) reject("live evidence changed");
            if (current != null) return true;
            var option = options.choose(this);
            if (option == null || !canUse(option) || !options.valid(this, option)) {
                exhaust("no fresh supported approach: " + reason);
                return false;
            }
            current = option;
            arrived = -1;
            advanced = issued = tick;
            reached = 0;
            best = Double.POSITIVE_INFINITY;
            attempts++;
            phase = Phase.MOVING;
            reason = option.method.name().toLowerCase(java.util.Locale.ROOT);
            return true;
        }

        boolean canUse(Option option) {
            if (!accepts(option.at) || (option.source != null && !contains(option.source))) return false;
            var path = option.path;
            if (path == null || !path.complete() || path.isEmpty() || !option.at.equals(path.bestNode())) return false;
            if (!rejectedRoutes.isEmpty() && rejectedRoutes.contains(path.steps().stream().map(Pathfinder.Step::to).toList()))
                return false;
            for (var step : path.steps()) {
                if (!contains(step.from()) || !contains(step.to()) || !step.toPlace().isEmpty()
                        || !step.toBreak().isEmpty() || switch (step.kind()) {
                            case WALK, STEP_UP, DROP -> false;
                            default -> true;
                        }) return false;
            }
            return true;
        }

        boolean stalled(int tick, net.minecraft.util.math.Vec3d pos, boolean grounded) {
            if (current == null) return true;
            var steps = current.path.steps();
            // Count physical arrivals in order. A valid detour can initially
            // take us farther from the destination for many seconds.
            while (reached < steps.size() && RouteExecutor.reached(pos, grounded, steps.get(reached),
                    false, reached + 1 == steps.size())) {
                reached++;
                best = Double.POSITIVE_INFINITY;
                advanced = tick;
            }
            if (reached == steps.size()) return false;
            double remaining = pos.distanceTo(net.minecraft.util.math.Vec3d.ofBottomCenter(steps.get(reached).to()));
            if (remaining < best - .12) {
                best = remaining;
                advanced = tick;
            }
            return tick - advanced > 24;
        }

        JsonObject snapshot(int now) {
            var out = new JsonObject();
            out.addProperty("job", work.id());
            out.addProperty("radius", grant.radius);
            out.addProperty("ticksLeft", Math.max(0, grant.ticks - (now - start)));
            out.addProperty("phase", phase.name().toLowerCase(java.util.Locale.ROOT));
            out.addProperty("reason", reason);
            out.addProperty("attempts", attempts);
            return out;
        }
    }

    static boolean hasIndependentWork(Task current, Iterable<Task> tail) {
        String parent = current.id();
        for (var job : tail) {
            if (!parent.equals(job.prerequisite())) return true;
            parent = job.id();
        }
        return false;
    }

    private final Map<String, Grant> grants = new HashMap<>();
    private Session session;
    final ViewpointWalk views = new ViewpointWalk();
    int visitStart = -1;

    void reset() {
        grants.clear();
        session = null;
        views.reset();
        visitStart = -1;
    }

    void admit(List<Grant> proposals, OrderLedger.Change change, Iterable<Task> queue) {
        if (!change.admission().accepted()) return;
        var live = new HashSet<String>();
        for (var job : queue) live.add(job.id());
        if (change.retained() != null) live.add(change.retained().id());
        // The ledger removes unstarted children when a prerequisite fails.
        // Never carry those stale permissions into a future proposal.
        grants.keySet().retainAll(live);
        if (session != null && change.replacing() && change.retained() != session.work)
            session = null;
        for (var grant : proposals) {
            if (live.contains(grant.job) && change.admission().dispositions().stream().anyMatch(d ->
                    grant.job.equals(d.id()) && "waiting".equals(d.status()) && grant.job.equals(d.workId())))
                grants.putIfAbsent(grant.job, grant);
        }
    }

    Session current(Task work) { return session != null && session.work == work ? session : null; }

    Session begin(Task task, BlockPos feet, int tick, String outcome, String detail) {
        if (session != null || task == null || !"model".equals(task.source())
                || !Set.of("partial","blocked","failed","blind").contains(outcome)) return null;
        var grant = grants.remove(task.id());
        if (grant == null || !supports(task.kind())) return null;
        session = new Session(grant, task, feet, tick, new End(outcome, detail));
        return session;
    }

    boolean armed(Task task) { return task != null && session == null && grants.containsKey(task.id()); }
    void declinePreview(Session preview) {
        if (session != preview || preview.attempts != 0 || preview.current != null)
            throw new IllegalStateException("a dispatched method cannot regain its grant");
        grants.put(preview.work.id(), preview.grant);
        session = null;
    }
    void resume() { session = null; }

    void finish(Task work) {
        if (work == null) return;
        grants.remove(work.id());
        if (current(work) != null) session = null;
    }
}
