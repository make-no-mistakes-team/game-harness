package io.gameharness.player;

import static io.gameharness.player.Frame.Action.*;
import static io.gameharness.player.Frame.Mode.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class MotionTest {
    private static Scene view(float yaw, boolean collision) {
        return new Scene(1,1,1,"overworld",new Point(.5,70,.5),new Point(.5,71.62,.5),
            new Cell(0,70,0),yaw,0,true,collision,false,false,false,false,false,
            20,18,Map.of(),List.of(),null,-1,List.of());
    }

    private static Frame walk(Point move, Frame.Action action) {
        return new Frame(move,true,false,false,move,TRAVEL,action,null,null,-1);
    }

    @Test void noCrosshairLockOnDriftingFlight() {
        var g = new MotionGesture();
        for (int i=0;i<36;i++) {
            g.request(FLIGHT,0,0,i*.5,4);
            assertEquals(MotionGesture.Delta.STILL,g.advance(.016,0,0));
        }
        g.request(FLIGHT,0,0,30,0);
        double yaw=0;
        for (int i=0;i<45;i++) yaw+=g.advance(.016,yaw,0).yaw();
        assertTrue(yaw>12 && yaw<24);
        g.clear();
        assertEquals(MotionGesture.Delta.STILL,g.advance(.050,yaw,0));
    }

    @Test void convergeAtDifferentCadencesAndReleaseOnMenu() {
        for (var mode : Frame.Mode.values()) {
            for (double cadence : List.of(.005,.016,.034,.05)) {
                var g=new MotionGesture();
                double yaw=0, pitch=76;
                double peak=0;
                for (int i=0;i<Math.ceil(.86/cadence);i++) {
                    if (i%Math.max(1,Math.round(.05/cadence))==0) g.request(mode,yaw,pitch,159,1);
                    var d=g.advance(i==4 ? .19 : cadence,yaw,pitch);
                    peak=Math.max(peak,Math.hypot(d.yaw(),d.pitch()));
                    yaw+=d.yaw();
                    pitch+=d.pitch();
                }
                assertTrue(peak<47);
                assertTrue(Math.hypot(159-yaw,pitch-1)<switch(mode){
                    case FLIGHT -> 21;
                    case DEFEND -> 13;
                    case TRAVEL -> 9;
                    case INTERACT -> .26;
                    default -> 2.4;
                },mode + " " + cadence + " " + yaw + " " + pitch);
                g.request(mode,yaw,pitch,0,0);
                g.clear();
                assertEquals(MotionGesture.Delta.STILL,g.advance(.04,yaw,pitch));
            }
        }
    }

    @Test void fullCollisionRatherThanOpaqueSolidSidesSupportsAWorkstation() {
        assertTrue(Motion.supportsStation(net.minecraft.util.shape.VoxelShapes.fullCube()));
        assertFalse(Motion.supportsStation(net.minecraft.util.shape.VoxelShapes.empty()));
        assertFalse(Motion.supportsStation(net.minecraft.util.shape.VoxelShapes.cuboid(0,0,0,1,.5,1)));
    }

    @Test void leavingRoomForAPlacedTableRequiresTheActualTopFace() {
        var pos=new BlockPos(0,69,0);
        var hit=new BlockHitResult(Vec3d.ofCenter(pos),Direction.UP,pos,false);
        var adjacent=new Box(-.85,70,.2,-.25,71.8,.8);
        assertTrue(Motion.clearTop(hit,adjacent));
        assertFalse(Motion.clearTop(hit,adjacent.offset(.35,0,0)));
        assertFalse(Motion.clearTop(hit.withSide(Direction.WEST),adjacent));
    }

    @Test void lateralMotionPermitsContactWithoutHoldingAContinuousLock() {
        for (double dx:List.of(-.36,.36)) {
            var g=new MotionGesture();
            double yaw=0;
            int touched=0,missed=0;
            for (int tick=0;tick<21;tick++) {
                double x=(tick-10)*dx;
                double target=Math.toDegrees(Math.atan2(-x,2.5));
                g.request(MELEE,yaw,0,target,0);
                if (tick>=8) {
                    if (Math.abs(x+Math.tan(Math.toRadians(yaw))*2.5)<.29) touched++;
                    else missed++;
                }
                for (int frame=0;frame<3;frame++) yaw+=g.advance(.05/3,yaw,0).yaw();
            }
            assertTrue(touched>=3);
            assertTrue(missed>0);
        }
    }

    @Test void nearRearSeamDoesNotAlternateTurnDirection() {
        var g=new MotionGesture();
        double yaw=0;
        // A broad travel turn should still be braking at 600 ms.
        for(int i=0;i<41;i++) {
            g.request(TRAVEL,yaw,0,i%2==0?179:-179,0);
            var d=g.advance(.020,yaw,0);
            assertTrue(d.yaw()>=0 && d.yaw()<=7.81);
            yaw+=d.yaw();
            if(i==29)assertTrue(yaw>145 && yaw<170);
        }
        assertTrue(yaw>170);
    }

    @Test void defenseAndEatingPermitLateralControlWithoutInheritedModifiers() {
        Point target = new Point(-1,70,2);
        var prior = new Motion.Applied(-1,0,true,true,true,NONE,"prior");
        for (var action:List.of(EAT,BLOCK,NONE)) {
            var next=Motion.stride(view(0,false),walk(target,action),0,0,prior);
            assertEquals(1,next.forward());
            assertEquals(1,next.right());
            assertEquals(action==NONE,next.sprint());
            assertFalse(next.jump());
            assertFalse(next.sneak());
        }
    }

    @Test void chordFollowsWorldRequestAcrossFullHeadingRangeAndCoastsAtTarget() {
        var previous=new Motion().applied();
        for (int yaw=-360; yaw<=360; yaw++) {
            previous=Motion.stride(view(yaw,false),walk(new Point(.5,70,3),NONE),0,0,previous);
            double forward=Math.cos(Math.toRadians(yaw))*previous.forward()
                - Math.sin(Math.toRadians(yaw))*previous.right();
            assertTrue(forward>.8);
        }
        var stop=Motion.stride(view(0,false),walk(new Point(.5,70,.68),NONE),0,.14,previous);
        assertEquals(0,stop.forward());
        assertFalse(stop.sprint());
    }

    @Test void blockActionsCannotTransferToAnotherFaceOrMiss() {
        var a=new Frame(null,false,false,false,null,INTERACT,MINE,null,new Cell(1,70,0),-1);
        var b=new Frame(null,false,false,false,null,INTERACT,MINE,null,new Cell(1,71,0),-1);
        var pos=new BlockPos(1,70,0);
        var ray=new BlockHitResult(Vec3d.ofCenter(pos),Direction.WEST,pos,false);
        assertTrue(Motion.matchesHit(a,ray));
        assertFalse(Motion.matchesHit(b,ray));
        assertFalse(Motion.matchesHit(a,BlockHitResult.createMissed(Vec3d.ZERO,Direction.WEST,pos)));
        assertFalse(Motion.sameEffect(a,b));
        assertTrue(Motion.sameEffect(a,a));
        assertFalse(Motion.sameEffect(a,null));
        assertTrue(Motion.permitMining(null,true),"unowned clients pass through");
    }
}
