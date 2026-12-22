package io.gameharness.player;

import java.util.function.Function;

/** An observed destination can justify crossing a stretch of open
 * water. Aim along the crossing. Choose each stroke using the surface
 * and clearance actually observed. Preserve a return to the entry bank. */
final class SurfaceCrossing {
    private Cell entry,goal,water,landing,question;
    private double best;
    private int advanced;
    private boolean returning;
    private String reason;

    String reason(){return reason;}
    Cell question(){return question;}
    boolean active(){return goal!=null;}
    void reset(){entry=goal=water=landing=question=null;returning=false;}

    static boolean surface(Function<Cell,Scene.Voxel> read,Cell at) {
        var liquid=read.apply(at);
        var head=read.apply(at.up());
        var high=read.apply(at.up().up());
        return liquid!=null && liquid.surface()==Scene.Surface.WATER && head!=null && head.clear()
            && high!=null && high.clear();
    }

    // A cliff seen above water need not have an exit at water level.
    // For speculative surveys require a witnessed shoreline with a
    // usable second step, on the far side of the current bearing.
    static boolean hasBank(Function<Cell,Scene.Voxel> read,Cell from,Cell toward) {
        double range=from.horizontal(toward);
        if(range<3)return false;
        boolean shore=false;
        for(var dir:DIR) {
            var edge=from.plus(dir[0],-1,dir[1]);
            if(surface(read,edge) || surface(read,edge.down()))shore=true;
        }
        if(!shore)return false;
        int dx=toward.x()-from.x(),dz=toward.z()-from.z();
        for(int d=(int)Math.min(144,range+3);d>=Math.max(3,range*.55);d--) {
            for(int lateral=-3;lateral<=3;lateral++) {
                int x=(int)Math.round((dx*d-dz*lateral)/range);
                int z=(int)Math.round((dz*d+dx*lateral)/range);
                for(int y=-1;y<=1;y++) {
                    var p=from.plus(x,y,z);
                    var floor=read.apply(p.down());
                    if(floor==null || !floor.support() || !exit(read,p))continue;
                    for(var dir:DIR) {
                        var edge=p.plus(dir[0],-1,dir[1]);
                        if(surface(read,edge) || surface(read,edge.down()))return true;
                    }
                }
            }
        }
        return false;
    }

    private static double distance(Cell p,Point to){return p.base().horizontal(to);}

    boolean begin(Scene s,Function<Cell,Scene.Voxel> read,Cell target) {
        return begin(s,read,target,false);
    }

    boolean begin(Scene s,Function<Cell,Scene.Voxel> read,Cell target,boolean selected) {
        if(target==null || s.health()<10 || s.burning() || s.wet() || !s.grounded()
                || s.hurt() || s.food()<6 || !Navigation.safe(read,s.feet())
                || target.horizontal(s.feet())<3 || target.horizontal(s.feet())>145
                || s.contacts().stream().anyMatch(c->c.hostile() && c.position().distance(s.position())<13))return false;
        Cell found=null;
        double gain=selected?.08:.38;
        for(int[] d:DIR) {
            for(int y=1;y<=2;y++) {
                Cell adjacent=s.feet().plus(d[0],-y,d[1]);
                if(!surface(read,adjacent))continue;
                double amount=s.feet().horizontal(target)-adjacent.horizontal(target);
                if(amount>gain){found=adjacent;gain=amount;}
            }
        }
        if(found==null)return false;
        // A visible dry step that is at least as useful avoids repeated
        // bank entries along a diagonal course.
        for(var d:DIR) {
            var adjacent=s.feet().plus(d[0],0,d[1]);
            if(selected || adjacent.horizontal(target)>found.horizontal(target)+.5)continue;
            if(Navigation.passable(read,s.feet(),adjacent) || Navigation.passable(read,s.feet(),adjacent.down()))
                return false;
        }
        entry=s.feet();goal=target;water=found;advanced=s.tick();
        best=distance(goal,s.position());returning=false;landing=null;
        return true;
    }

