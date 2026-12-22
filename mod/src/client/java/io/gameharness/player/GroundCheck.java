package io.gameharness.player;

import java.util.function.Function;
import java.util.List;

/**
 * Test a shallow bank when exposure has yielded no usable rock.
 * Cut only observed soil, one column ahead. Never use a distribution
 * estimate as evidence of rock or continue under the player's feet.
 */
final class GroundCheck {
    private static final int[][] SIDES={{0,1},{1,0},{0,-1},{-1,0}};
    private int requested=-1,previous=-1,started,dx,dz,depth,asked;
    private Cell searchFrom;
    // The survey can finish when the first stone is exposed, but the
    // route home remains occupied until we emerge. Other activities
    // must not spend that floor or put a station in the headroom.
    private final java.util.Set<Cell> stairs=new java.util.HashSet<>();
    private Cell surface;
    private boolean descended;

    void observe(Scene s) {
        if(surface==null || !s.grounded() || s.menu())return;
        if(s.feet().y()<surface.y())descended=true;
        if(s.feet().horizontal(surface)>15 || descended && s.feet().y()>=surface.y()) {
            surface=null;stairs.clear();descended=false;
        }
    }

    boolean reserved(Cell block) {return stairs.contains(block.up());}
    boolean obstructs(Cell block) {
        return stairs.contains(block) || stairs.contains(block.down()) || stairs.contains(block.down().down());
    }
    Cell returnTo(Scene s) {
        return surface!=null && descended && s.feet().y()<surface.y()?surface:null;
    }
    private Cell entry,probe,lastQuestion,spent;
    private String reason;
    private Cell target;

    String reason() {return reason;}
    Cell target() {return target;}
    boolean active(){return entry!=null;}

    void reset() {
        entry=probe=spent=lastQuestion=surface=null;stairs.clear();descended=false;
        previous=requested=-1;
    }

    private void retire() {
        spent=entry;
        entry=lastQuestion=probe=null;
        requested=-1;
    }

    static boolean soil(Scene.Voxel v) {
        return v!=null && v.surface()==Scene.Surface.SOLID &&
            switch(v.id()) {
                case "dirt","coarse_dirt","grass_block","podzol","rooted_dirt" -> true;
                default -> false;
            };
    }

    private static boolean dry(Function<Cell,Scene.Voxel> read,Cell at) {
        for(int x=-1;x<=1;x++)for(int z=-1;z<=1;z++)for(int y=-1;y<=1;y++) {
            var v=read.apply(at.plus(x,y,z));
            if(v==null)continue;
            if(v.surface()==Scene.Surface.DANGER || v.surface()==Scene.Surface.WATER
                    || v.id().equals("sand") || v.id().equals("gravel"))return false;
        }
        return true;
    }

    Cell offer(Scene scene,Policy policy,Function<Cell,Scene.Voxel> read) {
        if(previous<0 || scene.tick()-previous>80)requested=-1;
        previous=scene.tick();
        if(requested<0){requested=scene.tick();searchFrom=scene.feet();}
        if(!policy.permits("mine") || !policy.permits("travel") || !scene.dimension().endsWith(":overworld")
                || Deliberation.pick(scene,"stone")==null)return null;
        if(active())return entry;
        if((scene.tick()-requested<90 && scene.feet().horizontal(searchFrom)<4) || !safe(scene) || spent!=null && spent.horizontal(scene.feet())<14
                || !Navigation.safe(read,scene.feet()))return null;
        double best=-Double.MAX_VALUE;
        double angle=Math.toRadians(scene.yaw());
        Cell next=null;
        for(var d:SIDES) {
            var edge=scene.feet().plus(d[0],0,d[1]);
            if(!soil(read.apply(edge.down())) || !Navigation.passable(read,scene.feet(),edge)
                    || !dry(read,edge.down()) || !dry(read,edge))continue;
            double value=-d[0]*Math.sin(angle)+d[1]*Math.cos(angle);
            if(soil(read.apply(edge.plus(d[0],-1,d[1]))))value+=1;
            if(value>best){best=value;next=edge;}
        }
        return next;
    }

