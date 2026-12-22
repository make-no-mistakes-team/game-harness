package io.gameharness.player;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/** One-way access is a separate decision from reversible path search.
 * A missing tread can authorize looking over a lip, never walking off it. */
final class Descent {
    record Lip(Cell from,Cell column) {}
    record Option(Lip lip,Cell floor,double score) {}
    private static final int[][] SIDES={{1,0},{0,1},{-1,0},{0,-1}};
    private final Set<Lip> surveyed=new HashSet<>();
    private final java.util.Map<Cell,Integer> used=new java.util.HashMap<>();
    private Lip checking;
    void landed(Cell at,int tick) {
        used.put(at,tick);
    }
    private int since;

    void reset() { surveyed.clear();used.clear();checking=null; }

    private static boolean clear(Scene.Voxel v) { return v!=null && v.clear(); }

    // Reject a hole or dead end. Require a second connected dry tread
    // and no observed flame or fluid in the landing footprint.
    static boolean exit(Function<Cell,Scene.Voxel> read,Cell feet) {
        boolean out=false;
        for(var d:SIDES) {
            var next=feet.plus(d[0],0,d[1]);
            for(int y=-1;y<=1;y++) {
                var v=read.apply(next.plus(0,y,0));
                if(v!=null && (v.surface()==Scene.Surface.DANGER || v.surface()==Scene.Surface.WATER))return false;
            }
            if(Navigation.passable(read,feet,next) || Navigation.passable(read,feet,next.down())
                    || Navigation.passable(read,feet,next.up()))out=true;
        }
        return out;
    }

    static Cell landing(Function<Cell,Scene.Voxel> read,Lip lip) {
        var top=lip.column();
        if(lip.from().horizontal(top)!=1 || lip.from().y()!=top.y() || !Navigation.safe(read,lip.from())
            || !clear(read.apply(top.up())))return null;
        for(int i=0;i<=3;i++) {
            Cell feet=top.plus(0,-i,0);
            if(!clear(read.apply(feet)))return null;
            var floor=read.apply(feet.down());
            if(floor==null)return null;
            if(floor.clear())continue;
            double fall=Navigation.height(read,lip.from())-Navigation.height(read,feet);
            return fall>1.2 && fall<=3 && Navigation.safe(read,feet) && exit(read,feet) ? feet:null;
        }
        return null;
    }

    Option find(Scene scene,Function<Cell,Scene.Voxel> read,List<Cell> stances,Cell goal,
                ToDoubleFunction<Cell> danger) {
        if(!scene.grounded() || scene.hurt() || scene.wet() || scene.burning() || scene.health()<12
                || scene.contacts().stream().anyMatch(c->c.hostile() && c.position().distance(scene.position())<10))return null;
        // A short drop can land safely but lead straight back upstairs.
        // Price both reachable regions against the same physical goal.
        used.values().removeIf(t->scene.tick()-t>400);
        double walking=scene.feet().distance(goal);
        for(var pad:stances)walking=Math.min(walking,pad.distance(goal));
        if(walking<1.6)return null;
        Option best=null;
        for(var from:stances) {
            if(from.y()<=goal.y()+1 || scene.feet().horizontal(from)>6 || danger.applyAsDouble(from)>0)continue;
            for(var d:SIDES) {
                Cell column=from.plus(d[0],0,d[1]);
                if(!clear(read.apply(column)) || !clear(read.apply(column.down()))
                        || !clear(read.apply(column.up())))continue;
                Lip lip=new Lip(from,column);
                var floor=landing(read,lip);
                if(floor==null && (surveyed.contains(lip) || !uncertain(read,column)))continue;
                if(floor!=null && (used.containsKey(floor) || danger.applyAsDouble(floor)>0))continue;
                if(column.horizontal(goal)>scene.feet().horizontal(goal)+2)continue;
                double score=scene.feet().horizontal(from)+column.horizontal(goal)*.78
                    + (floor==null ? 5 : .35*Math.abs(floor.y()-goal.y()));
                if(floor!=null) {
                    if(floor.distance(goal)>walking+4)continue;
                    var continuation=Navigation.plan(read,floor,goal,1.5,35,
                        q->q.y()>=from.y()?Double.POSITIVE_INFINITY:danger.applyAsDouble(q));
                    var steps=continuation.steps();
                    double remaining=(steps.isEmpty()?floor:steps.getLast()).distance(goal);
                    if(remaining+.4>=walking)continue;
                    score+=remaining+continuation.cost()*.15;
                }
                if(best==null || score<best.score())best=new Option(lip,floor,score);
            }
        }
        return best;
    }

    private static boolean uncertain(Function<Cell,Scene.Voxel> read,Cell column) {
        for(int i=2;i<=4;i++) {
            var p=column.plus(0,-i,0);
            var v=read.apply(p);
            if(v==null)return true;
            if(v.support())return i>=3;
            if(!v.clear())return false;
        }
        return false;
    }

    Frame step(Scene s,Function<Cell,Scene.Voxel> read,Lip lip) {
        if(!s.feet().equals(lip.from()) || !s.grounded() || s.hurt() || s.wet() || s.health()<12
                || s.burning() || s.contacts().stream().anyMatch(c->c.hostile() && c.position().distance(s.position())<10))return null;
        var floor=landing(read,lip);
        Point sight=lip.column().base().plus(0,-3,0);
        if(floor==null) {
            if(!uncertain(read,lip.column()) || surveyed.contains(lip))return null;
            if(!lip.equals(checking)){checking=lip;since=s.tick();}
            if(s.tick()-since>=18){surveyed.add(lip);checking=null;return null;}
            return Frame.look(sight);
        }
        checking=null;
        Point from=lip.from().base();
        // Centre across the edge before committing to the landing.
        double side=lip.column().x()==lip.from().x()?s.position().x()-from.x():s.position().z()-from.z();
        if(Math.abs(side)>.22)
            return new Frame(from,false,false,true,sight,Frame.Mode.INSPECT,Frame.Action.NONE,null,null,-1);
        return new Frame(floor.base(),false,false,false,sight,Frame.Mode.INSPECT,Frame.Action.NONE,null,null,-1);
    }
}
