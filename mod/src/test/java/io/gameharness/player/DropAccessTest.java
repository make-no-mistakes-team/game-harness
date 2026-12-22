package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class DropAccessTest {
    private static final Cell AT=new Cell(0,64,0);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel WOOD=new Scene.Voxel("mangrove_log",Scene.Surface.SOLID,1);
    private static final Scene.Voxel ROOT=new Scene.Voxel("mangrove_roots",Scene.Surface.SOLID,1);
    private static final Scene.Voxel FLOOR=new Scene.Voxel("mud",Scene.Surface.PARTIAL,.875);
    private static final Cell SCREEN=AT.plus(0,2,1);
    private final Map<Cell,Scene.Voxel> map=new HashMap<>();
    private Scene view(int tick,Point drop,Map<String,Integer> stock) {
        var here=AT.base().plus(0,-.125,0);
        return new Scene(tick,1,1,"minecraft:overworld",here,here.plus(0,1.62,0),
            AT,0,-55,true,false,false,false,false,false,false,20,20,stock,
            drop==null ? List.of() : List.of(new Scene.Contact(7,"item",drop,false,false,"mangrove_log")),
            null,-1,map.entrySet().stream().map(e->new Scene.Seen(e.getKey(),e.getValue())).toList());
    }

    DropAccessTest() {
        for(int z=0;z<3;z++) {
            map.put(AT.plus(0,-1,z),FLOOR);
            for(int y=0;y<6;y++)map.put(AT.plus(0,y,z),AIR);
        }
    }

    @Test void approachTheObservedFloorUnderAFallingItemInsteadOfItsAirborneCell() {
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
            var decision=actor.tick(view(1,AT.plus(0,4,2).center(),Map.of()));
            assertEquals(AT.plus(0,0,1).base(),decision.frame().move());
            assertEquals(AT.plus(0,0,1),decision.target());
        }
    }

    @Test void clearOnlyAnObservedRemovableShelfAndReconcileBeforeAnotherCut() {
        map.put(SCREEN,ROOT);
        map.put(SCREEN.up().up(),WOOD);
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
            for(int t=1;t<=5;t++) {
                var decision=actor.tick(view(t,SCREEN.up().base().plus(0,.1,0),Map.of()));
                assertEquals(Frame.Action.MINE,decision.frame().action());
                assertEquals(SCREEN,decision.frame().block());
            }
            map.put(SCREEN,AIR);
            var step=actor.tick(view(6,null,Map.of()));
            assertNotEquals(Frame.Action.MINE,step.frame().action());
            assertEquals(AT.plus(0,0,1).base(),step.frame().move());
            var gain=actor.tick(view(7,null,Map.of("mangrove_log",1)));
            assertEquals("gained mangrove_log",gain.effect());
            assertNotEquals("recover",gain.method());
        }
    }

    @Test void aMissingObservationOrHazardNeverBecomesACut() {
        for(var protection:List.of(Set.<String>of(),Set.of("mine"))) {
            map.put(SCREEN,ROOT);
            if(protection.isEmpty())map.put(SCREEN.plus(1,0,0),new Scene.Voxel("lava",Scene.Surface.DANGER,0));
            try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",protection)) {
                assertNotEquals(Frame.Action.MINE,actor.tick(view(1,SCREEN.up().base(),Map.of())).frame().action());
            }
        }
        map.remove(SCREEN);
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
            assertNull(actor.tick(view(1,SCREEN.up().base(),Map.of())).frame().block());
        }
    }
}
