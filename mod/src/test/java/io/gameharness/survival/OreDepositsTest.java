package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class OreDepositsTest {
    private static final BlockPos FEET = BlockPos.ORIGIN;
    private final Perception sight = new Perception(null, false);
    private final SimpleInventory pack = new SimpleInventory(41);
    private final MiningFace.Pursuit pursuit = new MiningFace.Pursuit();
    private final Set<BlockPos> blocked = new HashSet<>();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void exposed(BlockPos p, Block ore) {
        see(p, ore);
        see(p.up(), Blocks.AIR);
    }

    private void tread(BlockPos p) {
        see(p.down(), Blocks.STONE);
        see(p, Blocks.AIR);
        see(p.up(), Blocks.AIR);
    }

    private JsonObject report() {
        var env = new JsonObject();
        StrategistBridge.oreSummary(env, sight, Vec3d.ofBottomCenter(FEET), pack, true,
            blocked::contains, p -> !pursuit.declined(p));
        return env;
    }

    private JsonArray iron() {
        return report().getAsJsonObject("oreDeposits").getAsJsonObject("iron").getAsJsonArray("sites");
    }

    private static BlockPos position(JsonObject site) {
        var p = site.getAsJsonArray("pos");
        return new BlockPos(p.get(0).getAsInt(), p.get(1).getAsInt(), p.get(2).getAsInt());
    }

    private void pick(int slot, Item item, int uses) {
        var tool = new ItemStack(item);
        tool.setDamage(tool.getMaxDamage() - uses);
        pack.setStack(slot, tool);
    }

    @Test void threeBlocksInOneDepositDoNotHideTwoOtherAlternatives() {
        tread(FEET);
        var here = FEET.east().up();
        see(here, Blocks.IRON_ORE);
        see(here.down(), Blocks.IRON_ORE);
        exposed(here.north().up(), Blocks.DEEPSLATE_IRON_ORE);
        for (int i = 1; i < 6; i++) tread(FEET.south(i));
        var walk = FEET.south(6);
        exposed(walk, Blocks.IRON_ORE);
        var distant = FEET.west(28).down(9);
        exposed(distant, Blocks.DEEPSLATE_IRON_ORE);
        var old = report().getAsJsonObject("ores").getAsJsonArray("iron");
        assertEquals(3, old.size());
        var original = sight.nearestOreTargets(Perception.OreKind.IRON, FEET, 3, null);
        for (int i = 0; i < 3; i++) {
            var one = old.get(i).getAsJsonObject();
            assertEquals(Set.of("x", "y", "z", "dist", "heightChange"), one.keySet());
            assertEquals(original.get(i), new BlockPos(one.get("x").getAsInt(), one.get("y").getAsInt(), one.get("z").getAsInt()));
        }
        var sites = iron();
        assertEquals(3, sites.size());
        assertEquals("here", sites.get(0).getAsJsonObject().get("access").getAsString());
        assertEquals(3, sites.get(0).getAsJsonObject().get("seen").getAsInt());
        var approach = sites.get(1).getAsJsonObject();
        assertEquals(walk, position(approach));
        assertEquals("walk", approach.get("access").getAsString());
        assertEquals(5, approach.get("steps").getAsInt());
        var remote = sites.get(2).getAsJsonObject();
        assertEquals(distant, position(remote));
        assertEquals(-9, remote.get("dy").getAsInt());
        assertEquals("unknown", remote.get("access").getAsString());
        assertFalse(remote.has("steps"));
    }

    @Test void theRepresentativeIsAnAccessibleMemberRatherThanTheNearestWall() {
        tread(FEET);
        var wall = FEET.north(2);
        exposed(wall, Blocks.IRON_ORE);
        var other = wall.east();
        exposed(other, Blocks.IRON_ORE);
        tread(FEET.east());
        tread(FEET.east().north());
        var group = iron().get(0).getAsJsonObject();
        assertEquals(other, position(group));
        assertEquals(2, group.get("seen").getAsInt());
        assertEquals("walk", group.get("access").getAsString());
        pursuit.decline(other);
        assertEquals(wall, position(iron().get(0).getAsJsonObject()));
        assertEquals(2, sight.observedIron().size());
        pursuit.reset();
        assertEquals(other, position(iron().get(0).getAsJsonObject()));
        sight.markOreRetired(other);
        assertEquals(1, iron().get(0).getAsJsonObject().get("seen").getAsInt());
        see(wall, Blocks.AIR);
        assertFalse(report().has("oreDeposits"));
    }

    @Test void twoDistantSingletonsDoNotImplyAWalkOrShareTheWrongPickBudget() {
        tread(FEET);
        exposed(FEET.east(46).up(4), Blocks.DEEPSLATE_IRON_ORE);
        exposed(FEET.west(56).up(17), Blocks.IRON_ORE);
        exposed(FEET.north(3), Blocks.COAL_ORE);
        exposed(FEET.south(3), Blocks.DIAMOND_ORE);
        pick(0, Items.WOODEN_PICKAXE, 50);
        pick(31, Items.STONE_PICKAXE, 93);
        pick(40, Items.DIAMOND_PICKAXE, 80);
        var deposits = report().getAsJsonObject("oreDeposits");
        assertEquals(143, deposits.getAsJsonObject("coal").get("pickUses").getAsInt());
        assertEquals(93, deposits.getAsJsonObject("iron").get("pickUses").getAsInt());
        assertEquals(0, deposits.getAsJsonObject("diamond").get("pickUses").getAsInt());
        assertEquals(2, iron().size());
        for (var item : iron()) {
            var site = item.getAsJsonObject();
            assertEquals("unknown", site.get("access").getAsString());
            assertEquals(1, site.get("seen").getAsInt());
            assertFalse(site.has("steps"));
        }
        pick(2, Items.IRON_PICKAXE, 5);
        assertEquals(5, report().getAsJsonObject("oreDeposits").getAsJsonObject("diamond").get("pickUses").getAsInt());
    }

    @Test void sparseMapsAndAnUnobservedOrHazardousTreadCannotPromiseAWalk() {
        tread(FEET);
        var near = FEET.north(2);
        exposed(near, Blocks.IRON_ORE);
        for (int i = 1; i <= 4; i++) tread(FEET.south(i));
        var farther = FEET.south(5);
        exposed(farther, Blocks.IRON_ORE);
        assertEquals(farther, position(iron().get(0).getAsJsonObject()));
        var gap = FEET.south(2);
        for (var hazard : java.util.List.of(Blocks.WATER, Blocks.COBWEB, Blocks.LAVA, Blocks.STONE)) {
            see(gap, hazard);
            assertEquals(near, position(iron().get(0).getAsJsonObject()));
            assertEquals("unknown", iron().get(1).getAsJsonObject().get("access").getAsString());
        }
        tread(gap);
        blocked.add(gap);
        assertEquals(near, position(iron().get(0).getAsJsonObject()));
        blocked.clear();
        sight.recordObserved(gap.down(), Blocks.STONE.getDefaultState(), true);
        assertEquals(near, position(iron().get(0).getAsJsonObject()));
        tread(gap);
        see(gap.up(), Blocks.STONE);
        assertEquals(near, position(iron().get(0).getAsJsonObject()));
    }

    @Test void missingHeadroomOrFootingDoesNotCreateAnObservedStair() {
        tread(FEET);
        var stair = FEET.east().up();
        tread(stair);
        exposed(stair.east(), Blocks.IRON_ORE);
        assertEquals("unknown", iron().get(0).getAsJsonObject().get("access").getAsString());
        see(FEET.up(2), Blocks.AIR);
        assertEquals("walk", iron().get(0).getAsJsonObject().get("access").getAsString());
        see(stair.down(), Blocks.AIR);
        assertEquals("unknown", iron().get(0).getAsJsonObject().get("access").getAsString());
    }

    @Test void aMissingSideCanBeWalkedAroundWithoutInventingABridge() {
        for (int i = 0; i <= 3; i++) tread(FEET.south().east(i));
        tread(FEET);
        tread(FEET.east());
        var face = FEET.east(3);
        exposed(face, Blocks.IRON_ORE);
        var side = FEET.south().east(3);
        blocked.add(FEET.east());
        var route = iron().get(0).getAsJsonObject();
        assertEquals(face, position(route));
        assertEquals("walk", route.get("access").getAsString());
        assertEquals(4, route.get("steps").getAsInt());
        see(side.down(), Blocks.WATER);
        assertEquals("unknown", iron().get(0).getAsJsonObject().get("access").getAsString());
        assertEquals(1, sight.observedIron().size());
        tread(side);
        assertEquals("walk", iron().get(0).getAsJsonObject().get("access").getAsString());
    }

    @Test void fallingAndBalancingOnTheTargetCannotReportAnImmediateCut() {
        tread(FEET);
        var ore = FEET.east().down();
        exposed(ore, Blocks.IRON_ORE);
        see(ore.down(), Blocks.STONE);
        assertEquals("here", iron().get(0).getAsJsonObject().get("access").getAsString());
        for (boolean falling : java.util.List.of(false, true)) {
            var pos = Vec3d.ofBottomCenter(FEET).add(falling ? 0 : .4, 0, 0);
            var env = new JsonObject();
            StrategistBridge.oreSummary(env, sight, pos, pack, !falling, p -> false, p -> true);
            var entries = env.getAsJsonObject("oreDeposits").getAsJsonObject("iron").getAsJsonArray("sites");
            assertEquals("unknown", entries.get(0).getAsJsonObject().get("access").getAsString());
        }
    }

    @Test void aLongWalkOutsideTheLocalWindowStaysUnknown() {
        for (int i = 0; i <= 14; i++) tread(FEET.east(i));
        exposed(FEET.east(15), Blocks.DEEPSLATE_IRON_ORE);
        assertEquals("unknown", iron().get(0).getAsJsonObject().get("access").getAsString());
    }

    @Test void noDiagnosticCombatOnlyEnclosedOrOutOfRangeDepositLeaksIntoTheBrief() {
        sight.enterDimension(World.OVERWORLD);
        var enclosed = FEET.north(8);
        see(enclosed, Blocks.IRON_ORE);
        for (var side : Direction.values()) see(enclosed.offset(side), Blocks.STONE);
        sight.recordObserved(FEET.south(), Blocks.IRON_ORE.getDefaultState(), true);
        see(FEET, Blocks.AIR);
        exposed(FEET.west(65), Blocks.IRON_ORE);
        exposed(FEET.east(64), Blocks.IRON_ORE);
        assertEquals(1, iron().size());
        assertEquals(FEET.east(64), position(iron().get(0).getAsJsonObject()));
        sight.trimOldMemory(FEET, 900);
        assertEquals(0, iron().size());
        sight.enterDimension(World.NETHER);
        assertFalse(report().has("oreDeposits"));
        var diagnostic = new Perception(null, true);
        diagnostic.recordObserved(FEET.east(), Blocks.IRON_ORE.getDefaultState(), false);
        diagnostic.recordObserved(FEET, Blocks.AIR.getDefaultState(), false);
        var env = new JsonObject();
        StrategistBridge.oreSummary(env, diagnostic, Vec3d.ofBottomCenter(FEET), pack, true, p -> false, p -> true);
        assertFalse(env.has("oreDeposits"));
        assertEquals(1, env.getAsJsonObject("ores").getAsJsonArray("iron").size());
    }

    @Test void denseSightingsUseASingleBoundedSampleAndSmallOutputPerKind() {
        for (int x = -24; x <= 24; x += 2) {
            for (int z = -24; z <= 24; z += 2) {
                var p = new BlockPos(x, 0, z);
                exposed(p, Blocks.IRON_ORE);
                exposed(p.up(4), Blocks.COAL_ORE);
                exposed(p.down(4), Blocks.DIAMOND_ORE);
            }
        }
        var env = new JsonObject();
        int[] checks = {0};
        StrategistBridge.oreSummary(env, sight, Vec3d.ofBottomCenter(FEET), pack, true, p -> false,
            p -> { checks[0]++; return true; });
        assertEquals(3 * OreDeposits.SAMPLE, checks[0]);
        var deposits = env.getAsJsonObject("oreDeposits");
        for (var kind : deposits.keySet()) assertEquals(3, deposits.getAsJsonObject(kind).getAsJsonArray("sites").size());
        assertTrue(deposits.toString().length() < 1000);
    }
}
