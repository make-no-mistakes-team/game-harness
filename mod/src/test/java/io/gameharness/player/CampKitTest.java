package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CampKitTest {
    private static final Cell AT=new Cell(0,70,0);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel ROCK=new Scene.Voxel("stone",Scene.Surface.SOLID,1);
    private static final Scene.Voxel TABLE=new Scene.Voxel("crafting_table",Scene.Surface.SOLID,1);
    private final Map<Cell,Scene.Voxel> map=new HashMap<>();
    private final Cell exit=AT.plus(0,0,1);

    private Scene scene(int tick,Map<String,Integer> pack) {
        return ExecutiveTest.sample(tick,AT.base(),map.entrySet().stream()
            .map(e->new Scene.Seen(e.getKey(),e.getValue())).toList(),pack);
    }
    private void floor(Cell cell) {
        map.put(cell.down(),ROCK);map.put(cell,AIR);map.put(cell.up(),AIR);
    }
    @Test void aBenchCanSitOnAHighShelfBesideAnIndependentWayOut() {
        floor(AT);floor(exit);
        var shelf=AT.plus(1,1,0);
        floor(shelf);
        assertTrue(CampKit.positions(map::get,AT).contains(shelf));
        map.remove(exit.down());
        assertFalse(CampKit.positions(map::get,AT).contains(shelf));
    }

    @Test void aRejectedFootprintSurvivesFreshLabelsAndSelectsADifferentSite() {
        floor(AT);floor(exit);floor(AT.plus(1,0,0));
        var kit=Map.of("wooden_pickaxe",1,"crafting_table",1,"cobblestone",3,"stick",2);
        try(var world=new WorldMemory();var actor=new Executive(world,"stone_pickaxe",Set.of())) {
            var first=actor.tick(scene(1,kit));
            assertEquals("place",first.method());
            actor.feedback(first.frame(),new Motion.Applied(0,0,false,false,false,Frame.Action.NONE,"missing support"),1);
            var second=actor.tick(scene(2,kit));
            assertEquals("place",second.method());
            assertNotEquals(first.frame().block(),second.frame().block());
        }
    }

    @Test void lowCeilingAndOneExitRequireASideBayOrAnotherWorkPosition() {
        floor(AT);floor(exit);floor(exit.plus(0,0,1));
        map.put(AT.up().up(),ROCK);
        var kit=Map.of("wooden_pickaxe",1,"crafting_table",1,"cobblestone",3,"stick",2);
        try(var world=new WorldMemory();var actor=new Executive(world,"stone_pickaxe",Set.of())) {
            var action=actor.tick(scene(1,kit));
            assertNotEquals("place",action.method());
            assertEquals(exit.base(),action.frame().move());
        }
    }

    @Test void anObservedPlacementTravelsWithThePlayerAfterUseButNotBeforeIt() {
        floor(AT);floor(exit);floor(AT.plus(1,0,0));
        var kit=Map.of("crafting_table",1,"oak_planks",5,"stick",2);
        try(var world=new WorldMemory();var actor=new Executive(world,"iron_pickaxe",Set.of())) {
            var first=actor.tick(scene(1,kit));
            assertEquals("place",first.method());
            var site=first.frame().block().up();
            map.put(site,TABLE);
            var active=actor.tick(scene(2,Map.of("oak_planks",5,"stick",2)));
            assertEquals("craft",active.method());
            var done=actor.tick(scene(3,Map.of("oak_planks",2,"wooden_pickaxe",1)));
            assertEquals(Frame.Action.MINE,done.frame().action());
            assertEquals(site,done.frame().block());
            assertEquals("pack",done.method());
            actor.accept(new Policy(1,List.of(new Policy.Goal(Policy.Want.STOCK,"iron_pickaxe",1,null,90)),
                Set.of("mine"),Map.of(),Map.of()));
            assertNotEquals(Frame.Action.MINE,actor.tick(scene(4,Map.of("wooden_pickaxe",1))).frame().action());
        }
    }
}