    private static boolean safe(Scene s) {
        return s.grounded() && !s.wet() && !s.burning() && !s.hurt() && s.health()>=12
            && s.contacts().stream().noneMatch(c->c.hostile() && c.position().distance(s.position())<12);
    }

    private Frame ask(Scene s,Cell at) {
        if(!at.equals(lastQuestion)){lastQuestion=at;asked=s.tick();}
        if(s.tick()-asked>=28)return stop();
        reason="verify the next step beneath the exposed face";target=at;
        // The near rim masks the bottom of a one-block opening. Check
        // the far half of its floor, then edge forward on our own tread.
        if(at.equals(probe.down().down())) {
            Point rim=s.feet().base().plus(.23*dx,0,.23*dz);
            Point floor=at.center().plus(.23*dx,.44,.23*dz);
            if(s.tick()-asked>=3 && s.position().horizontal(rim)>.11) {
                target=s.feet();
                return new Frame(rim,false,false,true,floor,Frame.Mode.INSPECT,Frame.Action.NONE,null,null,-1);
            }
            return Frame.look(floor);
        }
        return Frame.look(at.center());
    }
    private Frame stop(){ retire();return null; }

    Frame act(Scene s,Policy policy,Function<Cell,Scene.Voxel> read,Cell start) {
        if(!safe(s) || !policy.permits("mine") || !policy.permits("travel")
                || Deliberation.pick(s,"stone")==null)return stop();
        var feet=s.feet();
        if(!active()) {
            if(feet.horizontal(start)!=1 || feet.y()!=start.y() || !soil(read.apply(start.down()))
                    || !Navigation.passable(read,feet,start))return null;
            entry=feet;started=s.tick();depth=0;
            if(surface==null || !descended) {surface=feet;stairs.clear();}
            stairs.add(feet);
            dx=start.x()-entry.x();dz=start.z()-entry.z();probe=start;
        }
        if(s.tick()-started>310 || depth>=5)return stop();
        var origin=entry.plus(dx*depth,-depth,dz*depth);
        // The centre may cross the edge one tick before gravity takes
        // over. Keep steering to the verified lower step until touchdown.
        if(feet.equals(probe) && Navigation.passable(read,origin,probe.down())) {
            target=probe.down();reason="finish crossing the lip";
            return new Frame(target.base(),false,false,false,probe.down().center(),Frame.Mode.INSPECT,Frame.Action.NONE,null,null,-1);
        }
        if(!feet.equals(origin) && !feet.equals(probe.down()))return stop();
        if(!dry(read,probe) || !dry(read,probe.down()))return stop();
        if(feet.equals(probe.down())) {
            if(!Navigation.passable(read,feet,origin))return stop();
            depth++;
            if(depth>=5)return stop();
            probe=feet.plus(dx,0,dz);
            return act(s,policy,read,start);
        }
        if(!Navigation.safe(read,feet) || depth>0 && !Navigation.passable(read,feet,feet.plus(-dx,1,-dz)))return stop();
        for(Cell cell:List.of(probe.up(),probe,probe.down())) {
            var v=read.apply(cell);
            if(v==null)return ask(s,cell);
            if(v.clear() && !Worksites.removableScreen(v))continue;
            if(!soil(v) && !Worksites.removableScreen(v))return stop();
            if(s.position().horizontal(cell.base())<.85) {
                target=feet;reason="centre on the supporting step";
                return new Frame(feet.base(),false,false,true,cell.center(),Frame.Mode.INSPECT,Frame.Action.NONE,null,null,-1);
            }
            target=cell;reason="expose a shallow face from the adjacent step";
            return new Frame(null,false,false,false,cell.center(),Frame.Mode.INTERACT,Frame.Action.MINE,null,cell,-1);
        }
        var support=read.apply(probe.down().down());
        if(support==null)return ask(s,probe.down().down());
        if(!soil(support) || !Navigation.passable(read,feet,probe.down())
                || !Navigation.passable(read,probe.down(),feet))return stop();
        stairs.add(probe.down());
        target=probe.down();reason="step down with an observed return";
        return new Frame(target.base(),false,false,false,probe.down().center(),Frame.Mode.INSPECT,Frame.Action.NONE,null,null,-1);
    }
}
