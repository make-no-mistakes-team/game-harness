package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CaveSurveyTest {
    private static final Cell AT=new Cell(0,68,0);
    private static final Scene.Voxel ROCK=new Scene.Voxel("stone",Scene.Surface.SOLID,1);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);

    @Test void inspectFromInsideThePassageThenRetireIt() {
        var terrain=new HashMap<Cell,Scene.Voxel>();
        for(int i=0;i<14;i++) {
            Cell pad=AT.plus(0,-i/3,i);
            terrain.put(pad.down(),ROCK);
            for(int y=0;y<4;y++)terrain.put(pad.plus(0,y,0),AIR);
            if(i>=6)terrain.put(pad.plus(0,4,0),ROCK);
        }
        var scene=ExecutiveTest.sample(10,AT.base(),List.of(),Map.of());
        var stances=Navigation.workStances(terrain::get,AT,128,p->0);
        var survey=new CaveSurvey();
        var chosen=survey.choose(scene,terrain::get,stances,"raw_iron");
        assertNotNull(chosen);
        assertTrue(chosen.z()>=6 && chosen.y()<AT.y());
        assertTrue(Navigation.plan(terrain::get,AT,chosen,0,128,p->0).reached());
        assertEquals(chosen,survey.choose(scene,terrain::get,stances,"raw_iron"));
        survey.retire(chosen,10);
        assertNotEquals(chosen,survey.choose(scene,terrain::get,stances,"raw_iron"));
        terrain.remove(AT.plus(0,-2,3));
        survey.reset();
        assertNull(survey.choose(scene,terrain::get,Navigation.workStances(terrain::get,AT,128,p->0),"raw_iron"));
    }
}
