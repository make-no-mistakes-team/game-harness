package io.gameharness.survival;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static io.gameharness.survival.CoPilotPlan.Stock;
import static io.gameharness.survival.CoPilotPlan.Work.*;
import static io.gameharness.survival.CoPilotPlan.required;
import static org.junit.jupiter.api.Assertions.*;

final class CoPilotPlanTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    @Test
    void workFollowsCurrentInventoryAndRecoversFromBrokenTools() {
        assertEquals(WOOD, required(IRON_PICKAXE, new Stock(0,0,0,0,0,0,0,0,false,false,false)));
        assertEquals(WOODEN_PICKAXE, required(IRON_PICKAXE, new Stock(3,0,0,0,0,0,0,0,false,false,false)));
        assertEquals(STONE, required(IRON_PICKAXE, new Stock(0,3,2,0,0,0,0,1,true,false,false)));
        assertEquals(STONE_PICKAXE, required(IRON_PICKAXE, new Stock(0,3,2,3,0,0,0,1,true,false,false)));
        assertEquals(IRON, required(IRON_PICKAXE, new Stock(0,1,2,0,0,0,0,2,true,false,false)));
        assertEquals(STONE_PICKAXE, required(IRON_PICKAXE, new Stock(0,1,2,3,1,0,0,0,true,false,false)));
        assertEquals(IRON_PICKAXE, required(IRON_PICKAXE, new Stock(0,0,2,0,0,3,0,0,true,false,false)));
    }

    @Test
    void aNearbyAlternativeMustBeUsefulAndMineable() {
        var ores = Map.of(IRON, 12.0, STONE, 2.0, COAL, 4.0);
        var stonePick = new Stock(0,1,2,0,0,0,0,2,true,false,false);
        var woodenPick = new Stock(0,1,2,0,0,0,0,1,true,false,false);
        assertEquals(STONE, CoPilotPlan.options(IRON_PICKAXE, stonePick, ores).getFirst());
        assertFalse(CoPilotPlan.options(IRON_PICKAXE, woodenPick, ores).contains(IRON));
        assertTrue(CoPilotPlan.options(IRON_PICKAXE, stonePick, Map.of()).contains(SCOUT));
        assertEquals(IRON, CoPilotPlan.options(IRON_PICKAXE, stonePick, Map.of(IRON, 2.0)).getFirst());
    }

    @Test
    void furnaceUsesAvailableFuelWithoutSpendingTheLastHandle() {
        assertEquals(STONE, required(IRON_PICKAXE, new Stock(0,0,2,7,3,0,1,2,true,false,false)));
        assertEquals(FURNACE, required(IRON_PICKAXE, new Stock(0,0,2,8,2,1,1,2,true,false,false)));
        assertEquals(WOOD, required(IRON_PICKAXE, new Stock(0,2,0,0,3,0,0,2,true,true,false)));
        assertEquals(PLANKS, required(IRON_PICKAXE, new Stock(1,2,0,0,3,0,0,2,true,true,false)));
        assertEquals(SMELT, required(IRON_PICKAXE, new Stock(0,4,0,0,3,0,0,2,true,true,false)));
        assertEquals(SMELT, required(IRON_PICKAXE, new Stock(0,0,2,0,3,0,1,2,true,true,false)));
        assertEquals(SMELT, required(IRON_PICKAXE, new Stock(0,0,2,0,0,0,0,2,true,true,true)));
    }

    @Test
    void aFreshLaunchNeverReopensAnEarlierSave(@TempDir Path saves) throws IOException {
        var first = saves.resolve(FreshWorld.reserveName(saves));
        Files.writeString(first.resolve("level.dat"), "untouched");
        var next = saves.resolve(FreshWorld.reserveName(saves));
        assertNotEquals(first, next);
        assertTrue(Files.isDirectory(next));
        assertEquals("untouched", Files.readString(first.resolve("level.dat")));
    }
}
