package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class SurveyCourseTest {
    private Policy look(int rev) {
        return new Policy(rev,List.of(new Policy.Goal(Policy.Want.EXPLORE,"overworld",96,null,30)),
            Set.of(),Map.of(),Map.of());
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
