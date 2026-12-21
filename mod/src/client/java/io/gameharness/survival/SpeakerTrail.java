package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.math.BlockPos;

/** Local evidence for one player. A label locates a cell, never a clear line for a handoff. */
final class SpeakerTrail {
    private final ArrayDeque<ChatPlan.Sighting> path = new ArrayDeque<>();
    private ChatPlan.Sighting latest;

    static boolean readable(boolean sneaking, boolean invisible, boolean spectator, double squaredDistance) {
        return !sneaking && !invisible && !spectator && squaredDistance >= 0 && squaredDistance < 64 * 64;
    }

    static boolean onScreen(float x, float y, float z, float w) {
        return w > 0 && Math.abs(x) <= w && Math.abs(y) <= w && Math.abs(z) <= w;
    }

    void note(ChatPlan.Sighting sample) {
        if (latest != null) {
            if (!latest.usable(sample.dimension(), sample.tick()) || latest.entityId() != sample.entityId()
                    || latest.pos().squaredDistanceTo(sample.pos()) > 24 * 24) {
                path.clear();
            } else if (latest.tick() == sample.tick() && latest.direct() && !sample.direct()) {
                return;
            }
        }
        latest = sample;
        BlockPos at = BlockPos.ofFloored(sample.pos());
        if (!path.isEmpty() && at.equals(BlockPos.ofFloored(path.getLast().pos()))) path.removeLast();
        path.addLast(sample);
        while (path.size() > 64 || sample.tick() - path.getFirst().tick() > 600) path.removeFirst();
    }

    ChatPlan.Sighting latest() { return latest; }

    /** Recent turns and changes in elevation make good detours around an occluding corner.
     * Each candidate still needs a route on terrain witnessed by the agent. */
    List<BlockPos> leads(BlockPos feet, int tick) {
        var result = new ArrayList<BlockPos>();
        var iter = path.descendingIterator();
        BlockPos last = BlockPos.ofFloored(latest.pos());
        double closest = Double.POSITIVE_INFINITY;
        int skip = -1;
        while (iter.hasNext()) {
            var sample = iter.next();
            if (tick - sample.tick() > 600) break;
            BlockPos pos = BlockPos.ofFloored(sample.pos());
            double d = feet.getSquaredDistance(pos);
            if (d < closest && d <= 2) {
                closest = d;
                skip = result.size();
            }
            if (d <= 2 || last.equals(pos) || last.getY() == pos.getY() && last.getSquaredDistance(pos) < 4) continue;
            result.add(pos);
            last = pos;
        }
        return skip < 0 ? result : result.subList(0, skip);
    }
}
