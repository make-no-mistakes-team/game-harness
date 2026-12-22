package io.gameharness.player;

import java.util.ArrayDeque;

/** Evidence window independent of policy, heading, order and path IDs.
 * Only displacement or a verified change in the world can rescue a
 * journey. The clock also covers gaps between successive requests. */
final class Progress {
    record Sample(int tick,Point point,boolean attempted) {}
    record Result(String state,int ticks,double travel,double extent) {
        boolean revise() { return !state.equals("clear"); }
    }
    private final ArrayDeque<Sample> samples=new ArrayDeque<>();
    private Result result=new Result("clear",0,0,0);
    private int life,visit;
    Result result(){ return result; }

    Result observe(Scene scene,Frame last,String effect) {
        if(scene.life()!=life || scene.visit()!=visit || scene.menu()
                || effect.startsWith("gained ") || effect.startsWith("removed ")
                || effect.equals("ate") || effect.equals("safety improved")) {
            life=scene.life();visit=scene.visit();samples.clear();
        }
        var point=scene.position();
        samples.addLast(new Sample(scene.tick(),point,last!=null && last.move()!=null));
        while(scene.tick()-samples.getFirst().tick()>114)samples.removeFirst();
        double distance=0,extent=0;
        int walked=0;
        var prev=point;
        var it=samples.descendingIterator();
        while(it.hasNext()) {
            var a=it.next();
            if(a.attempted())walked++;
            distance+=a.point().horizontal(prev);
            extent=Math.max(extent,a.point().horizontal(point));
            int age=scene.tick()-a.tick();
            if(age>=30 && walked>=20 && extent<.90)
                return result=new Result("pinned",age,distance,extent);
            if(age>=90 && walked>=54 && extent<=4.6 && distance>9 && point.distance(a.point())<=2)
                return result=new Result("circling",age,distance,extent);
            prev=a.point();
        }
        return result=new Result("clear",scene.tick()-samples.getFirst().tick(),distance,extent);
    }
}
