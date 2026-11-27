package io.gameharness.bedwars;

import net.minecraft.util.math.BlockPos;

/** Public layout of the fixed four-island arena. */
final class BedWarsArena {
    static final int FLOOR = 80;
    static final int ISLAND_RADIUS = 4;
    static final int BASE_DISTANCE = 24;
    private static final int[][] BASES = {{0, -BASE_DISTANCE}, {BASE_DISTANCE, 0}, {0, BASE_DISTANCE}, {-BASE_DISTANCE, 0}};

    static BlockPos base(int team) {
        return new BlockPos(BASES[team][0], FLOOR, BASES[team][1]);
    }

    static BlockPos generator(int team) { return base(team).add(-2, 1, 2); }
    static BlockPos shop(int team) { return base(team).add(2, 1, 2); }
}
