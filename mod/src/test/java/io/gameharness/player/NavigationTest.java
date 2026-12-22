package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import static io.gameharness.player.Scene.Surface.*;
import io.gameharness.player.Scene.Voxel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class NavigationTest {
    private static final Voxel AIR_CELL = new Voxel("air",AIR,0);
    private static final Voxel BLOCK = new Voxel("stone",SOLID,1);
    private static final Voxel FIRE = new Voxel("fire",DANGER,0);
    private static final Voxel SAND = new Voxel("soul_sand",PARTIAL,.875);
    private final Map<Cell,Voxel> map = new HashMap<>();
    private static final Cell HERE = new Cell(-40,75,3);

    @Test void visibleThinSnowCanSupportTravelButNotDirectPlacementOrResourceDiscovery() {
        ground(HERE);
        var goal=HERE.plus(0,0,5);
        for(int i=-1;i<=5;i++) {
            if(i==0)continue;
            var at=HERE.plus(0,0,i);
            map.put(at,new Voxel("snow",PASSABLE,0));
            map.put(at.up(),AIR_CELL);
        }
        assertTrue(Navigation.plan(map::get,HERE,goal,0,32,p->0).reached());
        assertTrue(CampKit.positions(map::get,HERE).isEmpty());
        assertEquals(2,CampKit.positions(map::get,HERE,true).size());
        var next=HERE.plus(0,0,1);
        assertNull(map.get(next.down()));
        map.put(next.down(),FIRE);
        assertFalse(Navigation.safe(map::get,next));
        map.remove(next.down());
        map.put(next,new Voxel("powder_snow",DANGER,0));
        assertFalse(Navigation.safe(map::get,next));
    }

    private Cell ground(Cell p) {
        map.put(p.down(),BLOCK);
        map.put(p,AIR_CELL);
        map.put(p.up(),AIR_CELL);
        map.put(p.up().up(),AIR_CELL);
        return p;
    }

    private void plain(int length, int radius) {
        for (int i=0; i<=length; i++) for (int j=-radius; j<=radius; j++)
            ground(HERE.plus(i,0,j));
    }

    private Navigation.Route to(Cell goal) {
        return Navigation.plan(map::get,HERE,goal,0,500,p -> 0);
    }

    @Test void approachAvoidsATreeAndCannotCutThroughItsShoulder() {
        plain(6,1);
        var trunk = HERE.plus(2,0,0);
        map.put(trunk,BLOCK);
        map.put(trunk.up(),BLOCK);
        var goal = HERE.plus(6,0,0);
        var route = to(goal);
        assertTrue(route.reached());
        assertFalse(route.steps().contains(HERE));
        assertEquals(goal,route.steps().getLast());
        Cell from = HERE;
        for (Cell next : route.steps()) {
            assertTrue(Navigation.passable(map::get,from,next));
            assertTrue(Navigation.passable(map::get,next,from));
            if (next.x() == trunk.x() || from.x() == trunk.x())
                assertEquals(from.z(),next.z());
            from = next;
        }
        assertEquals(route,to(goal), "route is deterministic under identical observations");
    }

    @Test void aDiagonalNeedsBothShouldersClearAndSupported() {
        var next = ground(HERE.plus(1,0,1));
        ground(HERE);
        assertFalse(to(next).reached());
        var side = ground(HERE.plus(1,0,0));
        assertEquals(List.of(side,next),to(next).steps());
        ground(HERE.plus(0,0,1));
        assertEquals(List.of(next),to(next).steps());
        map.put(side.down(),FIRE);
        assertFalse(Navigation.passable(map::get,HERE,next));
    }

    @Test void changingFootingOrHeadroomInvalidatesTheNextInput() {
        var next = ground(HERE.plus(1,1,0));
        ground(HERE);
        assertTrue(to(next).reached());
        assertTrue(Navigation.passable(map::get,next,HERE));
        map.remove(HERE.up().up());
        assertFalse(to(next).reached());
        assertFalse(Navigation.passable(map::get,next,HERE));
        ground(HERE);
        map.put(next.down(),FIRE);
        assertTrue(to(next).steps().isEmpty());
        assertFalse(Navigation.passable(map::get,HERE,next));
    }

    @Test void actualSurfaceHeightControlsJumpAndReturn() {
        ground(HERE);
        var next = ground(HERE.plus(1,1,0));
        map.put(HERE.down(),SAND);
        assertEquals(74.875,Navigation.height(map::get,HERE));
        assertTrue(to(next).reached());
        map.put(HERE.down(),new Voxel("lower_slab",PARTIAL,.5));
        assertFalse(to(next).reached(),"rise of 1.5 blocks needs another method");
        assertFalse(Navigation.passable(map::get,next,HERE),"avoid irreversible survey drops");
        map.put(HERE.down(),new Voxel("fence",PARTIAL,1.5));
        assertFalse(Navigation.safe(map::get,HERE));
    }

    @Test void levelLaneWinsAgainstAnEquallyReachableElevatedRim() {
        plain(9,0);
        for (int i=1;i<9;i++) ground(HERE.plus(i,1,1));
        var goal = HERE.plus(9,0,0);
        assertTrue(to(goal).steps().stream().allMatch(p -> p.y() == HERE.y()));
        map.put(HERE.plus(4,0,0),BLOCK);
        map.put(HERE.plus(4,1,0),BLOCK);
        assertTrue(to(goal).reached());
        assertTrue(to(goal).steps().stream().anyMatch(p -> p.y() == HERE.y()+1));
    }

    @Test void aChangeOfRiskRepairsTheCourseAndAnInfiniteCostForbidsEntry() {
        plain(8,2);
        var goal = HERE.plus(8,0,0);
        var danger = HERE.plus(3,0,0);
        assertTrue(to(goal).steps().contains(danger));
        var safer = Navigation.plan(map::get,HERE,goal,0,120,p -> p.equals(danger) ? 30 : 0);
        assertTrue(safer.reached());
        assertFalse(safer.steps().contains(danger));
        assertTrue(safer.cost() < 30);
        var blocked = Navigation.plan(map::get,HERE,goal,0,120,
            p -> p.x() == danger.x() ? Double.POSITIVE_INFINITY : 0);
        assertFalse(blocked.reached());
        assertEquals("threat or rejected approach",blocked.blocker());
        assertTrue(blocked.steps().stream().allMatch(p -> p.x() < danger.x()));
    }

    @Test void slowGroundAndAnExposedEdgeCarryCostEvenWithoutEnemies() {
        plain(9,2);
        for (int i=1;i<9;i++) map.put(HERE.plus(i,-1,0),SAND);
        assertTrue(to(HERE.plus(9,0,0)).steps().stream().anyMatch(p -> p.z()!=HERE.z()));
        plain(9,2);
        Cell rim = HERE.plus(4,0,0);
        map.put(rim.plus(0,0,1),FIRE);
        assertTrue(Navigation.exposed(map::get,rim));
        assertFalse(to(HERE.plus(9,0,0)).steps().contains(rim));
        map.put(rim.plus(0,0,1),AIR_CELL);
        map.put(rim.plus(0,-1,1),AIR_CELL);
        assertTrue(Navigation.exposed(map::get,rim));
    }

    @Test void aPartialPrefixIsNeverAnArrivalAndCannotRevealAnUnknownLanding() {
        plain(3,0);
        var unknown = HERE.plus(4,0,0);
        map.put(unknown,AIR_CELL);
        map.put(unknown.up(),AIR_CELL);
        var prefix = to(HERE.plus(6,0,0));
        assertFalse(prefix.reached());
        assertEquals("unknown footing",prefix.blocker());
        assertEquals(HERE.plus(3,0,0),prefix.steps().getLast());
        assertEquals(3,prefix.cost());
        assertEquals("search budget",Navigation.plan(map::get,HERE,HERE.plus(6,0,0),0,1,p->0).blocker());
        assertTrue(Navigation.plan(map::get,HERE,HERE.plus(4,0,0),1,10,p->0).reached());
        assertTrue(to(HERE).steps().isEmpty());
    }

    @Test void aMissingLowerSupportMustBeLookedAtBeforeWalking() {
        ground(HERE);
        var edge=HERE.plus(0,0,1);
        map.put(edge.up(),AIR_CELL);map.put(edge,AIR_CELL);map.put(edge.down(),AIR_CELL);
        var target=HERE.plus(1,0,6);
        assertEquals(edge.down().down(),Navigation.missingLanding(map::get,HERE,target));
        assertFalse(Navigation.passable(map::get,HERE,edge.down()));
        map.put(edge.down().down(),BLOCK);
        assertNull(Navigation.missingLanding(map::get,HERE,target));
    }

    @Test void inspectionAnswersAnExplicitQuestionAndDoesNotLicenseMovementIntoIt() {
        plain(9,0);
        var focus = HERE.plus(10,1,0);
        var observed = new ArrayList<Cell>();
        var next = Navigation.frontier(map::get,HERE,focus,80,p -> 0,p -> p.equals(focus)).orElseThrow();
        assertTrue(next.route().reached());
        assertEquals(next.stance(),next.route().steps().getLast());
        assertEquals(focus,next.focus());
        assertFalse(next.route().steps().contains(focus.down()));
        observed.add(focus);
        assertTrue(Navigation.frontier(map::get,HERE,focus,80,p->0,
            p -> p.equals(focus) && !observed.contains(p)).isEmpty());
        map.put(focus,BLOCK);
        assertTrue(Navigation.frontier(map::get,HERE,focus,80,p->0,focus::equals).isEmpty());
        assertTrue(Navigation.frontier(map::get,HERE,null,0,p->0,p->true).isEmpty());
    }

    @Test void missingClearanceProducesAnInspectionInsteadOfAJump() {
        ground(HERE);
        var target = ground(HERE.plus(1,1,0));
        var ceiling = target.up();
        map.remove(ceiling);
        assertEquals("unknown jump clearance",to(target).blocker());
        var check = Navigation.frontier(map::get,HERE,target,32,p -> 0,ceiling::equals).orElseThrow();
        assertTrue(check.route().steps().isEmpty());
        assertEquals(HERE,check.stance());
        map.put(ceiling,BLOCK);
        assertEquals("low ceiling",to(target).blocker());
        assertTrue(Navigation.frontier(map::get,HERE,target,32,p -> 0,ceiling::equals).isEmpty());
        map.put(ceiling,AIR_CELL);
        assertEquals(List.of(target),to(target).steps());
    }

    @Test void aDropWithAMissingFloorIsAQuestionNotAStep() {
        ground(HERE);
        var landing = ground(HERE.plus(0,-1,1));
        map.remove(landing.down());
        assertTrue(to(landing).steps().isEmpty());
        var atLip = Navigation.frontier(map::get,HERE,landing,16,p->0,landing.down()::equals).orElseThrow();
        assertEquals(landing.down(),atLip.focus());
        assertTrue(atLip.route().steps().isEmpty());
        map.put(landing.down(),BLOCK);
        assertTrue(to(landing).reached());
        assertTrue(Navigation.passable(map::get,landing,HERE));
        var deep = ground(landing.down());
        assertFalse(to(deep).reached());
    }

    @Test void aHardVetoAlsoAppliesToTheDiagonalFootprint() {
        plain(1,1);
        var goal = HERE.plus(1,0,-1);
        var side = HERE.plus(1,0,0);
        var route = Navigation.plan(map::get,HERE,goal,0,32,p -> p.equals(side) ? Double.NaN : 0);
        assertEquals(List.of(HERE.plus(0,0,-1),goal),route.steps());
    }

    @Test void aSearchReadsEachCellOnlyOnceAndBoundsTheNumberOfExpansions() {
        plain(12,5);
        var counts = new HashMap<Cell,Integer>();
        var plan = Navigation.plan(p -> {
            counts.merge(p,1,Integer::sum);
            return map.get(p);
        },HERE,HERE.plus(40,0,0),0,3,p->0);
        assertEquals("search budget",plan.blocker());
        assertFalse(plan.reached());
        assertFalse(plan.steps().isEmpty());
        assertTrue(plan.steps().size() <= 3);
        assertTrue(counts.values().stream().allMatch(n -> n == 1));
        assertEquals("search budget",Navigation.plan(map::get,HERE,HERE.plus(3,0,0),0,0,p->0).blocker());
        map.remove(HERE.up());
        assertEquals("unverified stance",to(HERE).blocker());
    }

    @Test void measuredElevationChangesRemainReversibleAcrossEveryOrientation() {
        for (int[] d : new int[][] {{1,0},{-1,0},{0,1},{0,-1}}) {
            map.clear();
            var trail = new ArrayList<Cell>();
            for (int i=0; i<=9; i++) trail.add(ground(HERE.plus(d[0]*i,i,d[1]*i)));
            assertEquals(trail.subList(1,10),to(trail.getLast()).steps());
            var back = Navigation.plan(map::get,trail.getLast(),HERE,0,100,p->0);
            assertEquals(trail.reversed().subList(1,10),back.steps());
            for (int i=1;i<trail.size();i++) {
                map.put(trail.get(i).down(),FIRE);
                assertFalse(to(trail.getLast()).reached());
                assertEquals(trail.subList(1,i),to(trail.getLast()).steps());
                map.put(trail.get(i).down(),BLOCK);
            }
        }
    }

    @Test void aWallOnAllSidesProducesAnHonestHold() {
        ground(HERE);
        for (var p : Set.of(HERE.plus(-1,0,0),HERE.plus(1,0,0),HERE.plus(0,0,1),HERE.plus(0,0,-1))) {
            map.put(p,BLOCK);
            map.put(p.up(),BLOCK);
        }
        var route = to(HERE.plus(5,0,0));
        assertFalse(route.reached());
        assertTrue(route.steps().isEmpty());
        assertEquals("obstructed passage",route.blocker());
        assertTrue(Navigation.frontier(map::get,HERE,null,80,p->0,p->true).isEmpty());
    }
}
