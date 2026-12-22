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
    private final Map<Region,Integer> checked=new HashMap<>();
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
            checked.put(Region.of(s.feet().down()),s.tick());
            checked.put(Region.of(s.feet()),s.tick());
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
        checked.put(region,tick);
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
            if(s.tick()-checked.getOrDefault(entry.getKey(),-10000)<2400)continue;
            // Flat, tiny patches are weak evidence. Price a larger wall
            // or an opening below the approach before a bare pebble.
            int span=face.high-face.low;
            if(span==0 && face.points.size()<5)continue;
            Cell near=null;
            double range=Double.POSITIVE_INFINITY;
            int samples=0;
            for(var p:face.points) {
                double d=p.distance(s.feet());
                if(d>176 || d>=range && samples>=4)continue;
                var cell=map.read(p);
                if(cell==null || !rock(cell.id()))continue;
                samples++;
                if(d<range){near=p;range=d;}
            }
            if(near==null || samples<2)continue;
            double score=Math.min(5,span)*2+Math.log1p(face.points.size())*2-range*.20;
            if(score>best) {best=score;answer=near;}
        }
        if(answer!=null) {
            held=answer;material=name;advanced=s.tick();remaining=answer.distance(s.feet());
        }
        return answer;
    }
}
