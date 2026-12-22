package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class GroundCheckTest {
    private static final Cell AT=new Cell(0,70,0);
    private static final Cell EDGE=AT.plus(0,0,1);
    private static final Scene.Voxel SOIL=new Scene.Voxel("dirt",Scene.Surface.SOLID,1);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel ROCK=new Scene.Voxel("stone",Scene.Surface.SOLID,1);
    private static final Policy PLAY=new Policy(1,List.of(),Set.of(),Map.of(),Map.of());
    private static final Map<String,Integer> KIT=Map.of("wooden_pickaxe",1,"crafting_table",1,"stick",2);
    private Map<Cell,Scene.Voxel> bank() {
        var world=new HashMap<Cell,Scene.Voxel>();
        for(int i=0;i<=5;i++)for(int y=-5;y<=1;y++)world.put(AT.plus(0,y,i),y<0?SOIL:AIR);
        return world;
    }

    @Test void otherWorkCannotConsumeTheStairEvenWhenTheSurveyIsFinished() {
        var ground=new GroundCheck();
        var world=bank();
        var at=ExecutiveTest.sample(3,AT.base(),List.of(),KIT);
        ground.act(at,PLAY,world::get,EDGE);
        world.put(EDGE.down(),AIR);
        ground.act(at,PLAY,world::get,EDGE);
        var step=ExecutiveTest.sample(12,EDGE.down().base(),List.of(),KIT);
        ground.observe(step);
        world.put(EDGE.plus(0,0,1),ROCK);
        assertNull(ground.act(step,PLAY,world::get,EDGE));
        assertEquals(AT,ground.returnTo(step));
        assertTrue(ground.reserved(EDGE.down().down()));
        assertTrue(ground.obstructs(EDGE.up()));
        assertFalse(ground.reserved(EDGE.plus(1,-2,0)));
        ground.observe(ExecutiveTest.sample(24,AT.base(),List.of(),KIT));
        assertNull(ground.returnTo(step));
        assertFalse(ground.reserved(EDGE.down().down()));
    }

    @Test void asksForSupportAndChecksTheExitBeforeGoingLower() {
        var ground=new GroundCheck();
        var world=bank();
        var scene=ExecutiveTest.sample(3,AT.base(),List.of(),KIT);
        assertEquals(EDGE.down(),ground.act(scene,PLAY,world::get,EDGE).block());
        world.put(EDGE.down(),AIR);
        world.remove(EDGE.down().down());
        var check=ground.act(scene,PLAY,world::get,EDGE);
        assertNull(check.move());
        assertEquals(Frame.Action.NONE,check.action());
        world.put(EDGE.down().down(),SOIL);
        assertEquals(EDGE.down().base(),ground.act(scene,PLAY,world::get,EDGE).move());
        var next=ExecutiveTest.sample(10,EDGE.down().base(),List.of(),KIT);
        assertEquals(EDGE.plus(0,-1,1),ground.act(next,PLAY,world::get,EDGE).block());
        world.put(AT.up(),ROCK);
        assertNull(ground.act(next,PLAY,world::get,EDGE));
    }

    @Test void anOccludedFloorEarnsABetterViewFromTheSameTread() {
        var world=bank();
        var ground=new GroundCheck();
        var heel=AT.base().plus(0,0,-.27);
        ground.act(ExecutiveTest.sample(1,heel,List.of(),KIT),PLAY,world::get,EDGE);
        world.put(EDGE.down(),AIR);
        world.remove(EDGE.down().down());
        ground.act(ExecutiveTest.sample(2,heel,List.of(),KIT),PLAY,world::get,EDGE);
        var lean=ground.act(ExecutiveTest.sample(8,heel,List.of(),KIT),PLAY,world::get,EDGE);
        assertTrue(lean.sneak());
        assertEquals(AT,lean.move().cell());
        assertTrue(lean.move().z()>heel.z());
        var eye=lean.move().plus(0,1.3,0);
        var optics=new OpticalSweep(eye,0,53,60,1.6,32);
        var rays=new ArrayList<Point>();
        optics.examine(lean.gaze().cell(),rays::add);
        var seen=new HashSet<Cell>();
        for(var ray:rays)optics.trace(ray,(x,y,z)->{
            var at=new Cell(x,y,z);
            seen.add(at);
            return AIR.equals(world.get(at));
        });
        assertTrue(seen.contains(EDGE.down().down()));
    }

    @Test void dangerOrRevocationInterruptsBeforeACut() {
        var world=bank();
        var scene=ExecutiveTest.sample(4,AT.base(),List.of(),KIT);
        var ground=new GroundCheck();
        assertNotNull(ground.act(scene,PLAY,world::get,EDGE));
        assertNull(ground.act(scene,new Policy(2,List.of(),Set.of("mine"),Map.of(),Map.of()),world::get,EDGE));
        world.put(EDGE.plus(1,-1,0),new Scene.Voxel("water",Scene.Surface.WATER,0));
        assertNull(ground.act(scene,PLAY,world::get,EDGE));
    }

    @Test void actuallyObservedRockReplacesSoilWorkWithoutAnotherPolicy() {
        var world=bank();
        var facts=world.entrySet().stream().map(e->new Scene.Seen(e.getKey(),e.getValue())).toList();
        try(var memory=new WorldMemory();var actor=new Executive(memory,"stone_pickaxe",Set.of())) {
            for(int i=1;i<=90;i++)assertNotEquals("prospect",actor.tick(
                ExecutiveTest.sample(i,AT.base(),facts,KIT)).method());
            var d=actor.tick(ExecutiveTest.sample(91,AT.base(),facts,KIT));
            assertEquals("prospect",d.method());
            assertEquals(EDGE.down(),d.frame().block());
            var next=actor.tick(ExecutiveTest.sample(92,AT.base(),List.of(
                new Scene.Seen(EDGE.down(),AIR),new Scene.Seen(EDGE.plus(0,-1,1),ROCK)),KIT));
            assertEquals("mine",next.method());
            assertEquals("wooden_pickaxe",next.frame().item());
        }
    }
}
