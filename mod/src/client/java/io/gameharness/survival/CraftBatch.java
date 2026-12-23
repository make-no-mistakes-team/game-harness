package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.Objects;

/** Keep a working table close to a batch without reordering or spending other jobs' stock. */
final class CraftBatch {
    private Task interrupted;
    private int packBy;

    static boolean picks(Task order) {
        return order != null && order.kind() == TaskKind.CRAFT
            && ("stone_pickaxe".equalsIgnoreCase(order.target()) || "minecraft:stone_pickaxe".equalsIgnoreCase(order.target()));
    }

    // Counts describe the finished inventory, not additional executions.
    static Task merge(Task order, ArrayDeque<Task> pending) {
        while (!pending.isEmpty()) {
            Task next = pending.peekFirst();
            if (next.kind() != TaskKind.CRAFT || !Objects.equals(order.target(), next.target())
                    || !Objects.equals(order.pos(), next.pos())) break;
            if (pending.removeFirst().count() > order.count()) order = next;
        }
        return order;
    }

    static Task takePicks(ArrayDeque<Task> pending, int stone) {
        return takePicks(pending, stone, 0, true, 0);
    }

    private static Task takePicks(ArrayDeque<Task> pending, int stone, int held, boolean urgent, int alreadyOrdered) {
        int reserve = 0;
        for (var it = pending.iterator(); it.hasNext();) {
            Task order = it.next();
            if (picks(order)) {
                // A promoted pick must never outrun an unresolved model prerequisite.
                if (order.prerequisite() != null || order.count() <= alreadyOrdered) return null;
                // Leave the gathering order intact; it may still be needed later.
                int missing = Math.max(1, order.count()) - held;
                if (missing <= 0 || (reserve > 0 || !urgent) && (stone - reserve) / 3 < missing) break;
                it.remove();
                return order;
            }
            switch (order.kind()) {
                case EXPLORE_CAVE, DIG_DOWN, MINE_ORE, FILL_WATER -> {
                    if (!urgent) return null;
                }
                case MINE_STONE -> reserve = Math.max(reserve, Math.max(1, order.count()));
                default -> { return null; }
            }
        }
        return null;
    }

    void interrupt(Task trip) {
        interrupted = trip;
        packBy = 0;
    }

    void clear() {
        interrupted = null;
        packBy = 0;
    }

    boolean replacingBefore(Task next) { return interrupted != null && next == interrupted && packBy == 0; }

    Task extend(Task order, ArrayDeque<Task> pending, int stone) {
        if (!replacingBefore(pending.peekFirst())) return order;
        Task requested = takePicks(pending, stone, 0, true, order.count());
        return requested != null && requested.count() > order.count() ? requested : order;
    }

    boolean promoteFollowUp(Task work, ArrayDeque<Task> pending, int stone, int held) {
        if (work != interrupted || packBy == 0
                || work.kind() != TaskKind.DIG_DOWN && work.kind() != TaskKind.EXPLORE_CAVE) return false;
        Task picks = takePicks(pending, stone, held, false, 0);
        if (picks == null) return false;
        pending.addFirst(work);
        pending.addFirst(picks);
        clear();
        return true;
    }

    // The first task can settle from inventory (e.g. bringing a catch straight
    // to the furnace) or finish a few local cuts. Do not pack and replace the
    // table across that check. Longer trips still take it along.
    boolean resume(Task craft, ArrayDeque<Task> pending, int tick, boolean localStone) {
        var it = pending.iterator();
        Task work = it.hasNext() ? it.next() : null;
        if (work != null && it.hasNext() && it.next().kind() == TaskKind.CRAFT
                && (work.kind() == TaskKind.GATHER_FOOD || localStone && work.kind() == TaskKind.MINE_STONE)) {
            interrupted = work;
            packBy = tick + (work.kind() == TaskKind.GATHER_FOOD ? 2 : 140);
            return true;
        }
        return resume(craft, work, tick);
    }

    // Do useful work on the next few cuts, never idle in a GUI awaiting a reply.
    boolean resume(Task craft, Task next, int tick) {
        if (!picks(craft) || !replacingBefore(next)
                || next.kind() != TaskKind.DIG_DOWN && next.kind() != TaskKind.EXPLORE_CAVE) {
            clear();
            return false;
        }
        packBy = tick + 140;
        return true;
    }

    boolean nearby(Task work, int tick, double eyeDistanceSq) {
        return interrupted != null && work == interrupted && tick < packBy && eyeDistanceSq <= 3 * 3;
    }
}
