package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class SmeltingTest {
    private static final Cell AT=new Cell(1,63,0);
    private static final Policy NORMAL=new Policy(0,List.of(),Set.of(),Map.of(),Map.of());
    private static Scene held(int tick,Map<String,Integer> inventory) {
        var p=new Point(.5,64,.5);
        return new Scene(tick,1,1,"minecraft:overworld",p,p.plus(0,1.62,0),p.cell(),0,0,
            true,false,false,false,false,false,false,20,20,inventory,List.of(),null,-1,List.of());
    }

    @Test void preservesMaterialsForToolsAndDoesNotConvertTheLastLogToFuel() {
        var s = new Smelting();
        var scene = held(1,Map.of("raw_iron",4,"oak_log",1,"oak_planks",1,"stick",1));
        var need = s.next(scene,NORMAL,"iron_ingot",4,AT);
        assertEquals("stock",need.action());
        assertEquals("coal",need.subject());
        var paid = new Policy(1,List.of(),Set.of(),Map.of("coal",2,"raw_iron",3),Map.of());
        var resources = held(1,Map.of("raw_iron",4,"coal",2));
        assertEquals(3,s.next(resources,paid,"iron_ingot",5,AT).count());
        assertEquals(1,Smelting.load(resources,paid,"iron_ingot",5,4));
        assertEquals(0,Smelting.load(resources,paid,"iron_ingot",0,4));
        assertEquals(8,Smelting.load(held(3,Map.of("raw_iron",32)),NORMAL,"iron_ingot",10,32));
    }

    @Test void useSurplusPlanksWithoutBurningTheLastHandle() {
        var heat=new Smelting();
        var kit=held(5,Map.of("raw_iron",3,"oak_planks",3,"stick",2));
        assertEquals("use",heat.next(kit,NORMAL,"iron_ingot",3,AT).action());
        var reserved=new Policy(1,List.of(),Set.of(),Map.of("planks",2),Map.of());
        assertEquals("coal",heat.next(kit,reserved,"iron_ingot",3,AT).subject());
        assertEquals("coal",heat.next(held(5,Map.of("raw_iron",3,"oak_planks",3)),
            NORMAL,"iron_ingot",3,AT).subject());
        assertEquals("use",heat.next(held(5,Map.of("raw_iron",3,"oak_planks",4)),
            NORMAL,"iron_ingot",3,AT).action());
    }

    @Test void coolingFurnaceNeedsOneUnusedFuelAndNoReplacementInput() {
        var s = new Smelting();
        var empty=held(100,Map.of());
        s.mark(empty,"iron_ingot",1,AT,0,true);
        assertEquals("coal",s.next(empty,NORMAL,"iron_ingot",1,AT).subject());
        assertEquals("use",s.next(held(120,Map.of("charcoal",1)),NORMAL,"iron_ingot",1,null).action());
        assertEquals(AT,s.site());
    }

    @Test void aTimerOnlyWakesTheReturnAndCollectionMustBeObserved() {
        var s = new Smelting();
        var start=held(1,Map.of("raw_iron",4,"coal",1));
        assertEquals("stock",s.next(start,NORMAL,"iron_ingot",4,null).action());
        assertEquals("use",s.next(start,NORMAL,"iron_ingot",4,AT).action());
        s.mark(start,"iron_ingot",4,AT,800,false);
        assertFalse(s.busy());
        assertEquals("pending",s.next(held(800,Map.of()),NORMAL,"iron_ingot",4,null).action());
        assertEquals("use",s.next(held(801,Map.of()),NORMAL,"iron_ingot",4,null).action());
        assertEquals("iron_ingot",s.activeProduct());
        assertEquals("ready",s.next(held(820,Map.of("iron_ingot",4)),NORMAL,"iron_ingot",4,null).action());
        assertNull(s.activeProduct());
    }

    @Test void unrelatedFurnaceCannotReplaceAnOutstandingSiteAndBuildBanApplies() {
        var s = new Smelting();
        var start=held(1,Map.of("raw_iron",1,"coal",1,"furnace",1));
        var noBuild=new Policy(4,List.of(),Set.of("build"),Map.of(),Map.of());
        assertEquals("blocked",s.next(start,noBuild,"iron_ingot",1,null).action());
        assertEquals("place",s.next(start,NORMAL,"iron_ingot",1,null).action());
        s.mark(start,"iron_ingot",1,AT,200,false);
        s.invalidate(AT.up());
        assertEquals("pending",s.next(start,NORMAL,"iron_ingot",1,AT.up()).action());
        assertEquals(AT,s.site());
        s.invalidate(AT);
        assertNull(s.activeProduct());
    }
}
