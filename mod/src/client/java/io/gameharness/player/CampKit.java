package io.gameharness.player;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Track the table we placed through use, pickup and departure. A
 * historical table may be used, but its presence is not ownership. */
final class CampKit {
    private static final int[][] SIDES={{1,0},{-1,0},{0,1},{0,-1}};
    private final java.util.Map<Cell,Integer> refused=new java.util.HashMap<>();
    private Cell issued,owned,collect;
    private Cell candidate;
    private int attempts;

    void feedback(Frame order,Motion.Applied actual,int tick) {
        if(order.action()!=Frame.Action.USE || order.item()==null || order.block()==null
                || !("crafting_table".equals(order.item()) || "furnace".equals(order.item()))) {
            candidate=null;attempts=0;return;
        }
        Cell site=order.block().up();
        if(!site.equals(candidate)) {candidate=site;attempts=0;}
        if(actual.action()==Frame.Action.USE) {attempts=0;return;}
        if(++attempts>=26 || actual.result().equals("placement occupied") || actual.result().equals("missing support"))
            refused.put(site,tick+180);
    }
    boolean available(Cell site,int tick) {return refused.getOrDefault(site,0)<=tick;}
    private int original,at,until;

    void reset(){issued=owned=collect=candidate=null;attempts=0;refused.clear();}
    Cell table(){return owned;}
    Cell pickup(){return collect;}

    void observe(Scene s,Frame prior,WorldMemory memory) {
        if(s.menu())return;
        int tables=s.count("crafting_table");
        if(prior!=null && prior.action()==Frame.Action.USE && prior.block()!=null
                && "crafting_table".equals(prior.item()) && issued==null && original>0) {
            issued=prior.block().up();
            at=s.tick();
        }
        if(issued!=null) {
            var v=memory.geometry(issued);
            if(tables<original && v!=null && v.id().equals("crafting_table") && memory.lastSeen(issued)>=at) {
                owned=issued;issued=null;collect=null;
            } else if(s.tick()-at>12)issued=null;
        }
        if(owned!=null && memory.lastSeen(owned)==s.tick()
                && !memory.read(owned).id().equals("crafting_table")) {
            if(prior!=null && prior.action()==Frame.Action.MINE && owned.equals(prior.block())) {
                collect=owned;until=s.tick()+42;
            }
            owned=null;
        }
        if(tables>0 || s.tick()>until)collect=null;
        if(issued==null)original=tables;
    }

    /** At least one known escape must survive placement. An adjacent
     * lower tread or upper shelf can also serve as the exit. */
    static List<Cell> positions(Function<Cell,Scene.Voxel> read,Cell feet) {
        return positions(read,feet,false);
    }

    static List<Cell> positions(Function<Cell,Scene.Voxel> read,Cell feet,boolean uncover) {
        var result=new ArrayList<Cell>();
        // The player can set a station on an adjacent shelf below
        // eye height. Try level positions first and preserve another exit.
        for(int rise=0;rise<=(uncover?0:1);rise++)for(var dir:SIDES) {
            var spot=feet.plus(dir[0],rise,dir[1]);
            if(!Navigation.safe(read,spot))continue;
            if(uncover) {
                if(!Navigation.thinSnow(read.apply(spot)))continue;
            } else if(read.apply(spot).surface()!=Scene.Surface.AIR ||
                    read.apply(spot.down()).surface()!=Scene.Surface.SOLID)continue;
            for(var side:SIDES) {
                if(side==dir)continue;
                var escape=feet.plus(side[0],0,side[1]);
                if(Navigation.passable(read,feet,escape) || Navigation.passable(read,feet,escape.up())
                        || Navigation.passable(read,feet,escape.down())) {
                    result.add(spot);
                    break;
                }
            }
        }
        return result;
    }
}
