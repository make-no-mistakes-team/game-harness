package io.gameharness.player;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;

/**
 * One producer (the executive), one background reader. The worker has no
 * client, archive or world handle. Its map is a disposable local cache.
 * A request never waits for the answer. Revalidate each step at use.
 */
public final class RouteSearch implements AutoCloseable {
    private static final int CAPACITY = 65_536;
    private static final int MAX_BATCH = 8_192;
    private static final int MAX_AVOID = 1_024;
    private static final int EXPANSIONS = 1_024;
    private static final int MAX_LAG = 8;

    private record Scope(int life, int visit, String dimension) {
        boolean matches(Scene s) {
            return life == s.life() && visit == s.visit() && dimension.equals(s.dimension());
        }
    }

    private record Delta(Scope scope, int tick, List<Scene.Seen> observations) {}
    private record Query(Scope scope, int tick, Cell from, Cell goal, double radius, Set<Cell> avoid) {
        boolean matches(Scene s, Cell target, double range) {
            return scope.matches(s) && from.equals(s.feet()) && goal.equals(target) && radius == range;
        }
    }
    private record Answer(Query query, int through, Navigation.Route route) {}

    private final AtomicReferenceArray<Delta> incoming = new AtomicReferenceArray<>(16);
    private final Thread worker;
    private int write, lastTick = -1;
    private volatile Scope scope;
    private volatile Query wanted;
    private volatile Answer answer;
    private volatile boolean closed;

    public RouteSearch() {
        worker = Thread.ofPlatform().name("observed-route-search").daemon(true).start(this::consume);
    }

    public void observe(Scene s) {
        if (closed || s.tick() < lastTick) return;
        if (scope == null || !scope.matches(s)) {
            scope = new Scope(s.life(),s.visit(),s.dimension());
            wanted = null;
        }
        lastTick = s.tick();
        if (incoming.get(write) != null || s.observations().size() > MAX_BATCH) {
            // A missed change could have removed a support. Drop the
            // entire generation. Slow readers can never block control.
            scope = null;
            wanted = null;
            LockSupport.unpark(worker);
            return;
        }
        incoming.set(write,new Delta(scope,s.tick(),List.copyOf(s.observations())));
        write = (write + 1) % incoming.length();
        LockSupport.unpark(worker);
    }

    public void request(Scene s, Cell goal, double radius, Set<Cell> avoid) {
        if (closed || scope == null || !scope.matches(s) || s.tick() != lastTick) return;
        if (goal == null || !Double.isFinite(radius) || radius < 0 || avoid.size() > MAX_AVOID) {
            wanted = null;
            return;
        }
        Query previous = wanted;
        if (previous != null && previous.matches(s,goal,radius) && previous.avoid.equals(avoid)) return;
        wanted = new Query(scope,s.tick(),s.feet(),goal,radius,Set.copyOf(avoid));
        LockSupport.unpark(worker);
    }

    /** The result is a proposal, never a claim that the next step
     * is still safe. Null means use the synchronous local choice. */
    public Navigation.Route ready(Scene s, Cell goal, double radius) {
        Answer result = answer;
        if (closed || result == null || result.query != wanted || scope != result.query.scope
                || s.tick() < lastTick || s.tick() < result.through || s.tick() - result.through > MAX_LAG
                || !result.query.matches(s,goal,radius)) return null;
        return result.route;
    }

    private void consume() {
        int read = 0, through = -1;
        Scope active = null;
        var blocks = new LinkedHashMap<Cell,Scene.Voxel>();
        while (!closed) {
            boolean changed = false;
            for (int i=0; i<incoming.length(); i++) {
                Delta delta = incoming.getAndSet(read,null);
                if (delta == null) break;
                read = (read + 1) % incoming.length();
                if (delta.scope != scope) continue;
                if (active != delta.scope) {
                    active = delta.scope;
                    blocks.clear();
                    changed = true;
                }
                through = delta.tick;
                for (Scene.Seen seen : delta.observations) {
                    Scene.Voxel old = blocks.get(seen.cell());
                    Scene.Voxel block = WorldMemory.reconcile(old,seen.block());
                    changed |= !Objects.equals(old,block);
                    blocks.putLast(seen.cell(),block);
                    if (blocks.size() > CAPACITY) blocks.pollFirstEntry();
                }
            }

            Query q = wanted;
            Answer last = answer;
            if (q != null && q.scope == active && through >= q.tick) {
                if (changed || last == null || last.query != q) {
                    var route = Navigation.plan(blocks::get,q.from,q.goal,q.radius,EXPANSIONS,
                        p -> q.avoid.contains(p) ? Double.POSITIVE_INFINITY : 0);
                    if (!closed && q == wanted && active == scope) answer = new Answer(q,through,route);
                } else if (last.through != through) {
                    answer = new Answer(q,through,last.route);
                }
            }
            if (incoming.get(read) == null && q == wanted && !closed) LockSupport.park(this);
        }
    }

    @Override public void close() {
        closed = true;
        wanted = null;
        LockSupport.unpark(worker);
    }
}
