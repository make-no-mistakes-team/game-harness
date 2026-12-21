package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.util.math.BlockPos;

/** Remember a few places to stand beside witnessed sources, separately from
 * the local water index. A return still needs a route and a real item ray. */
final class WaterBanks {
    private record Bank(BlockPos stand, BlockPos source, int tick) {}
    private final List<Bank> banks = new ArrayList<>();
    private int visitStart;
    // The local fluid index can drop a cell while a model reply is pending.
    // These samples expire with the visit and do not imply a walkable bank.
    private final LinkedHashMap<BlockPos, Integer> recent = new LinkedHashMap<>(64, .75f, true);

    void seen(BlockPos source, int tick) {
        recent.put(source.toImmutable(), tick);
        if (recent.size() > 64) recent.pollFirstEntry();
    }

    boolean recent(Perception sight, BlockPos source, int tick) {
        Integer when = recent.get(source);
        if (when != null) return tick >= when && tick - when <= 1200;
        // A lake can fill the sample cache in a single view. A retained
        // bank has its own source observation. Use its actual sighting age,
        // never the time we happened to stand nearby or list the bank.
        if (source.getY() < 54 || !sight.witnessedSince(source, Math.max(visitStart, tick - 1200))) return false;
        for (var bank : banks) {
            if (source.equals(bank.source()) && usable(sight, bank.stand(), source)) return true;
        }
        return false;
    }

    void leaveVisit(int tick) {
        recent.clear();
        visitStart = tick + 1;
    }

    static boolean usable(Perception sight, BlockPos stand, BlockPos source) {
        return WaterSearch.source(sight.getObserved(source)) && LavaSurvey.tread(sight, stand)
            && !sight.isNearKnownLava(source.getX(), source.getY(), source.getZ())
            && !sight.isNearKnownLava(stand.getX(), stand.getY(), stand.getZ())
            && !Pathfinder.isAdjacentToOpenLavaDrop(sight, stand.getX(), stand.getY(), stand.getZ())
            && WaterSearch.possibleRay(sight, stand, source);
    }

    void note(Perception sight, BlockPos stand, int tick) {
        if (sight.observedWater().isEmpty() || !LavaSurvey.tread(sight, stand)) return;
        BlockPos best = null;
        double distance = 6 * 6;
        for (var source : sight.observedWater()) {
            double gap = stand.getSquaredDistance(source);
            if (gap >= distance || !sight.witnessedSince(source, tick - 20)
                    || !usable(sight, stand, source)) continue;
            best = source;
            distance = gap;
        }
        if (best == null) return;
        for (var it = banks.iterator(); it.hasNext();) {
            var old = it.next();
            if (best.getSquaredDistance(old.source()) > 6 * 6) continue;
            if (old.stand().getSquaredDistance(old.source()) < distance && usable(sight, old.stand(), old.source())) return;
            it.remove();
            break;
        }
        if (banks.size() >= 8) banks.removeFirst();
        banks.add(new Bank(stand.toImmutable(), best.toImmutable(), tick));
    }

    void removed(BlockPos source) {
        recent.remove(source);
        banks.removeIf(bank -> source.equals(bank.source()));
    }

    void recheck(Perception sight, int tick) {
        recent.values().removeIf(seen -> tick - seen > 2400);
        banks.removeIf(bank -> !usable(sight, bank.stand(), bank.source()));
    }

    // Only the source and witnessed body column survive normal map trimming.
    boolean retains(BlockPos p) {
        if (recent.containsKey(p)) return true;
        for (var bank : banks) {
            var stand = bank.stand();
            if (p.equals(bank.source()) || p.getX() == stand.getX() && p.getZ() == stand.getZ()
                    && Math.abs(p.getY() - stand.getY()) <= 1) return true;
        }
        return false;
    }

    private static JsonObject position(BlockPos pos) {
        JsonObject out = new JsonObject();
        out.addProperty("x", pos.getX());
        out.addProperty("y", pos.getY());
        out.addProperty("z", pos.getZ());
        return out;
    }

    JsonArray describe(Perception sight, BlockPos feet, int tick) {
        var result = new JsonArray();
        banks.stream().filter(bank -> usable(sight, bank.stand(), bank.source()))
            .sorted(Comparator.comparingDouble(bank -> feet.getSquaredDistance(bank.stand())))
            .limit(3).forEach(bank -> {
                JsonObject item = new JsonObject();
                item.add("stand", position(bank.stand()));
                item.add("source", position(bank.source()));
                item.addProperty("dist", Math.round(Math.sqrt(feet.getSquaredDistance(bank.stand()))));
                item.addProperty("ageTicks", Math.max(0, tick - bank.tick()));
                item.addProperty("needsRecheck", true);
                result.add(item);
            });
        return result;
    }
}
