package io.gameharness.survival;

import static io.gameharness.survival.Perception.OreKind.IRON;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class OreProspectTest {
    private static final BlockPos FEET = BlockPos.ORIGIN;
    private final Perception sight = new Perception(null, false);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos at) {
        sight.recordObserved(at.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(at, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(at.up(), Blocks.AIR.getDefaultState(), false);
    }

    private void expose(BlockPos at) {
        sight.recordObserved(at, Blocks.DEEPSLATE_IRON_ORE.getDefaultState(), false);
        sight.recordObserved(at.up(), Blocks.AIR.getDefaultState(), false);
    }

    private BlockPos prospect(boolean nearby) {
        return new OreDeposits(sight, Vec3d.ofBottomCenter(FEET), true, p -> false)
            .prospect(IRON, nearby, Set.of(), p -> true);
    }

    @Test void theRawIndexSurvivesTrimmingButCannotPayACaveSearchAlone() {
        var old = FEET.east(64);
        expose(old);
        expose(FEET.west(65));
        assertEquals(old, prospect(false));
        assertNull(prospect(true));
        sight.trimOldMemory(FEET, 750);
        assertEquals(List.of(old), sight.nearestOreTargets(IRON, FEET, 1, null));
        assertNull(prospect(false));
        sight.recordObserved(old, Blocks.IRON_ORE.getDefaultState(), false);
        assertNull(prospect(false));
        sight.recordObserved(old.up(), Blocks.AIR.getDefaultState(), false);
        assertEquals(old, prospect(false), "no walking map is required to identify an exposed deposit");
        sight.markOreRetired(old);
        assertNull(prospect(false));
    }

    @Test void fourWetSightingsDoNotHideTheFifthFromTheAuthorizedNearbyOrder() {
        for (int i = 1; i <= 4; i++) {
            expose(FEET.east(i));
            sight.recordObserved(FEET.east(i).south(), Blocks.WATER.getDefaultState(), false);
        }
        var viable = FEET.west(5);
        for (int i = 0; i < 5; i++) tread(FEET.west(i));
        expose(viable);
        assertFalse(sight.nearestOreTargets(IRON, FEET, 4, null).contains(viable));
        assertEquals(viable, prospect(false));
        var fields = new FieldWork();
        fields.accept("find", false, List.of(new FieldWork.Rule(FieldWork.When.NEARBY, MINE_ORE, "iron", 3)));
        var search = new Task("cave", EXPLORE_CAVE, "iron", 16, null, true, "model");
        assertTrue(fields.handoffPending(search, 7));
        var kit = new SimpleInventory(41);
        kit.setStack(40, new ItemStack(Items.STONE_PICKAXE));
        kit.setStack(0, new ItemStack(Items.WOODEN_PICKAXE));
        java.util.function.Function<Task, Task> resolve = work -> {
            if (OreDeposits.suitableUses(IRON, kit) == 0) return null;
            var at = prospect(true);
            return at == null ? null : new Task(work.id(), work.kind(), work.target(), work.count(),
                at, work.safeMode(), work.source());
        };
        assertNull(fields.choose(false, true, FEET, 10, t -> false, resolve));
        kit.setStack(11, kit.removeStack(40));
        var trip = fields.choose(false, true, FEET, 15, t -> false, resolve);
        assertEquals(viable, trip.pos());
        assertEquals(3, trip.count());
        assertTrue(fields.limited(trip));
        assertFalse(fields.pending());
        fields.interrupted(search, trip);
        fields.finish(trip, "partial");
        assertFalse(fields.filledSearch(search));
        assertNull(prospectAfterExclusion(viable));
    }

    private BlockPos prospectAfterExclusion(BlockPos declined) {
        return new OreDeposits(sight, Vec3d.ofBottomCenter(FEET), true, p -> false)
            .prospect(IRON, true, Set.of(), p -> !declined.equals(p));
    }

    @Test void favorADrySideWithoutTreatingSparseTerrainAsADepletedOrForbiddenSite() {
        var sparse = FEET.south(2);
        expose(sparse);
        assertEquals(sparse, prospect(true));
        for (int i = 0; i < 5; i++) tread(FEET.west(i));
        var walked = FEET.west(5);
        expose(walked);
        assertEquals(walked, prospect(true));
        assertEquals(sparse, prospectAfterExclusion(walked));
        assertTrue(sight.observedIron().contains(walked));
        var focus = new MiningFace.Pursuit();
        assertEquals(sparse, focus.chooseSite(sparse, FEET, sight.observedIron(), p -> true));
    }

    @Test void twoHundredPotentialFacesCannotForceAWalkSurveyForACaveReceipt() {
        for (int i = 1; i <= 14; i++)
            for (int j = 1; j <= 15; j++) expose(new BlockPos(i, 0, j));
        int[] checks = {0};
        var probe = new OreDeposits(sight, Vec3d.ofBottomCenter(FEET), true, p -> {
            assertNotEquals(FEET, p, "discovery must not survey the floor");
            return false;
        });
        assertNull(probe.prospect(IRON, false, Set.of(), p -> { checks[0]++; return false; }));
        assertEquals(OreDeposits.SAMPLE, checks[0]);
        assertNotNull(probe.prospect(IRON, false, Set.of(), p -> true));
    }

    @Test void theBoundedPrefixMatchesAnExhaustiveSortEvenAcrossTiesAndSkips() {
        for (int x = -24; x <= 24; x += 2)
            for (int z = -24; z <= 24; z += 2) expose(new BlockPos(x, (x + z) % 7, z));
        var skip = Set.of(FEET, FEET.east(2).up(2), FEET.south(2).up(2));
        var all = sight.nearestOreTargets(IRON, FEET, Integer.MAX_VALUE, skip);
        for (int k : List.of(0, 1, 2, 4, 8, 96, 97)) {
            assertEquals(all.subList(0, k), sight.nearestOreTargets(IRON, FEET, k, skip));
        }
        var local = all.stream().filter(p -> p.getSquaredDistance(FEET) <= 256).limit(96).toList();
        assertEquals(local, sight.nearestOreTargets(IRON, FEET, 96, skip, 16));
        var unavailable = Set.copyOf(all.subList(0, 130));
        assertEquals(all.get(130), sight.nearestMatchingOre(IRON, FEET, skip, p -> !unavailable.contains(p)));
        assertNull(sight.nearestMatchingOre(IRON, FEET, skip, p -> false));
    }
}
