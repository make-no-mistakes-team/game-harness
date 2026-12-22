package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;

class GazeProfileTest {
    static GazeProfile fixture() {
        var bands=new ArrayList<GazeProfile.Band>();
        for(boolean vertical:new boolean[]{false,true})for(int angle:new int[]{5,10,20,35,55,80,110,150,195}) {
            double[] p=new double[13],bend=new double[13];
            for(int i=1;i<=12;i++) {
                p[i]=i/12.;
                if (i<12)bend[i]=.02*Math.sin(i*Math.PI/12);
            }
            bands.add(new GazeProfile.Band(vertical,angle,100,new double[]{.10,.23,.33},p,bend));
        }
        return new GazeProfile(1,bands);
    }

    @Test void learnedCurveUsesAngularPhaseAndBrakesAtHitches() {
        var g=new MotionGesture();g.profile(fixture());
        g.request(Frame.Mode.INTERACT,0,0,80,0);
        var frame=g.advance(.023,0,0);
        assertTrue(frame.yaw()>0 && frame.yaw()<=3800*.023*.023);
        assertTrue(frame.pitch()>0);
        var next=g.advance(.3,frame.yaw(),frame.pitch());
        assertTrue(next.yaw()<=470*.045);
        g.clear();assertEquals(MotionGesture.Delta.STILL,g.advance(.02,0,0));
    }
    @Test void invalidWeightsCannotDriveTheCamera() {
        var bands=fixture().bands();
        bands.getFirst().progress()[3]=Double.NaN;
        assertThrows(IllegalArgumentException.class,()->new GazeProfile(1,bands));
    }
}
