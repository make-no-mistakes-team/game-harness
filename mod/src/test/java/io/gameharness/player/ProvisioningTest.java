package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ProvisioningTest {
    private static final Policy NORMAL=new Policy(1,List.of(),Set.of(),Map.of(),Map.of());
    private Scene pack(Map<String,Integer> items) {
        return ExecutiveTest.sample(1,new Point(0,64,0),List.of(),items);
    }
    @Test void costOfThreeTiersIncludesOnlyMissingToolsAndStations() {
        var fresh=Provisioning.metal(pack(Map.of()),NORMAL,"iron_pickaxe",1,false,false);
        assertEquals(3,fresh.ore());
        assertEquals(11,fresh.stone());
        assertEquals(13,fresh.boards());
        var carried=pack(Map.of("wooden_pickaxe",1,"stick",2,"oak_planks",3));
        assertEquals(new Provisioning.Materials(3,11,1),
            Provisioning.metal(carried,NORMAL,"iron_pickaxe",1,true,false));
        var atStation=pack(Map.of("raw_iron",2,"iron_ingot",1,"stick",2,"coal",1));
        assertEquals(new Provisioning.Materials(0,0,0),
            Provisioning.metal(atStation,NORMAL,"iron_pickaxe",1,true,true));
    }

    @Test void reservesAndChangedOutcomesRepriceTheTrip() {
        var p=new Policy(2,List.of(),Set.of(),Map.of("planks",2,"stone",3,"coal",1),Map.of());
        var s=pack(Map.of("stone_pickaxe",1,"cobblestone",8,"coal",1,"oak_planks",2));
        assertEquals(new Provisioning.Materials(3,3,2),Provisioning.metal(s,p,"bucket",1,true,false));
        assertNull(Provisioning.metal(s,p,"stone_pickaxe",1,true,false));
        assertNull(Provisioning.metal(pack(Map.of("iron_pickaxe",1)),p,"iron_pickaxe",1,true,false));
    }
}