    /** The closest point on a headland may be a cliff. Price actual
     * water entries reachable on foot, including a detour around a cove. */
    static Cell launch(Scene s,Function<Cell,Scene.Voxel> read,Cell goal,java.util.List<Cell> stances) {
        Cell best=null;
        double score=Double.NEGATIVE_INFINITY;
        if(goal==null || s.health()<10 || s.burning() || s.wet() || s.hurt() || s.food()<6
                || s.contacts().stream().anyMatch(c->c.hostile() && c.position().distance(s.position())<13))return null;
        for(var from:stances) {
            double remaining=from.horizontal(goal);
            if(remaining>145 || remaining<3)continue;
            for(var d:DIR)for(int y=1;y<=2;y++) {
                var water=from.plus(d[0],-y,d[1]);
                if(!surface(read,water))continue;
                double gain=remaining-water.horizontal(goal);
                if(gain<.08)continue;
                var second=water.plus(d[0],0,d[1]);
                if(!surface(read,second))continue;
                double value=s.feet().horizontal(goal)-remaining+gain*5-from.horizontal(s.feet())*.30;
                if(value>score){best=from;score=value;}
            }
        }
        return best;
    }

    private static final int[][] DIR={{0,1},{0,-1},{1,0},{-1,0}};
    private static boolean exit(Function<Cell,Scene.Voxel> read,Cell foot) {
        if(!Navigation.safe(read,foot))return false;
        for(var d:DIR) {
            var adjacent=foot.plus(d[0],0,d[1]);
            if(Navigation.passable(read,foot,adjacent) || Navigation.passable(read,foot,adjacent.up()))return true;
        }
        return false;
    }

    Frame tick(Scene s,Function<Cell,Scene.Voxel> read,boolean permitted) {
        if(!active())return null;
        if(!permitted){reset();return null;}
        double fromBank=entry.base().horizontal(s.position());
        if(s.grounded() && !s.wet() && (landing!=null || fromBank>1.8 || returning)) {
            reset();return null;
        }
        if(s.hurt() || s.health()<8 || s.tick()-advanced>50) {
            if(returning && s.tick()-advanced>100) {reset();return null;}
            if(!returning) {returning=true;advanced=s.tick();best=fromBank;landing=null;}
        }
        Cell aim=returning?entry:goal;
        double remaining=distance(aim,s.position());
        if(remaining+.4<best){best=remaining;advanced=s.tick();}
        if(!s.wet() && s.grounded() && fromBank<1.6 && !returning) {
            if(!surface(read,water)){reset();return null;}
            question=water;
            reason="enter an observed open crossing";
            return new Frame(water.base(),false,false,false,aim.base(),Frame.Mode.TRAVEL,
                Frame.Action.NONE,null,null,-1);
        }

        Cell center=new Cell(s.position().cell().x(),water.y(),s.position().cell().z());
        Cell next=null,bank=null,unknown=null;
        double shortest=remaining+.15,nearest=remaining+1.5,unseen=remaining;
        for(var d:DIR) {
            var tile=center.plus(d[0],0,d[1]);
            double gap=tile.horizontal(aim);
            Cell shore=exit(read,tile.up())?tile.up():exit(read,tile.up().up())?tile.up().up():null;
            if(shore!=null && gap<nearest && (fromBank>2 || returning || gap+.2<remaining)
                    && (returning || !shore.equals(entry))) {
                bank=shore;nearest=gap;
            } else if(surface(read,tile) && gap<shortest) {
                next=tile;shortest=gap;
            } else if((read.apply(tile)==null || read.apply(tile.up())==null || read.apply(tile.up().up())==null) && gap<unseen){unknown=tile;unseen=gap;}
        }
        if(landing!=null && !exit(read,landing))landing=null;
        if(landing==null && bank!=null && (returning || nearest<remaining || next==null))landing=bank;
        if(landing!=null)next=landing;
        reason=landing!=null ? "climb onto a dry bank" : returning ? "return to visible entry"
            : next!=null ? "surface crossing toward the sighting" : "check the next stretch of water";
        question=next==null?unknown:next;
        Point gaze=next==null && unknown!=null?unknown.center():aim.base().plus(0,1,0);
        return new Frame(next==null?null:next.base(),false,true,false,gaze,
            next==null?Frame.Mode.INSPECT:Frame.Mode.TRAVEL,Frame.Action.NONE,null,null,-1);
    }
}
