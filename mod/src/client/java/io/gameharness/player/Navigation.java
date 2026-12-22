package io.gameharness.player;

import io.gameharness.player.Scene.Surface;
import io.gameharness.player.Scene.Voxel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/** Bounded search over observed standing positions. Every transition
 * needs a witnessed landing, space for the body, and a way back. The
 * caller owns permissions and must recheck the next step before use. */
public final class Navigation {
    private Navigation() {}

    /** Excludes the origin. A partial route prices only the usable prefix. */
    public record Route(List<Cell> steps, boolean reached, String blocker, double cost) {
        public Route { steps = List.copyOf(steps); }
    }

    /** The stance is witnessed. Focus names a question, never a foothold. */
    public record Frontier(Route route, Cell focus, Cell stance) {}

    private static final int[][] DIRECTIONS = {
        {1,0}, {0,1}, {-1,0}, {0,-1}, {1,1}, {-1,1}, {-1,-1}, {1,-1}
    };
    private static final double MAX_RISE = 1.20;

    private static boolean clear(Voxel v) { return v != null && v.clear(); }
    private static boolean hazard(Voxel v) { return v != null && v.surface() == Surface.DANGER; }

    /** Actual height of the supporting surface in world coordinates. */
    public static double height(Function<Cell,Voxel> read, Cell feet) {
        Voxel floor = read.apply(feet.down());
        // A visible single snow layer outlines a supporting surface
        // even when it hides the material. This is walking evidence
        // only. Never invent a block for the resource or placement map.
        if(floor==null && thinSnow(read.apply(feet)))return feet.y();
        return floor != null && floor.support() && floor.height() > 0 && floor.height() <= 1
            ? feet.y() - 1.0 + floor.height() : Double.NaN;
    }

    static boolean thinSnow(Voxel v) {
        return v!=null && v.surface()==Surface.PASSABLE && v.id().equals("snow");
    }

    public static boolean safe(Function<Cell,Voxel> read, Cell feet) {
        return clear(read.apply(feet)) && clear(read.apply(feet.up())) && Double.isFinite(height(read, feet));
    }

    /** A one-wide walkway remains possible. Prefer an interior lane
     * when another tread would put a shoulder beside fire or a drop. */
    public static boolean exposed(Function<Cell,Voxel> read, Cell feet) {
        for (int i = 0; i < 4; i++) {
            Cell side = feet.plus(DIRECTIONS[i][0], 0, DIRECTIONS[i][1]);
            Voxel body = read.apply(side);
            if (hazard(body) || hazard(read.apply(side.up()))) return true;
            if (body != null && !body.clear()) continue;
            Voxel floor = read.apply(side.down());
            if (hazard(floor)) return true;
            if (clear(floor) && !Double.isFinite(height(read, side.down()))) return true;
        }
        return false;
    }

    /** The next missing fact along an approach is often below the lip,
     * outside a forward view. Only ask about plausible adjacent landings. */
    static Cell missingLanding(Function<Cell,Voxel> read,Cell from,Cell toward) {
        Cell best=null;
        double gain=0;
        for(int i=0;i<4;i++) {
            var edge=from.plus(DIRECTIONS[i][0],0,DIRECTIONS[i][1]);
            double closer=from.horizontal(toward)-edge.horizontal(toward);
            if(closer<=gain || !clear(read.apply(edge)) || !clear(read.apply(edge.up())))continue;
            var floor=edge.down();
            if(clear(read.apply(floor)))floor=floor.down();
            if(read.apply(floor)!=null)continue;
            best=floor;gain=closer;
        }
        return best;
    }

    public static boolean passable(Function<Cell,Voxel> read, Cell from, Cell to) {
        return safe(read, from) && safe(read, to) && clearance(read, from, to);
    }

    private static boolean clearance(Function<Cell,Voxel> read, Cell from, Cell to) {
        int dx = to.x() - from.x(), dz = to.z() - from.z();
        if (Math.abs(dx) > 1 || Math.abs(dz) > 1 || dx == 0 && dz == 0
                || Math.abs(from.y() - to.y()) > 1) return false;
        double start = height(read, from), rise = height(read, to) - start;
        if (dx != 0 && dz != 0) {
            // The body sweeps through both intermediate columns. Do
            // not shortcut a diagonal around a trunk or across a void.
            Cell a = from.plus(dx,0,0), b = from.plus(0,0,dz);
            return rise == 0 && safe(read,a) && safe(read,b)
                && height(read,a) == start && height(read,b) == start;
        }
        if (Math.abs(rise) > MAX_RISE) return false;
        if (from.y() != to.y()) {
            Cell low = from.y() < to.y() ? from : to;
            if (!clear(read.apply(low.up().up()))) return false;
        }
        return true;
    }

