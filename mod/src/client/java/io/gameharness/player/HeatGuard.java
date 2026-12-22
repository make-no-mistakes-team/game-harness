package io.gameharness.player;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;

/** Fluid can spread between finding a route and using the next step.
 * Keep observed sources across turns until contradicted by a fresh ray. */
final class HeatGuard {
    private final Set<Cell> heat=new HashSet<>();
    private Cell escaping;
    private int started;

    void reset(){heat.clear();escaping=null;}
    void update(Scene s) {
        for(var seen:s.observations()) {
            var id=seen.block().id();
            if(id.equals("lava") || id.equals("fire") || id.equals("soul_fire"))heat.add(seen.cell());
            else if(!id.startsWith("contact_"))heat.remove(seen.cell());
        }
        heat.removeIf(p->p.distance(s.feet())>24);
    }

    private double distance(Cell feet) {
        double nearest=Double.POSITIVE_INFINITY;
        for(var flame:heat) {
            if(flame.y()<feet.y()-1 || flame.y()>feet.y()+4)continue;
            nearest=Math.min(nearest,feet.horizontal(flame));
        }
        return nearest;
    }

    boolean unsafe(Cell feet) {return distance(feet)<=1;}
    double penalty(Cell feet) {
        return Math.max(0,2.4-distance(feet))*4;
    }
    boolean threatens(Point from) {
        for(var flame:heat) if(flame.y()>=from.y()-1.5 && flame.y()<=from.y()+4
                && from.horizontal(flame.center())<(flame.y()>from.y()+.5 ? 2.35 : 1.27))return true;
        return false;
    }

    Frame escape(Scene s,Function<Cell,Scene.Voxel> read) {
        if(s.wet()) {escaping=null;return null;}
        if(escaping!=null && (s.tick()-started>14 || !Navigation.safe(read,escaping)
                || escaping.equals(s.feet()) && escaping.base().horizontal(s.position())<.4))
            escaping=null;
        if(!threatens(s.position()) && !(s.burning() && distance(s.feet())<5) && escaping==null)return null;
        if(escaping==null || s.grounded()) {
            Cell choice=null;
            double best=Double.NEGATIVE_INFINITY;
            double current=distance(s.feet());
            for(int[] d:SIDES)for(int y:new int[]{0,-1,1}) {
                Cell step=s.feet().plus(d[0],y,d[1]);
                if(!Navigation.safe(read,step))continue;
                if(Navigation.safe(read,s.feet())) {
                    if(!Navigation.passable(read,s.feet(),step))continue;
                } else if(!s.burning() || y<0 || !clear(read.apply(s.feet().up().up())))continue;
                double away=distance(step);
                if(away<current || away<=1 && away==current)continue;
                double score=Math.min(6,away)*2-Math.abs(y)*.4+(step.equals(escaping)?1:0);
                if(score>best){best=score;choice=step;}
            }
            if(choice!=null && !choice.equals(escaping)){escaping=choice;started=s.tick();}
            if(choice==null)escaping=null;
        }
        if(escaping==null)return new Frame(null,false,s.burning(),true,null,Frame.Mode.DEFEND,Frame.Action.NONE,null,null,-1);
        boolean up=Navigation.height(read,escaping)-s.position().y()>.6;
        return new Frame(escaping.base(),false,s.burning() || up,false,escaping.base().plus(0,1.2,0),
            Frame.Mode.TRAVEL,Frame.Action.NONE,null,null,-1);
    }
    private static boolean clear(Scene.Voxel v){return v!=null && v.clear();}
    private static final int[][] SIDES={{1,0},{-1,0},{0,1},{0,-1}};
}
