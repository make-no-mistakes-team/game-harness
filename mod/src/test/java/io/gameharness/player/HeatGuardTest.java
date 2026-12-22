package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class HeatGuardTest {
    private static final Scene.Voxel ROCK=new Scene.Voxel("stone",Scene.Surface.SOLID,1);
    private static final Scene.Voxel EMPTY=new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel HOT=new Scene.Voxel("lava",Scene.Surface.DANGER,0);
    private static final Cell HERE=new Cell(0,70,0);

    @Test void visibleSpillInterruptsMiningBeforeDamageAndSurvivesALookAway() {
        var kit=Map.of("wooden_pickaxe",1,"crafting_table",1,"stick",2);
        var facts=new ArrayList<Scene.Seen>();
        for(int i=-4;i<=2;i++) {
            Cell pad=HERE.plus(0,0,i);
            facts.add(new Scene.Seen(pad.down(),ROCK));
            facts.add(new Scene.Seen(pad,EMPTY));
            facts.add(new Scene.Seen(pad.up(),EMPTY));
        }
        facts.add(new Scene.Seen(HERE.plus(0,1,3),ROCK));
        try(var world=new WorldMemory();var actor=new Executive(world,"stone_pickaxe",Set.of())) {
            var cut=actor.tick(ExecutiveTest.sample(1,HERE.base(),facts,kit));
            assertEquals(Frame.Action.MINE,cut.frame().action());
            for(int tick=2;tick<=5;tick++) {
                var s=ExecutiveTest.sample(tick,HERE.base(),tick==2?
                    List.of(new Scene.Seen(HERE.plus(0,2,2),HOT)):List.of(),kit);
                var exit=actor.tick(s);
                assertEquals(Frame.Action.NONE,exit.frame().action());
                assertEquals(HERE.plus(0,0,-1).base(),exit.frame().move());
            }
        }
    }

    @Test void discountAChangedRayWithoutForgettingUnobservedHazards() {
        var guard=new HeatGuard();
        Cell fire=HERE.plus(0,1,3);
        guard.update(ExecutiveTest.sample(1,HERE.base(),List.of(new Scene.Seen(fire,HOT)),Map.of()));
        assertFalse(guard.unsafe(HERE));
        assertTrue(guard.unsafe(HERE.plus(0,0,2)));
        guard.update(ExecutiveTest.sample(2,HERE.base(),List.of(new Scene.Seen(fire,EMPTY)),Map.of()));
        assertFalse(guard.unsafe(HERE.plus(0,0,2)));
    }
}
