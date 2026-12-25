package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.EndPortalFrameBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PerceptionTest {
    private static final BlockPos FEET = BlockPos.ORIGIN;
    private final Perception sight = new Perception(null, false);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void see(BlockPos pos, Block block) {
        sight.recordObserved(pos, block.getDefaultState(), false);
    }

    private JsonObject lead(String kind) {
        for (var entry : sight.travelLeadsFrom(FEET).getAsJsonArray("nearest")) {
            var point = entry.getAsJsonObject();
            if (point.get("kind").getAsString().equals(kind)) return point;
        }
        return null;
    }

    @Test void identicalCoordinatesReferToDifferentTerrainAndResourcesAfterTravel() {
        BlockPos target = FEET.east(4);
        sight.enterDimension(World.OVERWORLD);
        see(target, Blocks.DIAMOND_ORE);
        see(target.down(), Blocks.WATER);
        see(FEET, Blocks.CRAFTING_TABLE);
        see(FEET.west(), Blocks.NETHER_PORTAL);
        sight.enterDimension(World.NETHER);
        assertNull(sight.getObserved(target));
        assertTrue(sight.observedTables().isEmpty());
        assertTrue(sight.observedWater().isEmpty());
        assertTrue(sight.nearestOreTargets(Perception.OreKind.DIAMOND, FEET, 5, null).isEmpty());
        assertNull(lead("nether_portal"));
        see(target, Blocks.NETHER_BRICKS);
        see(target.down(), Blocks.LAVA);
        assertNotNull(lead("nether_fortress_clue"));
        sight.enterDimension(World.END);
        assertTrue(sight.observedLava().isEmpty());
        assertNull(lead("nether_fortress_clue"));
        see(target, Blocks.END_STONE);
        sight.enterDimension(World.OVERWORLD);
        assertTrue(sight.getObserved(target).isOf(Blocks.DIAMOND_ORE));
        assertEquals(List.of(target), sight.nearestOreTargets(Perception.OreKind.DIAMOND, FEET, 5, null));
        assertEquals(Set.of(target.down()), sight.observedWater());
        assertNotNull(lead("nether_portal"));
        assertNull(lead("nether_fortress_clue"));
        sight.enterDimension(World.NETHER);
        assertTrue(sight.getObserved(target).isOf(Blocks.NETHER_BRICKS));
        assertTrue(sight.isNearKnownLava(target.getX(), target.getY(), target.getZ()));
    }

    @Test void returnWaypointsSurviveSameDimensionRespawnButNotAnObservedRemoval() {
        var far = FEET.north(120);
        var near = FEET.south(2);
        sight.enterDimension(World.NETHER);
        see(far, Blocks.NETHER_PORTAL);
        see(near, Blocks.NETHER_PORTAL);
        sight.resetForLife();
        sight.enterDimension(World.NETHER);
        assertEquals(2, lead("nether_portal").get("dist").getAsInt());
        see(near, Blocks.AIR);
        var gate = lead("nether_portal");
        assertEquals(far.getZ(), gate.get("z").getAsInt());
        assertEquals(List.of(far), sight.findNearestObservedBlocks(s -> s.isOf(Blocks.NETHER_PORTAL), FEET, 130, 1, null));
        see(far, Blocks.OBSIDIAN);
        assertNull(lead("nether_portal"));
    }

    @Test void aPreviouslyWitnessedBankSurvivesTravelButNeverCountsAsLocalSupply() {
        sight.enterDimension(World.OVERWORLD);
        var rim = FEET.east(130);
        for (int i = 0; i < 3; i++) see(rim.east(i), Blocks.LAVA);
        see(rim.up(4), Blocks.LAVA);
        assertNull(lead("lava_bank_clue"), "separate shelves must stay separate");
        see(rim.east(3), Blocks.LAVA);
        // Model the local resource index aging out during travel.
        sight.observedLava().clear();
        sight.resetForLife();
        var bank = lead("lava_bank_clue");
        assertEquals(130, bank.get("x").getAsInt());
        assertEquals(4, bank.get("previouslySeenStill").getAsInt());
        assertTrue(bank.get("needsRecheck").getAsBoolean());
        assertTrue(sight.observedLava().isEmpty());
        assertEquals(0, LavaSearch.bestClusterSize(sight, FEET, 40));
        assertEquals("lava_bank_clue", sight.travelLeadsFrom(rim.west(15)).getAsJsonArray("nearest")
            .get(0).getAsJsonObject().get("kind").getAsString(), "near the bank still needs a sighting");
        see(rim, Blocks.LAVA);
        assertTrue(sight.travelLeadsFrom(rim.west(15)).getAsJsonArray("nearest").isEmpty());
        sight.enterDimension(World.NETHER);
        assertNull(lead("lava_bank_clue"));
        sight.enterDimension(World.OVERWORLD);
        assertNotNull(lead("lava_bank_clue"));
        see(rim.east(), Blocks.OBSIDIAN);
        assertNull(lead("lava_bank_clue"), "a consumed deposit breaks the group");
    }

    @Test void framesAndFountainAreCluesNotActiveFields() {
        var frame = FEET.west(2);
        sight.enterDimension(World.OVERWORLD);
        see(FEET, Blocks.CRACKED_STONE_BRICKS);
        see(frame, Blocks.END_PORTAL_FRAME);
        assertNotNull(lead("stronghold_clue"));
        assertEquals(Set.of(frame), sight.observedEndFrames());
        assertFalse(lead("end_portal_frame").get("eye").getAsBoolean());
        sight.recordObserved(frame, Blocks.END_PORTAL_FRAME.getDefaultState().with(EndPortalFrameBlock.EYE, true), false);
        assertTrue(lead("end_portal_frame").get("eye").getAsBoolean());
        assertNull(lead("end_portal"));
        assertFalse(Perception.matchesBlockTarget(sight.getObserved(frame), "end_portal"));
        see(FEET, Blocks.END_PORTAL);
        assertNotNull(lead("end_portal"));
        assertNull(lead("end_exit"));
        sight.enterDimension(World.END);
        assertTrue(sight.observedEndFrames().isEmpty());
        see(FEET.down(), Blocks.BEDROCK);
        assertNull(lead("end_fountain_clue"), "a spike cap is also bedrock");
        see(FEET.down().east(3), Blocks.BEDROCK);
        assertNotNull(lead("end_fountain_clue"));
        assertNull(lead("end_exit"));
        see(FEET, Blocks.END_PORTAL);
        assertEquals("end_portal", lead("end_exit").get("block").getAsString());
        sight.enterDimension(World.OVERWORLD);
        see(frame, Blocks.AIR);
        assertTrue(sight.observedEndFrames().isEmpty());
        assertNull(lead("end_portal_frame"));
    }

    @Test void ordinaryObsidianNeedsAnExposedFaceAndCryingObsidianCannotSubstitute() {
        var rock = FEET.east(3);
        sight.enterDimension(World.OVERWORLD);
        see(FEET, Blocks.CRYING_OBSIDIAN);
        see(rock, Blocks.OBSIDIAN);
        assertNull(lead("obsidian"));
        assertFalse(Perception.matchesBlockTarget(sight.getObserved(FEET), "obsidian"));
        see(rock.up(), Blocks.AIR);
        assertEquals(rock.getX(), lead("obsidian").get("x").getAsInt());
        see(rock.up(), Blocks.STONE);
        assertNull(lead("obsidian"));
    }

    @Test void occupiedFrameIsNeverTheMiningLeadAndDoesNotMaskAnotherDeposit() {
        sight.enterDimension(World.OVERWORLD);
        var paid = FEET.east(2);
        var spare = FEET.north(8);
        see(paid, Blocks.OBSIDIAN);
        see(paid.up(), Blocks.AIR);
        var first = sight.travelLeadsFrom(FEET, paid::equals).getAsJsonArray("nearest");
        assertEquals(1, first.size());
        assertEquals("reserved_obsidian", first.get(0).getAsJsonObject().get("kind").getAsString());
        see(spare, Blocks.OBSIDIAN);
        see(spare.up(), Blocks.AIR);
        for (boolean local : new boolean[]{true, false}) {
            var both = sight.nearestLandmarks(FEET, local, paid::equals);
            assertEquals(2, both.size());
            assertEquals("obsidian", both.get(0).getAsJsonObject().get("kind").getAsString());
            assertEquals(spare.getZ(), both.get(0).getAsJsonObject().get("z").getAsInt());
        }
        assertEquals(paid.getX(), lead("obsidian").get("x").getAsInt());
        see(spare.up(), Blocks.DEEPSLATE);
        assertEquals(first, sight.travelLeadsFrom(FEET, paid::equals).getAsJsonArray("nearest"));
    }

    @Test void roofSightingsAndFarmsAreDistinctFromConfirmedSupplies() {
        sight.enterDimension(World.OVERWORLD);
        BlockPos roof = FEET.east(60).up(6);
        see(FEET.north(), Blocks.OAK_LOG);
        see(FEET.west(), Blocks.OAK_PLANKS);
        assertNull(lead("building_clue"));
        see(roof, Blocks.OAK_STAIRS);
        assertEquals("oak_stairs", lead("building_clue").get("block").getAsString());
        assertNull(lead("village_clue"));
        assertNull(lead("bed"));
        assertNull(lead("chest"));
        see(roof, Blocks.AIR);
        assertNull(lead("building_clue"));
        see(roof.down(), Blocks.GLASS_PANE);
        see(FEET.south(), Blocks.FARMLAND);
        assertNotNull(lead("farm_clue"));
        assertNull(lead("hay_block"));
        see(FEET.south(2), Blocks.HAY_BLOCK);
        assertEquals("hay_block", lead("hay_block").get("block").getAsString());
        sight.enterDimension(World.NETHER);
        see(roof.down(), Blocks.GLASS_PANE);
        assertNull(lead("building_clue"));
        assertNull(lead("farm_clue"));
    }

    @Test void sparseRidgeRemainsAHeadingAcrossPruningButNeverSuppliesUnseenGround() {
        sight.enterDimension(World.OVERWORLD);
        var trunk = FEET.east(165).up(4);
        var crown = trunk.up(3);
        see(trunk, Blocks.ACACIA_LOG);
        see(crown, Blocks.ACACIA_LEAVES);
        sight.pruneTrees(FEET);
        sight.pruneTrees(FEET.east(3));
        assertEquals(trunk, sight.nearestObserved(sight.observedLogs(), FEET, Perception.TREE_MEMORY_RANGE, null));
        assertTrue(sight.observedLeaves().contains(crown));
        assertNull(sight.getObserved(trunk.down()));
        see(trunk, Blocks.AIR);
        assertTrue(sight.observedLogs().isEmpty());
        sight.pruneTrees(FEET.west(32));
        assertTrue(sight.observedLeaves().isEmpty());
    }

    @Test void aPlankIsUsableMaterialEvenWhenItDoesNotProveABuilding() {
        sight.enterDimension(World.OVERWORLD);
        var wood = FEET.east(34);
        see(wood, Blocks.DARK_OAK_PLANKS);
        assertNull(lead("building_clue"));
        assertTrue(sight.observedLogs().isEmpty());
        var sighting = lead("planks");
        assertNotNull(sighting);
        assertEquals("dark_oak_planks", sighting.get("block").getAsString());
        assertTrue(TaskRunner.matchesGatherTarget(sight.getObserved(wood), sighting.get("block").getAsString()));
        see(wood, Blocks.AIR);
        assertNull(lead("planks"));
        see(wood, Blocks.OAK_SLAB);
        assertNull(lead("planks"));
        sight.recordObserved(wood, Blocks.OAK_PLANKS.getDefaultState(), true);
        assertNull(lead("planks"));
    }

    @Test void landmarksReportObservedMaterialsNotUnseenStructuresOrLoot() {
        sight.enterDimension(World.OVERWORLD);
        see(FEET.east(), Blocks.NETHER_BRICK_FENCE);
        see(FEET.west(), Blocks.SPAWNER);
        see(FEET.north(), Blocks.BELL);
        see(FEET.south(), Blocks.TRIAL_SPAWNER);
        see(FEET.down(), Blocks.BEDROCK);
        assertNull(lead("nether_fortress_clue"));
        assertNull(lead("end_fountain_clue"));
        assertNull(lead("chest"));
        assertEquals("spawner", lead("spawner").get("block").getAsString());
        assertEquals("bell", lead("village_clue").get("block").getAsString());
        assertNotNull(lead("trial_spawner"));
        sight.enterDimension(World.NETHER);
        see(FEET.east(), Blocks.NETHER_BRICK_FENCE);
        assertEquals("nether_brick_fence", lead("nether_fortress_clue").get("block").getAsString());
    }

    @Test void physicalNeighborhoodKeepsTwelveFullCellsAndHidesOuterCornerOresFromResourceMemory() {
        sight.enterDimension(World.OVERWORLD);
        // Count the exact 12 full-state / 24 geometric-only split across the 3x3x4 prism.
        int fullCount = 0, geomCount = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 2; dy++) {
                    if (Perception.isFullPhysicalCell(dx, dy, dz)) fullCount++;
                    else geomCount++;
                }
            }
        }
        assertEquals(12, fullCount);
        assertEquals(24, geomCount);

        // Place hidden ores and a chest in outer/corner cells (yellow) and ordinary stone/air in touching cells (green).
        BlockPos diagDiamond = FEET.add(1, 0, 1);
        BlockPos diagIron = FEET.add(-1, 1, -1);
        BlockPos belowSideOre = FEET.add(1, -1, 0);
        BlockPos aboveSideChest = FEET.add(0, 2, 1);
        BlockPos diagFloor = FEET.add(1, -1, -1);
        BlockPos sideFloor = FEET.add(0, -1, -1);
        BlockPos diagLava = FEET.add(-1, -1, 1);

        sight.recordPhysicalNeighborhood(FEET, pos -> {
            if (pos.equals(diagDiamond)) return Blocks.DIAMOND_ORE.getDefaultState();
            if (pos.equals(diagIron)) return Blocks.IRON_ORE.getDefaultState();
            if (pos.equals(belowSideOre)) return Blocks.DEEPSLATE_IRON_ORE.getDefaultState();
            if (pos.equals(aboveSideChest)) return Blocks.CHEST.getDefaultState();
            if (pos.equals(diagLava)) return Blocks.LAVA.getDefaultState();
            if (pos.getY() == FEET.getY() - 1) return Blocks.STONE.getDefaultState();
            return Blocks.AIR.getDefaultState();
        });

        // None of the 24 yellow cells may leak their BlockState or enter resource/landmark memory!
        assertNull(sight.getObserved(diagDiamond));
        assertNull(sight.getObserved(diagIron));
        assertNull(sight.getObserved(belowSideOre));
        assertNull(sight.getObserved(aboveSideChest));
        assertNull(sight.getObserved(diagFloor));
        assertNull(sight.getObserved(sideFloor));
        assertNull(sight.getObserved(diagLava));
        assertTrue(sight.nearestOreTargets(Perception.OreKind.DIAMOND, FEET, 8, null).isEmpty());
        assertTrue(sight.nearestOreTargets(Perception.OreKind.IRON, FEET, 8, null).isEmpty());
        assertTrue(sight.observedContainers().isEmpty());

        // Geometric classes are still preserved for all 24 outer/corner cells.
        assertEquals(CombatPlanner.CellKind.SOLID, sight.getPhysicalKind(diagDiamond.getX(), diagDiamond.getY(), diagDiamond.getZ()));
        assertEquals(CombatPlanner.CellKind.SOLID, sight.getPhysicalKind(belowSideOre.getX(), belowSideOre.getY(), belowSideOre.getZ()));
        assertEquals(CombatPlanner.CellKind.HAZARD, sight.getPhysicalKind(diagLava.getX(), diagLava.getY(), diagLava.getZ()));
        assertEquals(CombatPlanner.CellKind.SOLID, sight.combatFlowProbe().probe(diagFloor.getX(), diagFloor.getY(), diagFloor.getZ()));

        // All 12 directly touching green cells still retain full BlockState.
        assertTrue(sight.getObserved(FEET.down()).isOf(Blocks.STONE));
        assertTrue(sight.getObserved(FEET).isOf(Blocks.AIR));
        assertTrue(sight.getObserved(FEET.up(2)).isOf(Blocks.AIR));
        assertTrue(sight.getObserved(FEET.east()).isOf(Blocks.AIR));

        // Navigation still works into cardinal and diagonal neighbors via geometric-only cells,
        // while refusing diagonal hazard footing.
        var pf = new Pathfinder();
        var walkOpts = new Pathfinder.Options(false, false, false, false, false, true, 1, 0);
        assertTrue(pf.search(sight, null, FEET, Pathfinder.Goal.near(FEET.north(), 0), walkOpts).complete());
        assertTrue(pf.search(sight, null, FEET, Pathfinder.Goal.near(FEET.add(1, 0, -1), 0), walkOpts).complete());
        assertFalse(pf.search(sight, null, FEET, Pathfinder.Goal.near(FEET.add(-1, 0, 1), 0), walkOpts).complete());

        // Once visually confirmed by normal raycasting, a yellow cell legitimately acquires full BlockState.
        see(diagDiamond, Blocks.DIAMOND_ORE);
        assertTrue(sight.getObserved(diagDiamond).isOf(Blocks.DIAMOND_ORE));
        assertEquals(List.of(diagDiamond), sight.nearestOreTargets(Perception.OreKind.DIAMOND, FEET, 8, null));
    }
}
