package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.ToIntFunction;
import net.minecraft.item.Item;
import net.minecraft.util.math.BlockPos;

/** Longer than a local obstruction, shorter than a regional stall. Observe
 * only search travel. A repeated passage is a reason to reconsider the route,
 * never permission to abandon a cut or steer away from a safe landing. */
final class SearchPassage {
    static final String DIAGNOSIS = "repeated_search_passage";
    private static final int WINDOW = 1200;
    private static final int MAX_GAP = 100;
    private record Point(BlockPos feet, int tick) {}
    private record Loop(BlockPos a, BlockPos b, int since, int span, int rise) {
        double length() { return Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ()); }

        double along(BlockPos p) {
            return ((double) (p.getX() - a.getX()) * (b.getX() - a.getX())
                + (double) (p.getZ() - a.getZ()) * (b.getZ() - a.getZ())) / length();
        }

        double across(BlockPos p) {
            return ((double) (p.getX() - a.getX()) * (b.getZ() - a.getZ())
                - (double) (p.getZ() - a.getZ()) * (b.getX() - a.getX())) / length();
        }

        boolean contains(BlockPos p) {
            return Math.abs(p.getY() - a.getY()) <= 1 && Math.abs(across(p)) <= 4
                && along(p) >= -6 && along(p) <= length() + 6;
        }
    }

    private final List<Point> history = new ArrayList<>();
    private final ArrayDeque<Integer> cuts = new ArrayDeque<>();
    private final Map<Item, Integer> stock = new HashMap<>();
    private int lastTravel = -MAX_GAP, lastSample, lastDelivery = -1;
    private TaskRunner.Task order;
    private boolean searching, paused;
    private Loop loop;

    void clear() {
        loop = null;
        cuts.clear();
        history.clear();
    }

    private static String target(TaskRunner.Task task) {
        return task.target() == null ? ""
            : VanillaRecipeCatalog.stripNamespace(task.target().trim().toLowerCase(Locale.ROOT));
    }

    boolean searching() { return searching; }

    void work(TaskRunner.Task task, boolean occupied, boolean cut, int tick) {
        if (order != task) {
            order = task;
            searching = task != null && switch (task.kind()) {
                case MINE_ORE, EXPLORE_CAVE, DIG_DOWN -> true;
                case GATHER_BLOCK -> TaskRunner.gatherOreKind(target(task)) != null;
                default -> false;
            };
        }
        paused = occupied || !searching;
        if ((!searching && task != null && task.kind() != TaskRunner.TaskKind.CLEAR_INVENTORY)
                || tick - lastTravel > MAX_GAP) {
            clear();
            stock.clear();
        }
        if (cut && searching) {
            cuts.addLast(tick);
            while (!cuts.isEmpty() && tick - cuts.getFirst() > 180) cuts.removeFirst();
            // A couple of face corrections during a turn can still lead
            // straight back to the same wall. Sustained excavation cannot.
            if (cuts.size() >= 4) clear();
        }
    }

    void travel(boolean moving, int tick) {
        if (moving && !paused) lastTravel = tick;
    }

    // Only a new high for the requested resource breaks the trajectory.
    // Inventory sorting and retrieving discarded rubble change the bulk hash.
    void outcomes(ToIntFunction<Item> carried, List<TaskRunner.TaskReceipt> receipts) {
        if (!searching) return;
        Item item = order.kind() == TaskRunner.TaskKind.DIG_DOWN ? null : TaskRunner.gatheredOreDrop(target(order));
        if (item != null) {
            int count = carried.applyAsInt(item);
            Integer old = stock.putIfAbsent(item, count);
            if (old != null && count > old) {
                stock.put(item, count);
                clear();
            }
        }
        for (var receipt : receipts) {
            if (receipt.tick() <= lastDelivery || !"completed".equals(receipt.outcome())) continue;
            if (switch (receipt.kind()) {
                case "mine_ore", "explore_cave", "dig_down", "gather_block" -> true;
                default -> false;
            }) {
                lastDelivery = receipt.tick();
                clear();
            }
        }
    }

    /** One-second samples of actual supported travel. Ignore short gaps
     * without interpreting a teleport or a combat retreat as another leg. */
    boolean sample(BlockPos feet, int tick, boolean grounded, boolean excluded) {
        if (excluded || tick - lastTravel > MAX_GAP || tick - lastSample > MAX_GAP) clear();
        if (excluded || !grounded || paused || tick - lastTravel > 20) return false;
        if (!history.isEmpty()) {
            var last = history.getLast();
            if (tick <= last.tick()) return false;
            if (last.feet().getSquaredDistance(feet) > 100) clear();
        }
        lastSample = tick;
        while (!history.isEmpty() && tick - history.getFirst().tick() > WINDOW) history.removeFirst();
        if (loop != null && !loop.contains(feet)) clear();
        history.add(new Point(feet.toImmutable(), tick));
        if (loop != null) return false;
        loop = detect();
        return loop != null;
    }

    /** Test suffixes so that a productive staircase before the first
     * reversal does not dilute evidence from the nearly level gallery. */
    private Loop detect() {
        var end = history.getLast();
        var loX = end.feet();
        var hiX = loX;
        var loZ = loX;
        var hiZ = loX;
        int low = loX.getY(), high = low;
        for (int i = history.size() - 2; i >= 0; i--) {
            Point point = history.get(i);
            BlockPos p = point.feet();
            low = Math.min(low, p.getY());
            high = Math.max(high, p.getY());
            if (high - low > 1) break;
            if (p.getX() < loX.getX()) loX = p;
            if (p.getX() > hiX.getX()) hiX = p;
            if (p.getZ() < loZ.getZ()) loZ = p;
            if (p.getZ() > hiZ.getZ()) hiZ = p;
            int dx = hiX.getX() - loX.getX(), dz = hiZ.getZ() - loZ.getZ();
            if (Math.max(dx, dz) > 72) break;
            if (Math.max(dx, dz) <= 16 || end.tick() - point.tick() < 320) continue;
            var lane = new Loop(dx >= dz ? loX : loZ, dx >= dz ? hiX : hiZ, point.tick(),
                Math.max(dx, dz), high - low);
            if (repeated(lane, i)) return lane;
        }
        return null;
    }

    private boolean repeated(Loop lane, int start) {
        double length = lane.length(), margin = Math.min(5, length * .15);
        int lastEnd = 0, arrivals = 0;
        double along = 0, left = 0, right = 0;
        for (int i = start; i < history.size(); i++) {
            BlockPos p = history.get(i).feet();
            double across = lane.across(p);
            left = Math.min(left, across);
            right = Math.max(right, across);
            if (right - left > 3) return false;
            along = lane.along(p);
            int side = along <= margin ? -1 : along >= length - margin ? 1 : 0;
            if (side != 0 && side != lastEnd) {
                lastEnd = side;
                arrivals++;
            }
        }
        // A-B-A is a normal return. Even A-B-A-B may resume work at B.
        // Wait until the fourth leg has made a substantial start.
        return arrivals >= 4 && (lastEnd == 1 ? length - along : along) >= .25 * length;
    }

    boolean active() { return loop != null && !paused; }

    ProgressMonitor.StallSnapshot snapshot(int escapes) {
        return new ProgressMonitor.StallSnapshot(true, false, (lastSample - loop.since()) / 20,
            loop.span(), loop.rise(), true, DIAGNOSIS, history.getLast().feet(), escapes);
    }

    List<BlockPos> trail() {
        return history.stream().filter(p -> p.tick() >= loop.since()).map(Point::feet).toList();
    }

    JsonObject json() {
        var detail = new JsonObject();
        detail.addProperty("endA", loop.a().toShortString());
        detail.addProperty("endB", loop.b().toShortString());
        detail.addProperty("nextAction", "Check for a new passage, depth or reachable deposit before retracing this stretch.");
        return detail;
    }
}
