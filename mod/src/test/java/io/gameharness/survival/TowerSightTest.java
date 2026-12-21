package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TowerSightTest {
    @Test
    void remembersCageBarsWithoutKnowingAnyCrystalAndExpiresThem() {
        var sight = new TowerSight();
        var bar = new BlockPos(10, 87, 12);
        sight.note(TowerSight.Kind.BARS, bar, Direction.SOUTH, 15);
        sight.expire(215);
        assertEquals(java.util.List.of(bar), sight.bars());
        assertEquals(200, sight.snapshot().getAsJsonArray("cageBars").get(0).getAsJsonObject().get("ageTicks").getAsInt());
        assertTrue(sight.faces().isEmpty());
        sight.expire(216);
        assertTrue(sight.bars().isEmpty());
    }

    @Test
    void aPlatformTopIsNotAPillarFaceAndRecordedNormalIsPreserved() {
        var sight = new TowerSight();
        var pos = new BlockPos(4, 66, 3);
        sight.note(TowerSight.Kind.OBSIDIAN, pos, Direction.UP, 5);
        assertTrue(sight.faces().isEmpty());
        sight.note(TowerSight.Kind.OBSIDIAN, pos, Direction.WEST, 6);
        assertEquals(new TowerSight.Face(pos, Direction.WEST, 6), sight.faces().getFirst());
        sight.clear();
        assertTrue(sight.faces().isEmpty());
    }

    @Test
    void boundedMemoryRetainsRecentlyObservedFaces() {
        var sight = new TowerSight();
        for (int i = 0; i < 80; i++) sight.note(TowerSight.Kind.OBSIDIAN, new BlockPos(i, 70, 0), Direction.NORTH, i);
        assertEquals(24, sight.faces().size());
        assertEquals(56, sight.faces().getFirst().pos().getX());
        sight.expire(10);
        assertTrue(sight.faces().isEmpty());
    }

    @Test
    void aTurnAwayExpiresWorkFacesButKeepsTheWitnessedHighLandmark() {
        var sight = new TowerSight();
        var high = new BlockPos(25, 98, 4);
        sight.note(TowerSight.Kind.OBSIDIAN, high, Direction.WEST, 10);
        sight.note(TowerSight.Kind.OBSIDIAN, new BlockPos(25, 66, 6), Direction.WEST, 90);
        sight.expire(10000);
        assertTrue(sight.faces().isEmpty());
        assertEquals(1, sight.landmarks().size());
        assertEquals(high, sight.landmarks().getFirst().pos());
        assertEquals(10, sight.landmarks().getFirst().tick(), "The old high sighting must not gain a false fresh timestamp");
        sight.expire(20);
        assertTrue(sight.landmarks().isEmpty());
    }

    @Test
    void repeatedViewsOfOnePillarDoNotEvictAllTheOtherLandmarks() {
        var sight = new TowerSight();
        for (int i = 0; i < 12; i++)
            sight.note(TowerSight.Kind.OBSIDIAN, new BlockPos(i * 24, 80 + i, 0), Direction.WEST, i);
        for (int i = 0; i < 200; i++)
            sight.note(TowerSight.Kind.OBSIDIAN, new BlockPos(1, 60 + i % 30, i % 4), Direction.NORTH, 20 + i);
        assertEquals(12, sight.landmarks().size());
        assertTrue(sight.landmarks().stream().anyMatch(face -> face.pos().getX() == 24 * 11));
        sight.clear();
        assertTrue(sight.landmarks().isEmpty());
    }

    @Test
    void landmarkStorageRemainsBoundedForOtherObservedStructures() {
        var sight = new TowerSight();
        for (int i = 0; i < 80; i++)
            sight.note(TowerSight.Kind.BARS, new BlockPos(i * 30, 90, 0), Direction.WEST, i);
        assertEquals(24, sight.landmarks().size());
        assertEquals(56 * 30, sight.landmarks().getFirst().pos().getX());
    }
}