    /** Costs are in approximate level-walking blocks. Positive infinity
     * or non-finite risk forbids entry. Callers may forbid known bad
     * approaches by supplying a changed risk function during replanning. */
    public static Route plan(Function<Cell,Voxel> read, Cell from, Cell goal, double radius,
                             int maxExpanded, ToDoubleFunction<Cell> danger) {
        if (goal == null || !Double.isFinite(radius) || radius < 0)
            throw new IllegalArgumentException("Need a destination and finite nonnegative radius");
        return new Search(read, from, goal, radius, danger, null).run(maxExpanded);
    }

    /** Find a reachable place to inspect a specific unknown cell.
     * With no requested destination, prefer broad new openings over
     * single missing samples. Filter out already attempted questions. */
    public static Optional<Frontier> frontier(Function<Cell,Voxel> read, Cell from, Cell goal,
                                             int maxExpanded, ToDoubleFunction<Cell> danger,
                                             Predicate<Cell> untried) {
        return frontier(read,from,goal,maxExpanded,danger,untried,p -> true);
    }

    static Optional<Frontier> frontier(Function<Cell,Voxel> read, Cell from, Cell goal,
                                       int maxExpanded, ToDoubleFunction<Cell> danger,
                                       Predicate<Cell> untried, Predicate<Cell> useStance) {
        var search = new Search(read, from, goal, 0, danger, untried);
        search.useStance=useStance;
        Route route = search.run(maxExpanded);
        return search.focus == null ? Optional.empty()
            : Optional.of(new Frontier(route, search.focus, search.best.at));
    }

    /** One cost-ordered expansion for every possible destination or
     * interaction stance nearby. Only reconstruct selected approaches. */
    static List<Cell> workStances(Function<Cell,Voxel> read, Cell from, int budget,
                                   ToDoubleFunction<Cell> danger) {
        var search=new Search(read,from,null,0,danger,null);
        search.nearby=new ArrayList<>();
        search.run(budget);
        return search.nearby;
    }

    private record Node(Cell at, Node parent, double cost, double left, int serial) {
        double priority() { return cost + left; }

        Route result(String cause) {
            var reverse = new ArrayList<Cell>();
            for (Node next = this; next.parent != null; next = next.parent) reverse.add(next.at);
            return new Route(reverse.reversed(), cause.isEmpty(), cause, cost);
        }
    }

