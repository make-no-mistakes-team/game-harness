package io.gameharness.player;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;

import io.gameharness.player.Scene.Contact;
import io.gameharness.player.Scene.Voxel;

/** Short tactical choices. Navigation still owns every legal transition.
 * Check BOTH shoulder lines: a pillar between the centers may leave the
 * player exposed, particularly when turning across a corner. */
final class CombatLane {
    private static final int[][] SIDES = {{1,0},{-1,0},{0,1},{0,-1}};
    private record Pad(Cell at, Cell first, int depth) {}

    static boolean screened(Function<Cell,Voxel> read, Point source, Point feet) {
        double distance = source.horizontal(feet);
        if (distance < 1) return false;
        double dx = (source.z() - feet.z()) / distance * .31;
        double dz = (feet.x() - source.x()) / distance * .31;
        return obstructed(read, source, feet.plus(dx,1.57,dz))
            && obstructed(read, source, feet.plus(-dx,1.57,-dz));
    }

    private static boolean obstructed(Function<Cell,Voxel> read, Point source, Point shoulder) {
        double d = source.distance(shoulder);
        for (double i = .4; i < Math.min(5,d); i += .35) {
            double a = i/d;
            Point p = shoulder.plus((source.x()-shoulder.x())*a,
                (source.y()-shoulder.y())*a, (source.z()-shoulder.z())*a);
            Cell at = p.cell();
            Voxel wall = read.apply(at);
            if (wall != null && wall.surface() == Scene.Surface.SOLID && wall.height() == 1
                    && Math.abs(p.x() - at.x() - .5) < .48 && Math.abs(p.z() - at.z() - .5) < .48)
                return true;
        }
        return false;
    }

    static boolean lowRoof(Function<Cell,Voxel> read, Cell at) {
        var above = read.apply(at.up().up());
        return above != null && above.surface() == Scene.Surface.SOLID && above.height() == 1;
    }

    enum Purpose { CLOSE, EVADE, SCREEN, SHELTER }

    /** Evaluate short arcs from the current stance. Return only the next
     * tread. A changed hazard or a new attacker changes the next decision. */
    static Cell choose(Scene s, Function<Cell,Voxel> read, Contact target, List<Contact> threats,
                       Purpose purpose, Cell avoid) {
        if (!s.grounded() || !Navigation.safe(read,s.feet())) return null;
        Cell best = null;
        double bestScore = 0;
        var seen = new HashSet<Cell>();
        var paths = new ArrayDeque<Pad>();
        paths.add(new Pad(s.feet(),null,0));
        seen.add(s.feet());
        double original = s.position().horizontal(target.position());
        while (!paths.isEmpty()) {
            var pad = paths.removeFirst();
            if (pad.depth() >= 3) continue;
            for (int[] side : SIDES) {
                for (int dy : LEVELS) {
                    var p = pad.at().plus(side[0],dy,side[1]);
                    if (seen.contains(p) || p.equals(avoid) || !Navigation.passable(read,pad.at(),p)
                            || Navigation.exposed(read,p)) continue;
                    seen.add(p);
                    Cell first = pad.first() == null ? p : pad.first();
                    int steps = pad.depth()+1;
                    Point feet = new Point(p.x()+.5,Navigation.height(read,p),p.z()+.5);
                    double gap = feet.horizontal(target.position());
                    double gain = original-gap;
                    if (purpose != Purpose.CLOSE && !threats.isEmpty() && threats.stream().anyMatch(t ->
                            feet.distance(t.position()) < 2 && feet.distance(t.position()) < s.position().distance(t.position())))
                        continue;
                    paths.addLast(new Pad(p,first,steps));
                    double penalty = steps*.32 + Math.abs(feet.y() - s.position().y())*.23;
                    double score = switch (purpose) {
                        case CLOSE -> gain - penalty;
                        case SHELTER -> lowRoof(read,p) && gap < 6 ? 4 - penalty - Math.abs(2.5-gap) : -1;
                        case EVADE, SCREEN -> {
                            boolean wall = !threats.isEmpty() && threats.stream().allMatch(t ->
                                screened(read,t.position().plus(0,1.55,0),feet));
                            if (purpose == Purpose.SCREEN && !wall) yield -1;
                            double nearest = -gain;
                            for (var t : threats) nearest = Math.min(nearest,
                                feet.distance(t.position()) - s.position().distance(t.position()));
                            yield (wall ? 8 : 0) + nearest - penalty;
                        }
                    };
                    if (score > bestScore) { bestScore = score; best = first; }
                    break;
                }
            }
        }
        return best;
    }

    private static final int[] LEVELS = {0, 1, -1};
}
