package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class SurfaceCrossingTest {
    private static final Cell FROM=new Cell(0,63,0);
    private static final Scene.Voxel WATER=new Scene.Voxel("water",Scene.Surface.WATER,0);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel SAND=new Scene.Voxel("sand",Scene.Surface.SOLID,1);
    private Map<Cell,Scene.Voxel> river() {
        var facts=new HashMap<Cell,Scene.Voxel>();
        for(int i=0;i<33;i++) {
            var at=FROM.plus(0,0,i);
            facts.put(at,AIR); facts.put(at.up(),AIR);
            facts.put(at.down(),i==0 || i>=30 ? SAND : WATER);
        }
        return facts;
    }
    private Scene see(int z,int tick) {
        Cell feet=FROM.plus(0,0,z);
        var wet=z>0 && z<30;
        return new Scene(tick,1,1,"minecraft:overworld",feet.base(),feet.base().plus(0,1.6,0),
            feet,0,10,!wet,false,wet,false,false,false,false,20,20,Map.of(),List.of(),null,-1,List.of());
    }

    @Test void aCliffAcrossTheChannelIsNotAnExitForASurvey() {
        var facts=river();
        var goal=FROM.plus(0,5,32);
        assertTrue(SurfaceCrossing.hasBank(facts::get,FROM,goal));
        facts.put(FROM.plus(0,0,30),SAND);
        assertFalse(SurfaceCrossing.hasBank(facts::get,FROM,goal));
    }

    @Test void crossToAnObservedLandmarkAndGiveBackControlOnDryGround() {
        var facts=river();
        var action=new SurfaceCrossing();
        assertTrue(action.begin(see(0,1),facts::get,FROM.plus(0,4,36)));
        for(int i=0;i<30;i++) {
            var move=action.tick(see(i,1+i*8),facts::get,true);
            assertNotNull(move);
            assertEquals(i+1,move.move().cell().z());
            assertEquals(i>0,move.jump());
        }
        assertNull(action.tick(see(30,242),facts::get,true));
        assertFalse(action.active());
    }

    @Test void emergeOnARaisedSandBankWithoutCyclingBackIntoTheChannel() {
        var facts=river();
        var action=new SurfaceCrossing();
        for(int i=6;i<=9;i++) {
            var shore=FROM.plus(0,0,i);
            facts.put(shore,SAND);
            facts.put(shore.up().up(),AIR);
        }
        assertTrue(action.begin(see(0,1),facts::get,FROM.plus(0,4,36)));
        for(int i=0;i<6;i++) {
            var move=action.tick(see(i,1+i*8),facts::get,true);
            assertEquals(i+1,move.move().cell().z());
            if(i==5) {
                assertEquals(64,move.move().cell().y());
                assertTrue(move.jump());
            }
        }
        assertNull(action.tick(ExecutiveTest.sample(49,FROM.plus(0,1,6).base(),List.of(),Map.of()),facts::get,true));
    }

    @Test void takeTheLandRouteToAnOffsetEntryInsteadOfReturningToTheCliff() {
        var facts=river();
        var goal=FROM.plus(0,0,35);
        var shore=FROM.plus(4,0,0);
        facts.put(shore,AIR);facts.put(shore.up(),AIR);facts.put(shore.down(),SAND);
        var view=ExecutiveTest.sample(8,shore.base(),List.of(),Map.of());
        assertEquals(FROM,SurfaceCrossing.launch(view,facts::get,goal,List.of(shore,FROM)));
        facts.remove(FROM.plus(0,-1,2));
        assertNull(SurfaceCrossing.launch(view,facts::get,goal,List.of(shore,FROM)));
    }

    @Test void neverEnterAnUnknownOrRoofedChannelOrRetainARevokedCrossing() {
        var facts=river();
        var action=new SurfaceCrossing();
        var at=FROM.plus(0,1,1);
        var goal=FROM.plus(0,0,32);
        facts.remove(at);
        assertFalse(action.begin(see(0,1),facts::get,goal));
        facts.put(at,SAND);
        assertFalse(action.begin(see(0,1),facts::get,goal));
        facts.put(at,AIR);
        assertTrue(action.begin(see(0,1),facts::get,goal));
        assertNull(action.tick(see(1,2),facts::get,false));
        assertFalse(action.active());
    }
}
