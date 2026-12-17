package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.Objects;

/** A replacement can share a table with an ordered batch, not spend an unrelated job's stock. */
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
        return takePicks(pending, stone, 0, true);
    }

    private static Task takePicks(ArrayDeque<Task> pending, int stone, int held, boolean urgent) {
        int reserve = 0;
        for (var it = pending.iterator(); it.hasNext();) {
            Task order = it.next();
            if (picks(order)) {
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
        Task requested = takePicks(pending, stone);
        return requested != null && requested.count() > order.count() ? requested : order;
    }

    boolean promoteFollowUp(Task work, ArrayDeque<Task> pending, int stone, int held) {
        if (work != interrupted || packBy == 0) return false;
        Task picks = takePicks(pending, stone, held, false);
        if (picks == null) return false;
        pending.addFirst(work);
        pending.addFirst(picks);
        clear();
        return true;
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
        return interrupted != null && work == interrupted && tick < packBy && eyeDistanceSq <= 3.75 * 3.75;
    }
}
