package io.gameharness.player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** An ore search can use the shape of an exposed face, even when no
 * matching ore has yet been seen. The evidence comes entirely from
 * first-person rays. Coordinates always identify a real observation. */
final class Outcrops {
    private static final class Face {
        int low=Integer.MAX_VALUE,high=Integer.MIN_VALUE;
        final List<Cell> points=new ArrayList<>();
        void add(Cell p) {
            points.add(p);low=Math.min(low,p.y());high=Math.max(high,p.y());
        }
    }

    private record Region(int x,int y,int z) {
        static Region of(Cell at) {return new Region(at.x()>>3,at.y()>>3,at.z()>>3);}
    }
    private final Map<Region,Face> faces=new HashMap<>();
    private final java.util.Set<Region> checked=new java.util.HashSet<>();
    private Cell held;
    private double remaining;
    private int advanced;
    private String material;

    static boolean rock(String id) {
        return switch(id) {
            case "stone","deepslate","granite","andesite","diorite","tuff","dripstone_block" -> true;
            default -> id.endsWith("_ore");
        };
    }

    void reset(){faces.clear();checked.clear();held=null;}

    void observe(Scene s) {
        if(s.grounded() && !s.menu()) {
            checked.add(Region.of(s.feet().down()));
            checked.add(Region.of(s.feet()));
        }
        for(var sample:s.observations()) {
            if(!rock(sample.block().id()))continue;
            var p=sample.cell();
            var face=faces.computeIfAbsent(Region.of(p),key->new Face());
            if(face.points.size()<64 && !face.points.contains(p))face.add(p);
        }
    }

    void retire(Cell at,int tick) {
        var region=Region.of(at);
        checked.add(region);
        if(at.equals(held))held=null;
    }

    boolean active(Cell at,String name) {
        return held!=null && held.equals(at) && name.equals(material);
    }

    Cell choose(Scene s,WorldMemory map,String name) {
        if(held!=null && name.equals(material)) {
            double gap=s.feet().distance(held);
            if(gap+2<remaining){advanced=s.tick();remaining=gap;}
            var v=map.read(held);
            if(v!=null && rock(v.id()) && s.tick()-advanced<=100)return held;
            retire(held,s.tick());
        }
        double best=Double.NEGATIVE_INFINITY;
        Cell answer=null;
        for(var entry:faces.entrySet()) {
            Face face=entry.getValue();
            // Passage survey and newly observed ore have their own
            // opportunities. Time alone adds no value to this rock face.
            if(checked.contains(entry.getKey()))continue;
            // Flat, tiny patches are weak evidence. Price a larger wall
            // or an opening below the approach before a bare pebble.
            int span=face.high-face.low;
            if(span==0 && face.points.size()<5)continue;
            Cell near=null,depth=null;
            int lowest=Integer.MAX_VALUE;
            boolean roofed=false;
            double range=Double.POSITIVE_INFINITY;
            int samples=0;
            for(var p:face.points) {
                double d=p.distance(s.feet());
                if(d>176 || d>=range && samples>=4 && p.y()>=lowest)continue;
                var cell=map.read(p);
                if(cell==null || !rock(cell.id()))continue;
                samples++;
                if(p.y()<lowest) {depth=p;lowest=p.y();}
                var above=map.geometry(p.up());
                if(above!=null && above.clear()) {
                    for(int i=3;i<=7;i++) {
                        var roof=map.geometry(p.plus(0,i,0));
                        if(roof!=null && (rock(roof.id()) || GroundCheck.soil(roof))) {
                            roofed=true;break;
                        }
                    }
                }
                if(d<range){near=p;range=d;}
            }
            if(near==null || samples<2)continue;
            double score=Math.min(5,span)*2+Math.log1p(face.points.size())*2-range*.20;
            // A well or cave lip exposes more new surfaces below it.
            // A distant wall still only earns an approach and a look.
            int drop=s.feet().y()-lowest;
            boolean lower=drop>=4 && (span>=2 || roofed);
            if(roofed)score+=9;
            if(lower)score+=Math.min(15,drop);
            if(score>best) {best=score;answer=lower?depth:near;}
        }
        if(answer!=null) {
            held=answer;material=name;advanced=s.tick();remaining=answer.distance(s.feet());
        }
        return answer;
    }
}
