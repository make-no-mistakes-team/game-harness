package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PortalKitTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final PlayerInventory pack = new PlayerInventory(null);
    private final PlayerScreenHandler screen = new PlayerScreenHandler(pack, false, null);
    private final BlockPos feet = new BlockPos(-5, -54, 18);
    private final Perception sight = new Perception(null, false);
    private final ShoreSite site = new ShoreSite(feet.add(-2,-1,-1), Direction.EAST, Direction.SOUTH);
    private final PortalCaster.CellProbe probe = PortalCaster.observedProbe(sight);
    private final PortalCaster portal = new PortalCaster(null, null, sight, new Pathfinder(),
        new RouteExecutor(null, null, null), null);

    private void pick(int slot, int uses) {
        var tool = new ItemStack(Items.STONE_PICKAXE);
        tool.setDamage(tool.getMaxDamage() - uses);
        pack.setStack(slot, tool);
    }

    private void flat(int uses, int materials) {
        for (int x = -6; x <= 6; x++) for (int z = -6; z <= 6; z++)
            for (int y = -3; y <= 5; y++)
                sight.recordObserved(feet.add(x,y,z), (y < 0 ? Blocks.STONE : Blocks.AIR).getDefaultState(), false);
        for (int z = -5; z < 5; z++) sight.recordObserved(feet.add(5,-1,z), Blocks.LAVA.getDefaultState(), false);
        pack.setStack(0, new ItemStack(Items.WATER_BUCKET));
        pack.setStack(1, new ItemStack(Items.FLINT_AND_STEEL));
        pack.setStack(2, new ItemStack(Items.COBBLED_DEEPSLATE, materials));
        pack.setStack(3, new ItemStack(Items.STICK, 2));
        pack.setStack(4, new ItemStack(Items.CRAFTING_TABLE));
        pick(5, uses);
    }

    private PortalSurvey current() {
        return portal.survey(feet, false, PortalSurvey.Stock.carried(pack));
    }

    @Test void fourUsesDoNotSettleACompleteSearchWithoutARealReplacement() {
        flat(4, 16);
        var before = current();
        assertTrue(before.quote().validSite(), before.quote().reason());
        assertTrue(before.quote().needPick());
        assertFalse(PortalOptions.startable(before.quote()));
        assertNull(CraftCapacity.plan(pack, screen, GuiHands.RecipeId.STONE_PICKAXE, 1, false).blocker());
        assertFalse(PortalOptions.startable(current().quote()), "a craft request is not a pickup");
        pack.removeStack(3);
        assertNotNull(CraftCapacity.plan(pack, screen, GuiHands.RecipeId.STONE_PICKAXE, 1, false).blocker());
        pick(6, 131);
        pack.getStack(2).decrement(3);
        var after = current();
        assertTrue(after.quote().ready());
        portal.start(feet, false, PortalSurvey.Stock.carried(pack));
        assertEquals(PortalCaster.Stage.SCAN_SITE, portal.stage());
    }

    @Test void replacementDebitsItsStoneBeforePricingQuarryAndRequiresActualPickup() {
        flat(4, 9);
        assertTrue(current().quote().needPick());
        pack.removeStack(3);
        pack.getStack(2).decrement(3);
        pick(6, 131);
        var quote = current();
        assertEquals(3, quote.quote().missingSupports());
        assertFalse(PortalOptions.startable(quote.quote()));
        pack.setStack(7, new ItemStack(Items.COBBLESTONE, 2));
        pick(6, 129);
        assertEquals(1, current().quote().missingSupports());
        pack.getStack(7).increment(1);
        pick(6, 128);
        assertTrue(PortalOptions.startable(current().quote()));
    }

    @Test void missingWaterIgnitionOrAHigherTierPickBlocksConstruction() {
        flat(4, 16);
        pack.removeStack(0);
        assertFalse(PortalOptions.startable(current().quote()));
        pack.setStack(0, new ItemStack(Items.WATER_BUCKET));
        pack.removeStack(1);
        assertFalse(PortalOptions.startable(current().quote()));
        pack.setStack(1, new ItemStack(Items.FLINT_AND_STEEL));
        var basin = PortalWorksite.basin(probe, site, null);
        assertNotNull(basin);
        sight.recordObserved(site.a0(), Blocks.DIAMOND_ORE.getDefaultState(), false);
        var quote = PortalSurvey.price(basin, PortalSurvey.Stock.carried(pack),
            PortalSupply.from(basin, probe, sight.observedLava(), Set.of(), Set.of()),
            PortalCaster.ScanReport.EMPTY, PortalSurvey.Progress.NEW, null, 0,
            probe, PortalCaster.Stage.SCAN_SITE, Set.of());
        assertTrue(quote.quote().validSite());
        assertTrue(quote.quote().needPick());
        pick(6, 131);
        var after = PortalSurvey.price(basin, PortalSurvey.Stock.carried(pack),
            PortalSupply.from(basin, probe, sight.observedLava(), Set.of(), Set.of()),
            PortalCaster.ScanReport.EMPTY, PortalSurvey.Progress.NEW, null, 0,
            probe, PortalCaster.Stage.SCAN_SITE, Set.of());
        assertTrue(after.quote().needPick(), "a spare stone pick cannot pay for diamond ore");
        assertFalse(PortalOptions.startable(after.quote()));
    }
}