    private static final class Search {
        // Charge the backing store once per cell, including cold misses.
        // Results are private to this search so the next replan sees edits.
        private static final Voxel MISSING = new Voxel("",Surface.AIR,0);
        final Function<Cell,Voxel> read;
        final Cell from, goal;
        final double radius;
        final ToDoubleFunction<Cell> danger;
        final Predicate<Cell> untried;
        Predicate<Cell> useStance;
        final HashMap<Cell,Node> paths = new HashMap<>();
        final PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::priority)
            .thenComparingDouble(Node::left).thenComparingInt(Node::serial));
        int serial;
        Node best;
        Cell focus;
        List<Cell> nearby;
        double bestValue = Double.NEGATIVE_INFINITY;

        Search(Function<Cell,Voxel> read, Cell from, Cell goal, double radius,
               ToDoubleFunction<Cell> danger, Predicate<Cell> untried) {
            var facts = new HashMap<Cell,Voxel>();
            this.read = p -> {
                Voxel v = facts.get(p);
                if (v == null) {
                    v = read.apply(p);
                    facts.put(p, v == null ? MISSING : v);
                }
                return v == MISSING ? null : v;
            };
            this.from = from;
            this.goal = goal;
            this.radius = radius;
            this.danger = danger;
            this.untried = untried;
        }

        void add(Cell p, Node parent, double cost) {
            Node previous = paths.get(p);
            if (previous != null && previous.cost <= cost) return;
            // Each step costs at least its displacement in cell coordinates.
            double left = goal == null ? 0 : Math.max(0, goal.distance(p) - radius);
            Node node = new Node(p, parent, cost, left, serial++);
            paths.put(p, node);
            open.add(node);
        }

        Route run(int budget) {
            if (!safe(read, from)) return new Route(List.of(), false, "unverified stance", 0);
            add(from, null, 0);
            best = open.element();
            while (!open.isEmpty()) {
                Node current = open.remove();
                if (paths.get(current.at) != current) continue;
                if (nearby==null && untried == null && current.left == 0) return current.result("");
                if (budget-- <= 0) return best.result(focus != null ? "" : "search budget");
                if(nearby!=null)nearby.add(current.at);
                else if (untried != null) inspect(current);
                else if (current.left < best.left || current.left == best.left && current.cost < best.cost)
                    best = current;
                for (int[] d : DIRECTIONS) {
                    Cell adjacent = current.at.plus(d[0],0,d[1]);
                    if (!clear(read.apply(adjacent.up()))) continue;
                    Cell next = adjacent;
                    if (!clear(read.apply(adjacent))) next = adjacent.up();
                    else if (!Double.isFinite(height(read, adjacent))) next = adjacent.down();
                    if (!safe(read,next) || !clearance(read,current.at,next)) continue;
                    boolean diagonal = d[0] * d[1] != 0;
                    double base = current.at.y() != next.y() ? 1.5 : diagonal ? Math.sqrt(2) : 1;
                    var previous = paths.get(next);
                    if (previous != null && previous.cost <= current.cost + base) continue;
                    double risk = danger.applyAsDouble(next);
                    if (!Double.isFinite(risk)) continue;
                    if (diagonal && (!Double.isFinite(danger.applyAsDouble(current.at.plus(d[0],0,0)))
                            || !Double.isFinite(danger.applyAsDouble(current.at.plus(0,0,d[1]))))) continue;
                    double slope = Math.abs(height(read, next) - height(read, current.at));
                    var support=read.apply(next.down());
                    double terrain = support==null ? .25 : "soul_sand".equals(support.id()) ? 1.25 : 0;
                    double cost = current.cost + base + slope * .6 + terrain
                        + Math.max(0, risk) + (exposed(read,next) ? 2 : 0);
                    if (Double.isFinite(cost)) add(next, current, cost);
                }
            }
            return best.result(focus != null ? "" : obstruction(best.at));
        }

        // Test a straight sight line from a supported stance. Stop at
        // the first unknown surface, never query beyond a solid wall.
        void inspect(Node node) {
            if(!useStance.test(node.at))return;
            for (int i = 0; i < 4; i++) {
                int dx = DIRECTIONS[i][0], dz = DIRECTIONS[i][1];
                for (int n = 1; n <= 5; n++) {
                    Cell p = node.at.plus(dx*n,0,dz*n);
                    Voxel head = read.apply(p.up());
                    if (head != null && !head.clear()) break;
                    Voxel low = read.apply(p);
                    Cell question = head == null ? p.up() : low == null ? p : null;
                    if (question == null && clear(low)) {
                        Voxel floor = read.apply(p.down());
                        if (floor == null) question = p.down();
                        // A clear lip still needs a witnessed lower landing.
                        else if (n == 1 && floor.clear() && read.apply(p.down().down()) == null)
                            question = p.down().down();
                    }
                    if (question == null && n == 1 && low.support()) {
                        // Resolve the takeoff and landing ceiling before jumping.
                        if (read.apply(node.at.up().up()) == null) question = node.at.up().up();
                        else if (clear(read.apply(node.at.up().up())) && read.apply(p.up().up()) == null)
                            question = p.up().up();
                    }
                    if (question != null) {
                        if (untried.test(question)) {
                            double gain = goal == null ? 0 : from.distance(goal) - question.distance(goal);
                            double value = gain + Math.min(3,n) * .5 + (low == null && head == null ? 1 : 0)
                                - node.cost * .5;
                            if (value > bestValue) {
                                best = node;
                                bestValue = value;
                                focus = question;
                            }
                        }
                        break;
                    }
                    if (!clear(low)) break;
                }
            }
        }

        String obstruction(Cell p) {
            if (goal == null) return "no new view";
            int dx = Integer.compare(goal.x(),p.x()), dz = Integer.compare(goal.z(),p.z());
            if (dx == 0 && dz == 0) return "need vertical access";
            Cell q = p.plus(dx,0,dz);
            Voxel body = read.apply(q), head = read.apply(q.up()), floor = read.apply(q.down());
            if (hazard(body) || hazard(head) || hazard(floor)) return "hazard";
            if (head == null || body == null) return "unknown clearance";
            if (body.support() && head.clear()) {
                Voxel launch = read.apply(p.up().up()), landing = read.apply(q.up().up());
                if (launch == null || landing == null) return "unknown jump clearance";
                if (!launch.clear() || !landing.clear()) return "low ceiling";
            }
            if (body.surface() == Surface.DOOR || head.surface() == Surface.DOOR) return "closed doorway";
            if (body.surface() == Surface.WATER || head.surface() == Surface.WATER) return "water crossing";
            if (!body.clear() || !head.clear()) return "obstructed passage";
            if (floor == null) return "unknown footing";
            if (!Double.isFinite(danger.applyAsDouble(q))) return "threat or rejected approach";
            if (dx != 0 && dz != 0) return "corner clearance";
            return "no reversible landing";
        }
    }
}
