package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class WorksitesTest {
    private static final Cell AT=new Cell(0,64,0);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel LEAVES=new Scene.Voxel("oak_leaves",Scene.Surface.PARTIAL,1);
    private static final Scene.Voxel WOOD=new Scene.Voxel("oak_log",Scene.Surface.SOLID,1);
    private static final Scene.Voxel STONE=new Scene.Voxel("stone",Scene.Surface.SOLID,1);

    private static Map<Cell,Scene.Voxel> strip(int length) {
        var facts=new HashMap<Cell,Scene.Voxel>();
        for(int i=0;i<length;i++) {
            Cell c=AT.plus(0,0,i);
            facts.put(c,AIR);facts.put(c.up(),AIR);facts.put(c.down(),STONE);
        }
        return facts;
    }
    private static Scene view(Map<Cell,Scene.Voxel> map,int tick) {
        return ExecutiveTest.sample(tick,AT.base(),map.entrySet().stream()
            .map(e->new Scene.Seen(e.getKey(),e.getValue())).toList(),Map.of());
    }

    @Test void unpricedSightingsCannotTradeMovementAuthorityAcrossABlockBoundary() {
        var facts=strip(3);
        facts.put(AT.plus(4,0,0),WOOD);
        facts.put(AT.plus(4,0,2),WOOD);
        facts.put(AT.plus(1,1,1),STONE);
        facts.put(AT.plus(1,1,0),STONE);
        facts.put(AT.plus(1,1,2),STONE);
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
            for(int t=1;t<=50;t++) {
                var scene=ExecutiveTest.sample(t,AT.base().plus(0,0,.5+.1*Math.cos(Math.PI*t/5)),
                    view(facts,t).observations(),Map.of());
                var d=actor.tick(scene);
                assertEquals(List.of("approach-logs"),d.choices().stream().map(Deliberation.Option::id).toList());
            }
        }
    }

    @Test void releasingSneakDoesNotRevokeAReachableFaceBeyondCenterRange() {
        var facts=strip(1);
        var target=AT.plus(1,-1,-4);
        var eye=new Point(.44,65.62,.085);
        assertTrue(target.center().distance(eye)>4.2);
        for(double shift:new double[]{-.35,-.18,0}) {
            var sight=eye.plus(0,shift,0);
            var view=Worksites.price(facts::get,AT,sight,target,0);
            assertNotNull(view);
            assertEquals(target,view.aim().cell());
            assertTrue(view.aim().distance(sight)<4.36);
        }
        assertNull(Worksites.price(facts::get,AT,eye,target.plus(0,0,-1),0));
    }

    @Test void aDistantSingleSampleIsALeadAndNeverAMiningTarget() {
        for(var id:List.of("oak_leaves","mangrove_roots","mangrove_leaves")) {
            var facts=strip(10);
            var far=AT.plus(10,4,137);
            facts.put(far,new Scene.Voxel(id,Scene.Surface.PARTIAL,1));
            try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
                var d=actor.tick(view(facts,1));
                assertEquals(far,d.choices().getFirst().at());
                assertEquals("inspect",d.choices().getFirst().verb());
                assertEquals(Frame.Action.NONE,d.frame().action());
            }
        }
    }

    @Test void lookUnderAFoliageClusterWithoutAssumingThatItHasATrunk() {
        var facts=strip(9);
        for(int i=1;i<=3;i++)facts.put(AT.plus(i,2,7),LEAVES);
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
            var first=actor.tick(view(facts,1));
            assertEquals("inspect",first.choices().getFirst().verb());
            assertEquals(Frame.Action.NONE,first.frame().action());
            assertNotNull(first.frame().move());
            facts.put(AT.plus(0,1,2),WOOD);
            var contact=actor.tick(view(facts,6));
            assertEquals(Frame.Action.MINE,contact.frame().action());
            assertEquals(AT.plus(0,1,2),contact.frame().block());
        }
    }

    @Test void aDeclinedApproachDoesNotRetireANewlyReachableFaceOrDemandATunnel() {
        var scene=view(strip(4),1);
        var sites=new Worksites();
        var facts=strip(4);
        var target=AT.plus(0,1,3);
        facts.put(target,STONE);
        sites.begin(scene,facts::get,p->0);
        sites.defer(target,1);
        assertFalse(sites.investigate(target));
        assertFalse(sites.investigate(target.up()));
        assertTrue(sites.investigate(target.plus(10,0,0)));
        assertNotNull(sites.quote(target,true));
        assertTrue(Worksites.canClearFor(STONE,new Scene.Voxel("dirt",Scene.Surface.SOLID,1)));
        assertFalse(Worksites.canClearFor(STONE,STONE));
        assertTrue(Worksites.canClearFor(new Scene.Voxel("iron_ore",Scene.Surface.SOLID,1),STONE));
        assertFalse(Worksites.canClearFor(WOOD,STONE));
    }

    @Test void routeToAReachableFaceBeforeALeadAcrossAVoid() {
        var facts=strip(11);
        facts.put(AT.plus(0,1,11),WOOD);
        facts.put(AT.plus(5,1,0),WOOD);
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
            var d=actor.tick(view(facts,1));
            assertEquals(AT.plus(0,1,11),d.choices().getFirst().at());
            assertEquals(AT.plus(0,0,1).base(),d.frame().move());
        }
    }

    @Test void aReachDoesNotAuthorizeBlindExcavationOrCuttingOwnSupport() {
        var facts=strip(1);
        var target=AT.plus(0,1,3);
        var eye=AT.base().plus(0,1.62,0);
        facts.put(target,WOOD);
        assertNull(Worksites.price(facts::get,AT,eye,AT.down(),0));
        facts.put(AT.plus(0,1,1),STONE);
        assertNull(Worksites.price(facts::get,AT,eye,target,0));
        facts.put(AT.plus(0,1,1),LEAVES);
        assertEquals(AT.plus(0,1,1),Worksites.price(facts::get,AT,eye,target,0).screen());
    }

    @Test void distinguishASoftScreenFromAUsableResourceOrDoor() {
        assertTrue(Worksites.removableScreen(new Scene.Voxel("mangrove_roots",Scene.Surface.SOLID,1)));
        assertFalse(Worksites.removableScreen(new Scene.Voxel("mangrove_roots",Scene.Surface.DANGER,0)));
        assertTrue(Worksites.removableScreen(new Scene.Voxel("vine",Scene.Surface.PASSABLE,0)));
        assertTrue(Worksites.removableScreen(new Scene.Voxel("fern",Scene.Surface.PASSABLE,0)));
        assertFalse(Worksites.removableScreen(new Scene.Voxel("oak_door",Scene.Surface.PASSABLE,0)));
        assertFalse(Worksites.removableScreen(new Scene.Voxel("wheat",Scene.Surface.PASSABLE,0)));
    }

    @Test void observedScreenIsClearedOnceAndRecheckedBeforeTheNextStroke() {
        var facts=strip(1);
        var target=AT.plus(0,1,3);
        var screen=AT.plus(0,1,1);
        facts.put(target,WOOD);
        facts.put(screen,LEAVES);
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
            var d=actor.tick(view(facts,1));
            assertEquals("clear",d.method());
            assertEquals(screen,d.frame().block());
            facts.put(screen,AIR);
            var next=actor.tick(view(facts,2));
            assertEquals("mine",next.method());
            assertEquals(target,next.frame().block());
        }
        facts.put(screen,LEAVES);
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of("mine"))) {
            assertEquals(Frame.Action.NONE,actor.tick(view(facts,1)).frame().action());
        }
    }
}
