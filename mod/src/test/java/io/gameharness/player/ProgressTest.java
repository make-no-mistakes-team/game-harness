package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProgressTest {
    private static final Point START=new Point(.5,70,0);
    private Progress.Result step(Progress progress,int t,double x,double z,String effect) {
        var point=START.plus(x,0,z);
        var target=point.plus(0,0,t%10>=5 ? 1 : -1);
        return progress.observe(ExecutiveTest.sample(t,point,List.of(),Map.of()),
            new Frame(target,false,false,false,target,Frame.Mode.TRAVEL,
                Frame.Action.NONE,null,null,-1),effect);
    }

    @Test void alternatingCommandsAcrossACellBoundaryCannotRestartTheClock() {
        var progress=new Progress();
        for(int i=1;i<=38;i++)step(progress,i,0,.1*Math.sin(i*Math.PI/5),"advanced toward tread");
        assertEquals("pinned",progress.result().state());
        assertTrue(progress.result().extent()<.21);
        assertFalse(step(progress,39,0,0,"removed observed block").revise());
    }
    @Test void movingInCirclesDiffersFromMakingARealTrip() {
        var loop=new Progress();
        var trip=new Progress();
        for(int i=0;i<=100;i++) {
            double angle=2*Math.PI*i/100;
            step(loop,i,2*Math.sin(angle),2*Math.cos(angle),"reached fresh footing");
            assertFalse(step(trip,i,.158*i,0,"").revise());
        }
        assertEquals("circling",loop.result().state());
        assertTrue(loop.result().travel()>11);
    }
}
