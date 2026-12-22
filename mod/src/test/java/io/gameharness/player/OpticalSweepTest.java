package io.gameharness.player;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class OpticalSweepTest {
    @Test void downhillFacesBeyondTheNearFanRemainVisibleUntilOccluded() {
        var lens=new OpticalSweep(EYE,0,9,60,16./9,120);
        for(boolean wall:List.of(false,true)) {
            var samples=new java.util.HashSet<Cell>();
            for(int t=0;t<24;t++)lens.scan(t,end->{
                assertTrue(lens.contains(end));
                lens.trace(end,(x,y,z)->{
                    if(wall && z==17)return false;
                    if(z==40 && Math.abs(x+13)<=5 && y>=42 && y<=50) {
                        samples.add(new Cell(x,y,z));return false;
                    }
                    return true;
                });
            });
            if(wall)assertTrue(samples.isEmpty());
            else assertTrue(samples.size()>=5,"missed visible rock below the ridge");
        }
    }

    @Test void retainLowDistantCrownsDuringForwardTravelButNeverThroughADune() {
        for(int distance:new int[]{50,88,112})for(int offset:new int[]{-21,0,13}) {
            var lens=new OpticalSweep(EYE,0,16,60,16./9,144);
            var samples=new java.util.HashSet<Cell>();
            for(int t=0;t<24;t++)lens.scan(t,end->{
                assertTrue(lens.contains(end));
                lens.trace(end,(x,y,z)->{
                    if(y<64)return false;
                    if(z==distance && Math.abs(x-offset)<=2 && y>=66 && y<=70) {
                        samples.add(new Cell(x,y,z));
                        return false;
                    }
                    return true;
                });
            });
            assertTrue(samples.size()>=3,"missed visible crown at "+distance+" "+offset+" "+samples);
        }
    }

    @Test void aRockScanCannotSeeOreThroughTheFaceOrOutsideTheView() {
        var face=new Cell(0,65,6);
        for(int tick=0;tick<6;tick++) {
            var rays=new ArrayList<Point>();
            camera.detail(face,tick,rays::add);
            assertFalse(rays.isEmpty());
            for(var p:rays) {
                assertTrue(camera.contains(p));
                camera.trace(p,(x,y,z)->{assertTrue(z<=6);return z<6;});
            }
            camera.detail(new Cell(0,65,-10),tick,p->fail("outside viewport"));
        }
    }

    @Test void senseActualHeelUntilTheLowerTreadOwnsTheBody() {
        var old=new Cell(8,70,6);
        var center=old.plus(0,0,1);
        assertEquals(old,Senses.supportingTread(new Point(8.5,70,7.1),center,old::equals));
        assertEquals(center,Senses.supportingTread(new Point(8.5,70,7.5),center,old::equals));
        assertEquals(center,Senses.supportingTread(new Point(8.5,70,7.1),center,center::equals));
    }
    private static final Point EYE = new Point(.5, 65.62, .5);
    private final OpticalSweep camera = new OpticalSweep(EYE, 0, 0, 65, 16./9, 40);

    @Test void targetedSamplesStayInsideTheViewAndStopAtTheFirstSurface() {
        var rays=new ArrayList<Point>();
        camera.examine(new Cell(0,65,-4),rays::add);
        camera.examine(new Cell(0,65,41),rays::add);
        assertTrue(rays.isEmpty());
        camera.examine(new Cell(2,65,7),rays::add);
        assertFalse(rays.isEmpty());
        for(var point:rays) {
            assertTrue(camera.contains(point));
            camera.trace(point,(x,y,z)->{assertTrue(z<=3);return z<3;});
        }
    }

    @Test void onlyTheActualProjectedSectorCanYieldAnEntity() {
        for (int yaw : new int[]{0, -90, 90, 720, -1246}) for (int pitch : new int[]{-89,-25,0,45,90}) {
            var lens = new OpticalSweep(EYE,yaw,pitch,65,16./9,40);
            for (double u : new double[]{-.99,0,.99}) for (double v : new double[]{-.97,0,.97}) {
                assertTrue(lens.contains(lens.end(u,v,20)));
                assertFalse(lens.contains(lens.end(u,1.01,20)));
                assertFalse(lens.contains(lens.end(-1.01,v,20)));
            }
        }
        assertFalse(camera.contains(EYE.plus(0,0,-1)));
        assertFalse(camera.contains(EYE.plus(0,0,40.01)));
        assertFalse(camera.contains(EYE));
        assertEquals(40,camera.end(0,0,999).distance(EYE),1e-8);
        assertTrue(camera.end(1,1,1).x() < .5);
        assertTrue(camera.end(1,1,1).y() < 65.62);
    }

    private Map<Cell,String> scan(Point end, Map<Cell,String> blocks) {
        var seen = new HashMap<Cell,String>();
        camera.trace(end,(x,y,z)->{
            var at = new Cell(x,y,z);
            var material = blocks.getOrDefault(at,"air");
            seen.put(at,material);
            return material.equals("air");
        });
        return seen;
    }

    @Test void invisibleDifferencesRemainUnknownUntilTheOpeningIsRevealed() {
        var wall = new Cell(0,65,2);
        var behind = new Cell(0,65,3);
        var end = camera.end(0,0,9);
        var a = scan(end, Map.of(wall,"stone",behind,"diamond_ore"));
        var b = scan(end, Map.of(wall,"stone",behind,"lava"));
        assertEquals(a,b);
        assertEquals(3,a.size());
        assertEquals("stone",a.get(wall));
        assertEquals("air",a.get(wall.plus(0,0,-1)));
        assertFalse(a.containsKey(behind));
        assertEquals("diamond_ore",scan(end,Map.of(behind,"diamond_ore")).get(behind));
    }

    @Test void aLostContactCannotSurviveOcclusion() {
        var mob = EYE.plus(0,0,8);
        assertTrue(camera.contains(mob));
        assertTrue(camera.trace(mob,(x,y,z)->true));
        assertFalse(camera.trace(mob,(x,y,z)->z != 3));
        assertFalse(camera.contains(EYE.plus(0,0,-8)));
    }

    @Test void traversingAnExactCornerDoesNotDiscloseTheAdjacentCells() {
        var lens = new OpticalSweep(new Point(0,1,0),135,0,70,1,16);
        List<Cell> ray = new ArrayList<>();
        assertTrue(lens.trace(new Point(-3,1,-3),(x,y,z)->ray.add(new Cell(x,y,z))));
        assertEquals(List.of(new Cell(-1,1,-1),new Cell(-2,1,-2),new Cell(-3,1,-3)),ray);
    }

    @Test void aDownwardLookSeesTheApproachFloorButNotTheBlockBelowIt() {
        var lens = new OpticalSweep(EYE,0,40,60,16./9,32);
        var feet = new Cell(0,64,2);
        var observations = scan(lens.end(0,0,8),Map.of(feet.down(),"grass_block",feet.down().down(),"coal_ore"));
        observations.putAll(scan(lens.end(0,-.8,5),Map.of(feet.down(),"grass_block")));
        assertEquals("air",observations.get(feet.up()));
        assertEquals("air",observations.get(feet));
        assertEquals("grass_block",observations.get(feet.down()));
        assertFalse(observations.containsValue("coal_ore"));
    }

    @Test void aGazeAtTheFootingCanEstablishAnEntireWalkableLane() {
        for (int yaw : new int[]{0,90,180,270}) {
            var lens = new OpticalSweep(EYE,yaw,35,60,16./9,48);
            var observed = new java.util.HashSet<Cell>();
            for (int tick=30;tick<35;tick++) {
                lens.scan(tick,end -> {
                    assertTrue(lens.contains(end));
                    lens.trace(end, (x,y,z) -> {
                        observed.add(new Cell(x,y,z));
                        return y > 63;
                    });
                });
            }
            int dx = (int)Math.round(-Math.sin(Math.toRadians(yaw)));
            int dz = (int)Math.round(Math.cos(Math.toRadians(yaw)));
            for (int i=1;i<=4;i++) for (int y=63;y<=65;y++) {
                var cell = new Cell(i*dx,y,i*dz);
                assertTrue(observed.contains(cell),cell::toString);
            }
            assertFalse(observed.contains(new Cell(-dx,64,-dz)));
            assertTrue(observed.stream().noneMatch(c -> c.y() < 63));
        }
    }

    @Test void supportIsBasedOnTheSoleAndNeverExtrapolatedMidair() {
        var slab = new Point(-12.2,-4.5,2.4);
        assertEquals(new Cell(-13,-4,2), Senses.feet(slab,true));
        assertEquals(new Cell(-13,-5,2), Senses.feet(slab,false));
        assertEquals(new Cell(3,83,-103), Senses.feet(new Point(3.3,82.875,-102.6),true));
        assertEquals(new Cell(0,63,0), Senses.feet(new Point(.2,63.000001,.9),true));
    }
}
