package io.gameharness.player;

import java.util.function.Function;

/** An item in flight is a lead. Its observed column can reveal a place
 * to catch it or a raised ledge to inspect. Only inventory proves gain. */
final class DropAccess {
    record Plan(Cell feet,Cell shelf) {}

    static Plan below(Point item,Function<Cell,Scene.Voxel> read) {
        Cell p=item.cell();
        for(int i=0;i<10;i++,p=p.down()) {
            var v=read.apply(p);
            if(v==null || v.surface()==Scene.Surface.DANGER || v.surface()==Scene.Surface.WATER)return null;
            if(v.clear())continue;
            if(!v.support() || p.y()+v.height()>item.y()+.12)return null;
            Cell pad=p.up();
            // The item fits under a low ceiling even when the player
            // cannot. Navigation still checks headroom before any step.
            if(!Navigation.safe(read,pad) && !Worksites.removableScreen(v))return null;
            return new Plan(pad,Worksites.removableScreen(v) ? p:null);
        }
        return null;
    }

    /** Clearing support is useful only when the item can fall onto a
     * known lower surface. Never make a hole in the standing surface. */
    static Cell underneath(Cell shelf,Function<Cell,Scene.Voxel> read) {
        for(int i=1;i<=5;i++) {
            Cell lower=shelf.plus(0,-i,0);
            var v=read.apply(lower);
            if(v==null)return null;
            if(v.clear())continue;
            if(!v.support())return null;
            return lower.up();
        }
        return null;
    }
}
