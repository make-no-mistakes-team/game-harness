package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

final class RouteSearchTest {
    private static final Cell FROM = new Cell(-12,33,7), TO = FROM.plus(8,0,0);
    private static final Scene.Voxel AIR = new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel FLOOR = new Scene.Voxel("stone",Scene.Surface.SOLID,1);

    private Scene scene(int tick, int life, int visit, String world, Cell p, List<Scene.Seen> observations) {
        return new Scene(tick,life,visit,world,p.base(),p.base().plus(0,1.62,0),p,0,0,
            true,false,false,false,false,false,false,20,20,Map.of(),List.of(),null,-1,observations);
    }
    private Scene scene(int tick, List<Scene.Seen> observations) {
        return scene(tick,1,1,"world",FROM,observations);
    }

    private List<Scene.Seen> straight(int lo, int hi) {
        var seen = new ArrayList<Scene.Seen>();
        for (int i=lo; i<=hi; i++) {
            Cell p = FROM.plus(i,0,0);
            seen.add(new Scene.Seen(p.down(),FLOOR));
            seen.add(new Scene.Seen(p,AIR));
            seen.add(new Scene.Seen(p.up(),AIR));
        }
        return seen;
    }

    private Navigation.Route until(RouteSearch worker, Scene scene, Predicate<Navigation.Route> match)
            throws InterruptedException {
        long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        do {
            Navigation.Route r = worker.ready(scene,TO,0);
            if (r != null && match.test(r)) return r;
            Thread.sleep(1);
        } while (System.nanoTime() < end);
        throw new AssertionError("no matching route received");
    }

    @Test void deltasBuildAPathAndAChangedSupportRemovesIt() throws Exception {
        try (var worker = new RouteSearch()) {
            var samples = straight(0,4);
            var first = scene(1,samples);
            worker.observe(first);
            samples.clear();
            worker.request(first,TO,0,Set.of());
            assertEquals(4,until(worker,first,r->!r.reached()).steps().size());
            var second = scene(2,straight(5,8));
            worker.observe(second);
            assertEquals(8,until(worker,second,Navigation.Route::reached).steps().size());
            var gap = scene(3,List.of(new Scene.Seen(FROM.plus(3,-1,0),AIR)));
            worker.observe(gap);
            assertEquals(2,until(worker,gap,r->!r.reached()).steps().size());
            assertNull(worker.ready(first,TO,0));
            assertNull(worker.ready(scene(30,List.of()),TO,0));
        }
    }

    @Test void lifeVisitAndDimensionChangesInvalidateEveryPathAndFooting() throws Exception {
        try (var worker = new RouteSearch()) {
            var first = scene(1,straight(0,8));
            worker.observe(first);
            worker.request(first,TO,0,Set.of());
            until(worker,first,Navigation.Route::reached);
            for (var now : List.of(
                    scene(2,2,1,"world",FROM,straight(0,1)),
                    scene(3,2,2,"world",FROM,straight(0,2)),
                    scene(4,2,2,"other",FROM,straight(0,3)),
                    scene(5,2,3,"world",FROM,straight(0,4)))) {
                assertNull(worker.ready(now,TO,0));
                worker.observe(now);
                assertNull(worker.ready(now,TO,0));
                worker.request(now,TO,0,Set.of());
                assertEquals(now.tick()-1,until(worker,now,r->!r.reached()).steps().size());
            }
        }
    }

    @Test void onlyTheNewestGoalStanceRadiusAndAvoidSetCanWin() throws Exception {
        try (var worker = new RouteSearch()) {
            var first = scene(100,straight(0,8));
            worker.observe(first);
            worker.request(first,TO,0,Set.of());
            until(worker,first,Navigation.Route::reached);
            assertNull(worker.ready(first,TO,1));
            assertNull(worker.ready(first,TO.up(),0));
            var moved = scene(101,1,1,"world",FROM.plus(1,0,0),List.of());
            assertNull(worker.ready(moved,TO,0));
            worker.observe(moved);
            var avoid = new HashSet<>(Set.of(FROM.plus(4,0,0)));
            worker.request(moved,TO,0,avoid);
            avoid.clear();
            assertEquals(2,until(worker,moved,r->!r.reached()).steps().size());
            for (int i=1;i<=128;i++) worker.request(moved,FROM.plus(i,0,0),0,Set.of());
            assertNull(worker.ready(moved,TO,0));
            worker.request(moved,TO,0,Set.of());
            assertEquals(7,until(worker,moved,Navigation.Route::reached).steps().size());
        }
    }

    @Test void oversizedDeltasRevokeTheMapAndClosingDisablesPublication() throws Exception {
        var worker = new RouteSearch();
        var last = scene(3,straight(0,1));
        try (worker) {
            var first = scene(1,straight(0,8));
            worker.observe(first);
            worker.request(first,TO,0,Set.of());
            until(worker,first,Navigation.Route::reached);
            var overflow = scene(2, Collections.nCopies(8193,new Scene.Seen(FROM,AIR)));
            worker.observe(overflow);
            assertNull(worker.ready(overflow,TO,0));
            worker.observe(last);
            worker.request(last,TO,0,Set.of());
            assertEquals(1,until(worker,last,r -> !r.reached()).steps().size());
        }
        worker.observe(last);
        worker.request(last,TO,0,Set.of());
        assertNull(worker.ready(last,TO,0));
    }
}
