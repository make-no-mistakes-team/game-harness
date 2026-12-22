package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class StationRoundTripTest {
    private static final Cell AT=new Cell(0,64,0);
    private static final Cell OVEN=AT.plus(0,0,2);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel ROCK=new Scene.Voxel("stone",Scene.Surface.SOLID,1);
    private static final Map<String,Integer> KIT=Map.of("stone_pickaxe",1,"stick",2,"oak_planks",3);
    private static List<Scene.Seen> floor() {
        var facts=new ArrayList<Scene.Seen>();
        for(int i=0;i<14;i++){
            var pad=AT.plus(i,0,0);
            facts.add(new Scene.Seen(pad.down(),ROCK));
            facts.add(new Scene.Seen(pad,AIR));
            facts.add(new Scene.Seen(pad.up(),AIR));
        }
        facts.add(new Scene.Seen(OVEN,new Scene.Voxel("furnace",Scene.Surface.SOLID,1)));
        facts.add(new Scene.Seen(AT.plus(0,0,-1),new Scene.Voxel("crafting_table",Scene.Surface.SOLID,1)));
        return facts;
    }

    @Test void paidInputIsNotMissingOreAndCollectionWakesOnTime() {
        try(var world=new WorldMemory();var actor=new Executive(world,"iron_pickaxe",Set.of())) {
            var start=ExecutiveTest.sample(1,AT.base(),floor(),KIT);
            actor.tick(start);
            actor.heat().mark(start,"iron_ingot",3,OVEN,600,false);
            for(int i=6;i<=600;i++){
                var d=actor.tick(ExecutiveTest.sample(i,AT.base(),List.of(),KIT));
                assertEquals("attend",d.method());
                assertNull(d.frame().move());
                assertFalse(d.hold().isEmpty());
                assertTrue(d.choices().stream().noneMatch(o->o.subject().equals("raw_iron")));
            }
            var wake=actor.tick(ExecutiveTest.sample(601,AT.base(),List.of(),KIT));
            assertEquals("smelt",wake.method());
            assertEquals(OVEN,wake.frame().block());
            assertEquals("iron_ingot",actor.heat().activeProduct());
        }
    }

    @Test void useFreeHandsForMissingToolParts() {
        var kit=Map.of("stone_pickaxe",1,"oak_planks",3);
        try(var world=new WorldMemory();var actor=new Executive(world,"iron_pickaxe",Set.of())) {
            var start=ExecutiveTest.sample(1,AT.base(),floor(),kit);
            actor.tick(start);
            actor.heat().mark(start,"iron_ingot",3,OVEN,600,false);
            var d=actor.tick(ExecutiveTest.sample(6,AT.base(),List.of(),kit));
            assertEquals("craft",d.method());
            assertEquals("stick",actor.currentSubject());
        }
    }

    @Test void travelThroughAnOverhangRetiresTheCorridorAcrossOrders() {
        var survey=new CaveSurvey();
        var map=new HashMap<Cell,Scene.Voxel>();
        for(var f:floor())map.put(f.cell(),f.block());
        for(int i=0;i<14;i++) {
            Cell pad=AT.plus(i,0,0);
            map.put(pad.plus(0,2,0),ROCK);
            survey.observe(ExecutiveTest.sample(i,pad.base(),List.of(),KIT));
        }
        var scene=ExecutiveTest.sample(15,AT.base(),List.of(),KIT);
        var stands=Navigation.workStances(map::get,AT,128,p->0);
        assertNull(survey.choose(scene,map::get,stands,"raw_iron"));
        survey.reset();
        assertNotNull(survey.choose(scene,map::get,stands,"raw_iron"));
    }
}
