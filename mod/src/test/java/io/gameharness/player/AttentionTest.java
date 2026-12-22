package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AttentionTest {
    private Scene view(int tick, float yaw,float pitch,Cell hit) {
        return new Scene(tick,1,1,"world",new Point(.5,70,.5),new Point(.5,71.62,.5),
            new Cell(0,70,0),yaw,pitch,true,false,false,false,false,false,false,20,20,
            Map.of(),List.of(),hit,-1,List.of());
    }

    @Test void preserveAnOffCenterCrosshairAlreadyThroughTheFace() {
        var a=new Attention();
        var target=new Cell(0,71,2);
        var hit=new Frame(null,false,false,false,target.center(),Frame.Mode.INTERACT,Frame.Action.MINE,null,target,-1);
        var point=a.choose(view(4,8,-3,target),hit);
        assertEquals(8,point.yaw());
        assertEquals(-3,point.pitch());
        var next=a.choose(view(5,16,-3,null),hit);
        assertNotEquals(0,next.yaw(),.5);
    }

    @Test void passingSmallWaypointsDoesNotSnapToTheirCenters() {
        var a=new Attention();
        for(int i=1;i<=27;i++){
            var side=new Point(.5+(i%2==0?1:-1),71.1,.5);
            var view=a.choose(view(i,0,9,null),new Frame(side,false,false,false,side,
                Frame.Mode.TRAVEL,Frame.Action.NONE,null,null,-1));
            assertEquals(0,view.yaw(),1);
        }
        var side=new Point(8,71,.5);
        for(int i=28;i<=42;i++)a.choose(view(i,0,10,null),
            new Frame(side,false,false,false,side,Frame.Mode.TRAVEL,Frame.Action.NONE,null,null,-1));
        var after=a.choose(view(43,0,10,null),new Frame(side,false,false,false,side,
            Frame.Mode.TRAVEL,Frame.Action.NONE,null,null,-1));
        assertTrue(after.yaw() < -70);
    }

    @Test void anOpenFieldDoesNotRequireRepeatedPitchExcursionsToInspectTheGrass() {
        var a=new Attention();
        for(int i=1;i<=30;i++) {
            var f=i%3==0 ? Frame.look(new Point(.5,69.5,1.5)) :
                new Frame(new Point(.5,70,1.5),false,false,false,new Point(.5,71,5),
                    Frame.Mode.TRAVEL,Frame.Action.NONE,null,null,-1);
            assertTrue(a.choose(view(i,0,10,null),f).pitch()<22);
        }
    }

    @Test void aGlanceThatFindsAnEdgeCannotStopAFullSpeedTurnOnOneFrame() {
        var gesture=new MotionGesture();
        gesture.profile(GazeProfileTest.fixture());
        Cell target=new Cell(0,74,1);
        var hit=new Frame(null,false,false,false,target.center(),Frame.Mode.INTERACT,Frame.Action.MINE,null,target,-1);
        float pitch=0;
        double previous=0;
        for(int i=1;i<=32;i++) {
            if(i%3==1)gesture.target(view(i,0,pitch,pitch < -53?target:null),hit);
            var step=gesture.advance(.05/3,0,pitch);
            assertTrue(Math.abs(step.pitch()-previous)<1.17,"jump "+previous+" -> "+step.pitch());
            pitch+=step.pitch();previous=step.pitch();
        }
        assertTrue(pitch< -53 && pitch> -85);
    }

    @Test void anInspectionPutsAQuestionInViewWithoutPinningItsCenter() {
        var a=new Attention();
        var camera=a.choose(view(1,0,0,null),Frame.look(new Point(5,71.62,.5)));
        assertEquals(-72,camera.yaw(),.01);
        assertEquals(camera,a.choose(view(2,-72,0,null),Frame.look(new Point(5,71.62,.8))));
    }
}
