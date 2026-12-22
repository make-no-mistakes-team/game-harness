package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class SurveyCourseTest {
    private Policy look(int rev) {
        return new Policy(rev,List.of(new Policy.Goal(Policy.Want.EXPLORE,"overworld",96,null,30)),
            Set.of(),Map.of(),Map.of());
    }

    @Test void travelThroughFullyMappedGroundDoesNotRequireLocalUnknownCells() {
        var facts=new ArrayList<Scene.Seen>();
        var air=new Scene.Voxel("air",Scene.Surface.AIR,0);
        var sand=new Scene.Voxel("sand",Scene.Surface.SOLID,1);
        var feet=new Cell(0,63,0);
        for(int x=-12;x<=12;x++)for(int z=-12;z<=26;z++)for(int y=-1;y<4;y++) {
            facts.add(new Scene.Seen(feet.plus(x,y,z),y<0?sand:air));
        }
        try(var world=new WorldMemory();var actor=new Executive(world,"custom",Set.of())) {
            actor.accept(look(1));
            var step=actor.tick(ExecutiveTest.sample(1,feet.base(),facts,Map.of()));
            assertEquals("travel",step.method());
            assertEquals(feet.plus(0,0,1).base(),step.frame().move());
        }
    }

    @Test void theLengthOfAShoreLoopDoesNotFulfillTheRequestedExtent() {
        var survey=new SurveyCourse();
        var origin=new Point(.5,70,.5);
        for(int i=0;i<320;i++) {
            double a=2*Math.PI*i/160;
            var at=origin.plus(24*Math.sin(a),0,24*(1-Math.cos(a)));
            survey.observe(ExecutiveTest.sample(i+1,at,List.of(),Map.of()),look(1+i/40));
        }
        assertFalse(survey.satisfied("overworld"));
        assertTrue(survey.status().diversions()>0);
        assertEquals(origin.cell(),survey.status().origin());
        survey.observe(ExecutiveTest.sample(321,origin.plus(0,0,96),List.of(),Map.of()),look(9));
        assertTrue(survey.satisfied("overworld"));
        survey.reset();
        assertFalse(survey.satisfied("overworld"));
    }
}
