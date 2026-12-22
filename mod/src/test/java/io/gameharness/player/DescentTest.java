package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class DescentTest {
    private static final Cell AT=new Cell(0,70,0);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel ROCK=new Scene.Voxel("stone",Scene.Surface.SOLID,1);
    private static final Scene.Voxel FIRE=new Scene.Voxel("fire",Scene.Surface.DANGER,0);
    private static Map<Cell,Scene.Voxel> ledge(int depth) {
        Map<Cell,Scene.Voxel> map=new HashMap<>();
        map.put(AT,AIR);map.put(AT.up(),AIR);map.put(AT.down(),ROCK);
        for(int z=1;z<=3;z++) {
            for(int y=1;y>=-depth;y--)map.put(AT.plus(0,y,z),AIR);
            map.put(AT.plus(0,-depth-1,z),ROCK);
        }
        return map;
    }

    @Test void checkedOneWayAccessDoesNotRelaxNormalTravel() {
        var lip=new Descent.Lip(AT,AT.plus(0,0,1));
        for(int depth:new int[]{2,3}) {
            var terrain=ledge(depth);
            assertFalse(Navigation.passable(terrain::get,AT,AT.plus(0,-depth,1)));
            assertEquals(AT.plus(0,-depth,1),Descent.landing(terrain::get,lip));
            terrain.put(AT.plus(1,-depth,1),FIRE);
            assertNull(Descent.landing(terrain::get,lip));
        }
        assertNull(Descent.landing(ledge(4)::get,lip));
    }

    @Test void anUnknownLandingOnlyEarnsAViewAndTheNextFrameRechecksIt() {
        var terrain=ledge(3);
        var floor=AT.plus(0,-4,1);
        terrain.remove(floor);
        var descent=new Descent();
        var scene=ExecutiveTest.sample(1,AT.base(),List.of(),Map.of());
        var option=descent.find(scene,terrain::get,List.of(AT),AT.plus(0,-3,3),q->0);
        assertNotNull(option);
        var check=descent.step(scene,terrain::get,option.lip());
        assertNull(check.move());
        assertTrue(check.gaze().y()<AT.y());
        terrain.put(floor,ROCK);
        assertEquals(floor.up().base(),descent.step(scene,terrain::get,option.lip()).move());
        terrain.put(floor,FIRE);
        assertNull(descent.step(scene,terrain::get,option.lip()));
    }

    @Test void rejectASafeDropWhoseOnlyExitIsBackUpTheBank() {
        var terrain=ledge(2);
        var scene=ExecutiveTest.sample(10,AT.base(),List.of(),Map.of());
        var descent=new Descent();
        var goal=AT.plus(5,-2,-1);
        assertNull(descent.find(scene,terrain::get,List.of(AT),goal,q->0));
        for(int i=1;i<=5;i++) {
            Cell pad=AT.plus(i,-2,1);
            terrain.put(pad.down(),ROCK);
            terrain.put(pad,AIR);
            terrain.put(pad.up(),AIR);
        }
        var option=descent.find(scene,terrain::get,List.of(AT),goal,q->0);
        assertNotNull(option);
        descent.landed(option.floor(),11);
        assertNull(descent.find(ExecutiveTest.sample(65,AT.base(),List.of(),Map.of()),
            terrain::get,List.of(AT),goal,q->0));
        descent.reset();
        assertNotNull(descent.find(scene,terrain::get,List.of(AT),goal,q->0));
    }

    @Test void aHarvestStartsFromCollectibleGroundWhenTheRouteDownIsVisible() {
        var terrain=ledge(3);
        terrain.put(AT.plus(0,-2,3),new Scene.Voxel("oak_log",Scene.Surface.SOLID,1));
        var sightings=terrain.entrySet().stream().map(e->new Scene.Seen(e.getKey(),e.getValue())).toList();
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
            var d=actor.tick(ExecutiveTest.sample(1,AT.base(),sightings,Map.of()));
            assertEquals("descend",d.method());
            assertEquals(AT.plus(0,-3,1).base(),d.frame().move());
            var next=actor.tick(ExecutiveTest.sample(2,AT.plus(0,-3,1).base(),List.of(),Map.of()));
            assertEquals("mine",next.method());
        }
    }
}
