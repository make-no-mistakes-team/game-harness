package io.gameharness.player;

import java.util.HashSet;
import java.util.Set;

/** A search has a geographic extent. Local detours do not redefine
 * forward, and returning along a bank does not complete the search. */
final class SurveyCourse {
    record Status(Cell origin,Cell destination,int requested,double reached,int diversions) {}
    private record Region(int x,int z) {}
    private final Set<Region> visited=new HashSet<>();
    private Cell origin,destination;
    private double bearing, farthest;
    private int requested,diversions,advanced;
    private String subject;
    private boolean explicit,complete;
    private Cell scanFrom,scoredAt,inland;
    private int assessed;
    private double sweepYaw;
    private int sector,dwell,scanTick;

    private static Region region(Cell p) {return new Region(p.x()>>3,p.z()>>3);}

    void reset(){origin=null;scanFrom=scoredAt=inland=null;visited.clear();subject=null;complete=false;}
    Status status(){return new Status(origin,destination,requested,farthest,diversions);}

    void observe(Scene s,Policy policy) {
        if(!s.grounded() || s.menu())return;
        var job=policy.goals().stream().filter(g->g.want()==Policy.Want.EXPLORE)
            .max(java.util.Comparator.comparingInt(Policy.Goal::priority)).orElse(null);
        int length=job==null ? 72 : job.count();
        String name=job==null ? "" : job.subject();
        Cell here=s.feet();
        visited.add(region(here));
        if(origin==null || !name.equals(subject) || length!=requested) {
            subject=name;explicit=job!=null;
            origin=here;requested=length;farthest=0;diversions=0;
            bearing=Math.toRadians(s.yaw());complete=false;
            destination=extend(here,bearing,length);
            advanced=s.tick();
        }
        double net=here.horizontal(origin);
        if(net>=farthest+1){farthest=net;advanced=s.tick();}
        if(!complete && net>=requested)complete=true;
        if(s.tick()-advanced>100) {
            // Search another sector from this point. Keep the original
            // distance obligation across a change in bearing.
            double best=Double.NEGATIVE_INFINITY,next=bearing;
            for(int i=-4;i<4;i++) {
                double b=bearing+i*Math.PI/4;
                double score=0;
                for(int d=8;d<=48;d+=8) {
                    var q=extend(here,b,d);
                    score+=(visited.contains(region(q))?-3:1)+(q.horizontal(origin)-net)/d;
                }
                if(score>best){best=score;next=b;}
            }
            bearing=next;advanced=s.tick();diversions++;
            destination=extend(here,bearing,Math.max(24,length));
        }
    }

    /** Look at broad sectors from a new vantage when no source is
     * known. Only actual headings settle a sector. A newly usable lead
     * interrupts this work, even before a full survey. */
    Point horizon(Scene s) {
        if(!s.grounded() || s.wet() || s.hurt() || s.menu())return null;
        if(scanFrom==null || s.feet().horizontal(scanFrom)>60) {
            scanFrom=s.feet();scanTick=s.tick();
            sweepYaw=s.yaw();sector=dwell=0;
        }
        if(sector>=3 || s.tick()-scanTick>=50 || s.feet().horizontal(scanFrom)>3)return null;
        double bearing=sweepYaw+92*(sector+1);
        if(Math.abs(MotionGesture.wrap(s.yaw()-bearing))<25 && Math.abs(s.pitch())<26) {
            if(++dwell>=3){sector++;dwell=0;}
        }
        return s.eye().plus(-24*Math.sin(Math.toRadians(bearing)),0,24*Math.cos(Math.toRadians(bearing)));
    }

    /** A search should turn away from a barren coast. Score observed
     * relief, rock and dry ground in broad sectors without querying a
     * biome or treating distant terrain as reachable. */
    Cell inland(Scene s,Cell fallback,WorldMemory memory) {
        Cell here=s.feet();
        if(scoredAt!=null && s.tick()-assessed<65 && scoredAt.horizontal(here)<12)
            return inland==null?fallback:inland;
        scoredAt=here;assessed=s.tick();
        var lands=memory.nearest(here,b->GroundCheck.soil(b) || rock(b),90,1600);
        double best=1;
        inland=null;
        for(var p:lands) {
            double gap=p.horizontal(here);
            if(gap<8 || visited.contains(region(p)))continue;
            double height=Math.abs(p.y()-here.y());
            double forward=(here.horizontal(fallback)-p.horizontal(fallback))/gap;
            // Keep the search on a coherent course across short legs.
            // A slight slope behind us cannot reverse the whole trip.
            if(forward<-.15 && !rock(memory.read(p)))continue;
            double score=(rock(memory.read(p))?6:1)+Math.min(10,height*.65)+Math.min(3,gap*.1)
                + forward*4;
            if(score>best) {best=score;inland=p;}
        }
        return inland==null?fallback:inland;
    }

    private static boolean rock(Scene.Voxel v) {return v!=null && Outcrops.rock(v.id());}

    private static Cell extend(Cell from,double angle,int distance) {
        return from.plus((int)Math.round(-distance*Math.sin(angle)),0,(int)Math.round(distance*Math.cos(angle)));
    }
    boolean satisfied(String name){return explicit && complete && name.equals(subject);}
    Cell toward(Scene s){
        if(origin==null)return s.feet();
        if(!complete)return destination;
        // A fulfilled search no longer outranks useful work. If the
        // player still lacks a source, continue beyond the explored rim.
        return extend(s.feet(),bearing,40);
    }
    double revisiting(Cell feet,Cell step) {
        return visited.contains(region(step)) && !region(feet).equals(region(step)) ? 1.3:0;
    }
}
