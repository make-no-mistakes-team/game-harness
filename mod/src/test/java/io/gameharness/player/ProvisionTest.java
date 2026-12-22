package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class ProvisionTest {
    private static final Policy NORMAL = restricted(Set.of(),Map.of());

    private static Policy restricted(Set<String> limits, Map<String,Integer> reserve) {
        return new Policy(1,List.of(),limits,reserve,Map.of());
    }

    private static Scene held(Map<String,Integer> stock) {
        var pos = new Point(.5,64,.5);
        return new Scene(1,1,1,"minecraft:overworld",pos,pos.plus(0,1.62,0),pos.cell(),0,0,
            true,false,false,false,false,false,false,20,20,Map.copyOf(stock),List.of(),null,-1,List.of());
    }

    @Test void recomputesIntermediateRequirementsAfterEveryRealGain() {
        var bag = new HashMap<String,Integer>();
        var moves = new ArrayList<String>();
        boolean table=false;
        for (int action=0;action<14;action++) {
            var step = Provision.forStock(held(bag),NORMAL,"wooden_pickaxe",1,table);
            moves.add(step.action()+" "+step.subject());
            if (step.action().equals("ready")) break;
            switch (step.action()) {
                case "stock" -> {
                    assertEquals("logs",step.subject());
                    bag.merge("spruce_log",step.count(),Integer::sum);
                }
                case "table" -> {
                    assertEquals(1,bag.remove("crafting_table"));
                    table=true;
                }
                case "craft" -> {
                    var recipe=Provision.recipe(step.subject());
                    assertTrue(!recipe.table() || table);
                    for (String material : recipe.cells()) {
                        if (material.isEmpty()) continue;
                        String id = bag.keySet().stream().filter(k -> bag.get(k)>0 && Provision.matches(material,k))
                            .findFirst().orElseThrow(() -> new AssertionError(step+" with "+bag));
                        bag.merge(id,-1,Integer::sum);
                    }
                    bag.merge(recipe.result(),recipe.yield(),Integer::sum);
                }
                default -> fail(step.toString());
            }
        }
        assertEquals(1,bag.get("wooden_pickaxe"),moves.toString());
        assertEquals("ready wooden_pickaxe",moves.getLast());
        assertEquals(1,moves.stream().filter("craft crafting_table"::equals).count());
        assertEquals(1,moves.stream().filter("craft stick"::equals).count());
    }

    @Test void siblingRecipeCannotSpendTheBoardsReservedForThePickOrProtectedStock() {
        var reserve = restricted(Set.of(),Map.of("planks",2,"oak_planks",1));
        var state = held(Map.of("oak_planks",4,"spruce_planks",2));
        var next = Provision.forStock(state,reserve,"wooden_pickaxe",1,true);
        assertEquals("stock",next.action());
        assertEquals("logs",next.subject());
        assertEquals(1,next.count());
        assertEquals(4,Provision.spendable(state,reserve).values().stream().mapToInt(i->i).sum());
        assertEquals("stick",Provision.forStock(held(Map.of("oak_planks",7)),reserve,"wooden_pickaxe",1,true).subject());
    }

    @Test void changedInventoryCanRetireAnEntireChain() {
        var state = held(Map.of("ender_pearl",1,"blaze_rod",1));
        assertEquals("blaze_powder",Provision.forStock(state,NORMAL,"ender_eye",1).subject());
        assertEquals("ready",Provision.forStock(held(Map.of("ender_eye",1)),NORMAL,"ender_eye",1).action());
        var preserve = restricted(Set.of(),Map.of("blaze_rod",1));
        var shortage = Provision.forStock(state,preserve,"ender_eye",1);
        assertEquals("stock",shortage.action());
        assertEquals("blaze_rod",shortage.subject());
        assertEquals(2,shortage.count());
    }

    @Test void usingAnExistingTableIsSeparateFromPermissionToPlaceANewOne() {
        var state = held(Map.of("crafting_table",1,"stick",2,"blackstone",2,"cobbled_deepslate",1));
        var ban = restricted(Set.of("build"),Map.of());
        assertEquals("blocked",Provision.forStock(state,ban,"stone_pickaxe",1,false).action());
        assertEquals("craft",Provision.forStock(state,ban,"stone_pickaxe",1,true).action());
        assertEquals("table",Provision.forStock(state,NORMAL,"stone_pickaxe",1,false).action());
        assertEquals("blocked",Provision.forStock(state,restricted(Set.of("craft"),Map.of()),"stone_pickaxe",1,true).action());
    }

    @Test void aMetalToolFundsItsWholeBatchBeforePayingForFuel() {
        var kit=new HashMap<>(Map.of("raw_iron",1,"stick",2,"crafting_table",1));
        var order=Provision.forStock(held(kit),NORMAL,"iron_pickaxe",1);
        assertEquals("raw_iron",order.subject());
        assertEquals(3,order.count());
        kit.put("raw_iron",3);
        order=Provision.forStock(held(kit),NORMAL,"iron_pickaxe",1);
        assertEquals("smelt",order.action());
        assertEquals(3,order.count());
        kit.put("iron_ingot",1);
        assertEquals(3,Provision.forStock(held(kit),NORMAL,"iron_pickaxe",1).count());
    }

    @Test void rawIronHasToBeProcessedAndTheFurnaceIsNotFree() {
        var state = held(Map.of("raw_iron",2,"crafting_table",1));
        assertEquals("smelt",Provision.forStock(state,NORMAL,"iron_ingot",2).action());
        var next = Provision.forStock(state,NORMAL,"furnace",1);
        assertEquals("stock",next.action());
        assertEquals("stone",next.subject());
        assertEquals(8,next.count());
    }

    @Test void gridMappingLeavesRoomForTheActualRecipe() {
        assertTrue(Provision.requiresTable("bow"));
        assertTrue(Provision.requiresTable("shield"));
        assertFalse(Provision.requiresTable("ender_eye"));
        assertEquals(List.of("planks","","planks",""),Provision.recipe("stick").grid(2));
        assertEquals(List.of("planks","","","planks","","","","",""),Provision.recipe("stick").grid(3));
        assertEquals(List.of("planks","planks","planks","","stick","","","stick",""),Provision.recipe("wooden_pickaxe").grid(3));
        assertThrows(IllegalArgumentException.class,() -> Provision.recipe("shield").grid(2));
        assertTrue(Provision.matches("logs","stripped_dark_oak_log"));
        assertTrue(Provision.matches("warped_timber","warped_stem"));
        assertFalse(Provision.matches("logs","mushroom_stem"));
        assertEquals("dark_oak_planks",Provision.forStock(held(Map.of("stripped_dark_oak_log",1)),NORMAL,"stick",2).subject());
    }

    @Test void menuReachesUseElapsedTimeAndNeverLeaveTheWindow() {
        var near=HandMotion.reach(100,50,118,50,20);
        var far=HandMotion.reach(100,50,305,229,20);
        assertTrue(near.duration()<far.duration());
        assertFalse(far.settled(far.start()+far.duration()-1));
        assertTrue(far.settled(far.start()+far.duration()));
        assertEquals(new HandMotion.Position(305,229),far.sample(1_000_000_000,320,240));
        var edge=HandMotion.reach(0,0,319,0,0);
        for (int i=0;i<50;i++) {
            var pos=edge.sample(i*10_000_000L,320,240);
            assertTrue(pos.x()>=0 && pos.x()<320 && pos.y()>=0 && pos.y()<240);
        }
    }
}
