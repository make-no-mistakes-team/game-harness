package io.gameharness.player;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

/** Quote a reach from a real support before comparing sources. Mapping a
 * source doesn't mean the path to it, or even its front face, is open. */
final class Worksites {
    record Access(Cell stance,Cell screen,Point aim,int obscured,double cost) {}
    private record Pair(Cell stance,Cell target) {}
    private final Map<Pair,Integer> failed=new HashMap<>();
    private final Map<Cell,Integer> deferred=new HashMap<>();
    private final Map<Cell,Access> quoted=new HashMap<>();
    private List<Cell> stands;
    private Scene scene;
    private Function<Cell,Scene.Voxel> read;
    private ToDoubleFunction<Cell> danger;

    void begin(Scene s,Function<Cell,Scene.Voxel> read,ToDoubleFunction<Cell> danger) {
        if(scene!=null && (scene.life()!=s.life() || scene.visit()!=s.visit()
                || !scene.dimension().equals(s.dimension()))) {
            failed.clear();deferred.clear();
        }
        deferred.values().removeIf(t->t<=s.tick());
        scene=s;
        failed.values().removeIf(t->t<=s.tick());
        this.read=read;
        this.danger=danger;
        stands=null;
        quoted.clear();
    }

    void reject(Cell stance, Cell target) {
        failed.put(new Pair(stance,target),scene.tick()+140);
        quoted.remove(target);
    }

    void defer(Cell at,int tick) {
        if(at!=null)deferred.put(at,tick+320);
    }

    boolean investigate(Cell target) {
        for(var p:deferred.keySet())if(p.distance(target)<=4)return false;
        return true;
    }

    Access get(Cell target) { return quoted.get(target); }

    List<Cell> stances() {
        if(stands==null)stands=Navigation.workStances(read,scene.feet(),128,danger);
        return stands;
    }

    Access quote(Cell target,boolean travel) {
        if(quoted.containsKey(target))return quoted.get(target);
        var candidates=travel?stances():List.of(scene.feet());
        Access best=null;
        int order=0;
        for(var stance:candidates) {
            double walk=stance.horizontal(scene.feet())+.025*order++;
            if(best!=null && walk>=best.cost())continue;
            if(stance.down().equals(target) || stance.horizontal(target)>5.5)continue;
            if(failed.containsKey(new Pair(stance,target)))continue;
            Point eye=stance.equals(scene.feet())?scene.eye():new Point(stance.x()+.5,
                Navigation.height(read,stance)+1.62,stance.z()+.5);
            var view=price(read,stance,eye,target,walk);
            if(view!=null && (best==null || view.cost()<best.cost()))best=view;
        }
        quoted.put(target,best);
        return best;
    }

    static boolean foliage(Scene.Voxel v) {
        return v!=null && v.support() && v.id().endsWith("_leaves");
    }

    static boolean removableScreen(Scene.Voxel v) {
        if(v==null)return false;
        if(foliage(v) || v.id().equals("mangrove_roots") && v.support())return true;
        return v.surface()==Scene.Surface.PASSABLE && switch(v.id()) {
            case "short_grass","tall_grass","fern","large_fern","vine" -> true;
            default -> false;
        };
    }

    static boolean canClearFor(Scene.Voxel target,Scene.Voxel screen) {
        if(removableScreen(screen))return true;
        if(target==null || screen==null || !Outcrops.rock(target.id()))return false;
        if(GroundCheck.soil(screen))return true;
        return target.id().endsWith("_ore") && Deliberation.source("stone",screen.id());
    }

    static Access price(Function<Cell,Scene.Voxel> read,Cell feet,Point eye,Cell target,double walk) {
        if(feet.down().equals(target))return null;
        // Test a near interior point first. A player can reach a face
        // while the middle of the voxel is well beyond arm's length.
        Point center=target.center();
        if(center.distance(eye)>5.2)return null;
        Point near=new Point(Math.clamp(eye.x(),target.x()+.18,target.x()+.82),
            Math.clamp(eye.y(),target.y()+.18,target.y()+.82),
            Math.clamp(eye.z(),target.z()+.18,target.z()+.82));
        Access best=ray(read,feet,eye,target,near,walk);
        if(best!=null && best.screen()==null && best.obscured()==0)return best;
        var middle=ray(read,feet,eye,target,center,walk);
        return best==null || middle!=null && middle.cost()<best.cost() ? middle : best;
    }

    private static Access ray(Function<Cell,Scene.Voxel> read,Cell feet,Point eye,Cell target,Point aim,double walk) {
        double range=aim.distance(eye);
        if(range>4.36)return null;
        final class Ray implements OpticalSweep.Beam {
            Cell first;
            int missing, cuts;
            public boolean through(int x,int y,int z) {
                var cell=new Cell(x,y,z);
                if(cell.equals(target))return true;
                var block=read.apply(cell);
                if(block==null) {missing++;return true;}
                if(block.surface()==Scene.Surface.AIR || block.id().equals("contact_air"))return true;
                if(!canClearFor(read.apply(target),block) || cell.equals(feet.down()) || ++cuts>2)return false;
                if(first==null)first=cell;
                return true;
            }
        }
        var ray=new Ray();
        if(!new OpticalSweep(eye,0,0,70,1,5).trace(aim,ray))return null;
        return new Access(feet,ray.first,aim,ray.missing,walk+ray.cuts*2.7+ray.missing*1.6+range*.34);
    }
}
