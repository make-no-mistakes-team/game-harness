package io.gameharness.player;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Select a place to stand inside a revealed natural passage. A visible
 * cliff contributes a direction, never an assumed floor behind it.
 * Retire views on actual arrival. Fresh branches keep their own value.
 */
final class CaveSurvey {
    private static final int[][] SIDES={{0,1},{1,0},{0,-1},{-1,0}};
    private final Map<Cell,Integer> visited=new HashMap<>();
    // Crossing a passage surveys a neighborhood even when another
    // intention owns the walk. Index actual ground, including detours.
    private final java.util.Set<Cell> traversed=new java.util.HashSet<>();
    private static Cell region(Cell at){return new Cell(at.x()>>2,at.y()>>1,at.z()>>2);}
    void observe(Scene s) {
        if(s.grounded() && !s.menu())traversed.add(region(s.feet()));
    }
    boolean surveyed(Cell at) {return traversed.contains(region(at));}
    private Cell held;
    private double closest;
    private int advanced;
    private String material;

    void reset(){visited.clear();traversed.clear();held=null;}

    private boolean checked(Cell at,int tick) {
        for(int x=-2;x<=2;x++)for(int z=-2;z<=2;z++)for(int y=-1;y<=1;y++) {
            if(x*x+y*y+z*z>5)continue;
            if(visited.getOrDefault(at.plus(x,y,z),-10000)+1200>tick)return true;
        }
        return false;
    }

    void retire(Cell at,int tick) {
        visited.put(at,tick);
        if(at.equals(held))held=null;
    }

    boolean active(Cell at,String name) {
        return held!=null && held.equals(at) && name.equals(material);
    }

    private static boolean rock(Scene.Voxel v){return v!=null && Outcrops.rock(v.id());}
    private static boolean roof(Function<Cell,Scene.Voxel> read,Cell feet) {
        for(int i=2;i<=7;i++) {
            var v=read.apply(feet.plus(0,i,0));
            if(v!=null && !v.clear())return rock(v) || GroundCheck.soil(v);
        }
        return false;
    }

    Cell choose(Scene s,Function<Cell,Scene.Voxel> read,List<Cell> stances,String name) {
        if(held!=null && name.equals(material)) {
            double gap=s.feet().distance(held);
            if(gap+1<=closest) {closest=gap;advanced=s.tick();}
            if(Navigation.safe(read,held) && s.tick()-advanced<=74)return held;
            retire(held,s.tick());
        }
        if(!s.grounded())return null;
        Cell answer=null;
        double best=Double.NEGATIVE_INFINITY;
        int order=0;
        for(var pad:stances) {
            order++;
            if(surveyed(pad) || pad.distance(s.feet())<2 || !rock(read.apply(pad.down())) || checked(pad,s.tick()))continue;
            boolean ceiling=roof(read,pad);
            int open=0,walls=0,questions=0;
            for(var side:SIDES) {
                for(int d=1;d<=4;d++) {
                    var p=pad.plus(side[0]*d,0,side[1]*d);
                    var v=read.apply(p.up());
                    if(v==null){questions++;break;}
                    if(rock(v)){walls++;break;}
                    if(!v.clear())break;
                    if(d==2)open++;
                }
            }
            if(!ceiling && (walls<2 || pad.y()>s.feet().y()-2))continue;
            if(questions==0 && pad.y()>=s.feet().y() && walls<2)continue;
            double score=(ceiling?6:0)+open+questions*1.5+Math.min(5,s.feet().y()-pad.y())*.8
                -order*.024-Math.max(0,pad.horizontal(s.feet())-9)*.3;
            if(score>best){best=score;answer=pad;}
        }
        if(answer!=null) {
            held=answer;material=name;advanced=s.tick();closest=s.feet().distance(held);
        }
        return answer;
    }

    /** At the next stance, look down a passage, not at the arrived tile.
     * Sample unknowns only through the usual first-person view. */
    Point question(Scene s,Function<Cell,Scene.Voxel> read) {
        double best=Double.NEGATIVE_INFINITY;
        Point answer=null;
        for(var side:SIDES) {
            double yaw=Math.toDegrees(Math.atan2(-side[0],side[1]));
            double score=-Math.abs(MotionGesture.wrap(s.yaw()-yaw))/50;
            for(int d=1;d<=8;d++) {
                var cell=s.feet().plus(side[0]*d,1-d/5,side[1]*d);
                var v=read.apply(cell);
                if(v==null)score+=3;
                else if(!v.clear())break;
                if(++score>best){answer=cell.center();best=score;}
                if(v==null)break;
            }
        }
        return answer;
    }
}
