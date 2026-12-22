package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class OutcropsTest {
    private static final Cell AT=new Cell(0,64,0);
    private static final Scene.Voxel ROCK=new Scene.Voxel("stone",Scene.Surface.SOLID,1);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);

    @Test void aWallOutranksAnIsolatedStoneAndIsNotRevisitedAfterInspection() {
        var map=new WorldMemory();
        var index=new Outcrops();
        var facts=new ArrayList<Scene.Seen>();
        facts.add(new Scene.Seen(AT.plus(0,0,2),ROCK));
        for(int h=0;h<5;h++)facts.add(new Scene.Seen(AT.plus(0,h,22),ROCK));
        var s=ExecutiveTest.sample(1,AT.base(),facts,Map.of());
        map.update(s);index.observe(s);
        var choice=index.choose(s,map,"raw_iron");
        assertEquals(AT.plus(0,0,22),choice);
        index.retire(choice,1);
        assertNull(index.choose(s,map,"raw_iron"));
        assertNull(index.choose(ExecutiveTest.sample(3000,AT.base(),List.of(),Map.of()),map,"raw_iron"));
        index.reset();
        assertNull(index.choose(s,map,"raw_iron"));
    }

    @Test void aRevealedCavityOutranksALargerSurfacePatch() {
        var index=new Outcrops();
        try(var world=new WorldMemory()) {
            var facts=new ArrayList<Scene.Seen>();
            for(int i=0;i<32;i++)facts.add(new Scene.Seen(AT.plus(i%8,0,9+i/8),ROCK));
            Cell low=AT.plus(13,-6,0);
            for(int i=0;i<5;i++)facts.add(new Scene.Seen(low.plus(0,0,i),ROCK));
            facts.add(new Scene.Seen(low.up(),AIR));
            facts.add(new Scene.Seen(low.plus(0,4,0),ROCK));
            var s=ExecutiveTest.sample(10,AT.base(),facts,Map.of());
            world.update(s);index.observe(s);
            assertEquals(low,index.choose(s,world,"raw_iron"));
        }
    }

    @Test void aNewIronSightingWinsOverAnUnfinishedSearch() {
        var kit=Map.of("stone_pickaxe",1,"crafting_table",1,"cobblestone",8,"stick",2,"oak_planks",5);
        var facts=new ArrayList<Scene.Seen>();
        for(int i=0;i<25;i++){
            var pad=AT.plus(0,0,i);
            facts.add(new Scene.Seen(pad.down(),ROCK));
            facts.add(new Scene.Seen(pad,AIR));
            facts.add(new Scene.Seen(pad.up(),AIR));
        }
        for(int i=0;i<6;i++)facts.add(new Scene.Seen(AT.plus(0,i,25),ROCK));
        try(var world=new WorldMemory();var actor=new Executive(world,"iron_pickaxe",Set.of())) {
            var trip=actor.tick(ExecutiveTest.sample(1,AT.base(),facts,kit));
            assertEquals("inspect",trip.choices().getFirst().verb());
            assertEquals("raw_iron",trip.choices().getFirst().subject());
            var ore=AT.plus(0,1,2);
            var view=new Scene.Seen(ore,new Scene.Voxel("iron_ore",Scene.Surface.SOLID,1));
            var d=actor.tick(ExecutiveTest.sample(7,AT.base(),List.of(view),kit));
            assertEquals("mine",d.method());
            assertEquals("stone_pickaxe",d.frame().item());
            assertEquals(ore,d.frame().block());
        }
    }
}
