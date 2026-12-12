package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class MiningPursuitTest {
    @BeforeAll
    static void bootstrap() {
        VanillaTags.load();
    }

    @Test
    void aVisibleFaceIsNotPickupReachAndAHighShelfNeedsARealStepOrPillar() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var ore = new BlockPos(108, 18, 19);
        var start = ore.south().down(2);
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(ore.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(start.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i <= 3; i++) sight.recordObserved(start.up(i), Blocks.AIR.getDefaultState(), false);
        var goal = pursuit.oreStance(ore, sight, p -> true);
        assertFalse(goal.isSatisfied(110, 17, 23));
        assertFalse(goal.isSatisfied(108, 17, 22));
        assertFalse(goal.isSatisfied(108, 16, 20), "The shelf would catch the item overhead");
        assertFalse(goal.isSatisfied(108, 19, 19), "Never stand on the target");
        var path = new Pathfinder();
        assertFalse(path.search(sight, null, start, goal, Pathfinder.Options.access(0)).complete());
        var plan = path.search(sight, null, start, goal, Pathfinder.Options.access(1));
        assertTrue(plan.complete());
        assertEquals(Pathfinder.MoveKind.PILLAR, plan.steps().getFirst().kind());
        assertEquals(start.up(), plan.bestNode());
        assertTrue(plan.steps().getFirst().toBreak().isEmpty());
        sight.recordObserved(ore.down(), Blocks.AIR.getDefaultState(), false);
        assertTrue(goal.isSatisfied(108, 16, 20), "An open ceiling cut can fall into pickup reach");
        assertTrue(MiningFace.pickupReach(ore, sight, 108, 16, 19), "A directly overhead face has no intervening shelf");
        sight.recordObserved(ore.down(), Blocks.WATER.getDefaultState(), false);
        assertFalse(goal.isSatisfied(108, 16, 20));
        sight.recordObserved(ore.down(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(ore.down(2), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(ore.down(3), Blocks.AIR.getDefaultState(), false);
        assertFalse(goal.isSatisfied(108, 16, 20), "Do not drop the ore down a witnessed shaft");
    }

    @Test
    void aGapBeforeTheVeinCanBeBridgedButNotOverKnownLava() {
        var start = BlockPos.ORIGIN;
        var sight = new Perception(null, false);
        var ore = start.east(3).up();
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        for (int x = 0; x <= 2; x++) {
            var feet = start.east(x);
            sight.recordObserved(feet.down(), (x == 1 ? Blocks.WATER : Blocks.STONE).getDefaultState(), false);
            for (int i = 0; i < 3; i++) sight.recordObserved(feet.up(i), Blocks.AIR.getDefaultState(), false);
        }
        var goal = new MiningFace.Pursuit().oreStance(ore, sight, p -> true);
        var path = new Pathfinder();
        var plan = path.search(sight, null, start, goal, Pathfinder.Options.access(1));
        assertTrue(plan.complete());
        assertEquals(Pathfinder.MoveKind.BRIDGE, plan.steps().getFirst().kind());
        assertEquals(start.east(2), plan.bestNode());
        sight.recordObserved(start.east().down(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(path.search(sight, null, start, goal, Pathfinder.Options.access(1)).complete());
    }

    @Test
    void aClimbThatKeepsClosingOnTheIronDoesNotTimeOutAtFourHundredTicks() {
        var pursuit = new MiningFace.Pursuit();
        var ore = new BlockPos(-441, 97, -27);
        assertFalse(pursuit.canSearchElsewhere(ore));
        assertTrue(pursuit.canSearchElsewhere(null));
        for (int tick = 0; tick <= 480; tick++) {
            var feet = new BlockPos(-441, 80 + tick / 30, -54 + tick / 20);
            assertTrue(pursuit.advance(ore, feet, 0, tick));
        }
        // Walking back and forth near the same lip is not continuing progress.
        for (int tick = 481; tick < 780; tick++) pursuit.advance(ore, ore.south(3 + tick % 2), 0, tick);
        assertFalse(pursuit.advance(ore, ore.south(3), 0, 780));
        assertFalse(pursuit.canSearchElsewhere(null));
    }

    @Test
    void aDistantFaceCanBeApproachedByCrossingToAWitnessedBankBeforeTheWholeRouteIsKnown() {
        var pursuit = new MiningFace.Pursuit();
        var bank = new BlockPos(76, 37, 34);
        var ore = new BlockPos(84, 32, 14);
        var sight = new Perception(null, false);
        var path = new Pathfinder();
        for (int i = 0; i <= 4; i++) {
            var feet = bank.north(i);
            sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(feet.down(), (i == 1 || i == 2 ? Blocks.WATER : Blocks.STONE).getDefaultState(), false);
        }
        var full = pursuit.oreStance(ore, sight, p -> true);
        assertFalse(path.search(sight, null, bank, full, Pathfinder.Options.access(2)).complete());
        var next = pursuit.nearerBank(bank, ore, p -> true);
        assertFalse(path.search(sight, null, bank, next, Pathfinder.Options.passage(1)).complete());
        var plan = path.search(sight, null, bank, next, Pathfinder.Options.passage(2));
        assertTrue(plan.complete());
        assertEquals(bank.north(4), plan.bestNode());
        assertFalse(full.isSatisfied(76, 37, 30));
    }

    @Test
    void aBlockedBankDoesNotWriteOffTheDepositOrResetForEveryJump() {
        var pursuit = new MiningFace.Pursuit();
        var ore = new BlockPos(84, 32, 14);
        var bank = new BlockPos(76, 37, 34);
        assertTrue(pursuit.advance(ore, bank, 0, 0));
        assertTrue(pursuit.retry(1));
        assertTrue(pursuit.scanning(3));
        assertFalse(pursuit.scanning(30));
        for (int tick = 2; tick < 200; tick++) assertTrue(pursuit.advance(ore, bank, 0, tick));
        assertTrue(pursuit.advance(ore, bank, 1, 200));
        for (int tick = 201; tick < 340; tick++) assertTrue(pursuit.advance(ore, bank, 1, tick));
        for (int tick = 340; tick < 440; tick++) pursuit.advance(ore, null, 1, tick);
        assertFalse(pursuit.advance(ore, bank, 1, 441));
        assertFalse(pursuit.committed(441));
    }

    @Test
    void aCoordinateHintGetsOneLookNotAlternatingExplorationAtTheSixBlockBoundary() {
        var pursuit = new MiningFace.Pursuit();
        var site = new BlockPos(108, -55, -148);
        assertFalse(pursuit.canSearchElsewhere(site));
        assertTrue(pursuit.inspect());
        for (int i = 0; i < 40; i++) pursuit.inspect();
        assertFalse(pursuit.inspect());
        assertFalse(pursuit.canSearchElsewhere(site));
        pursuit.reset();
        assertTrue(pursuit.canSearchElsewhere(null));
    }

    @Test
    void dryDiamondPickCutCanFinishButRepeatedPartialDamageCannotKeepItAlive() {
        var face = new MiningFace();
        var rock = new BlockPos(108, -56, -148);
        for (int tick = 0; tick < 205; tick++) {
            assertTrue(face.request(rock, HARD, rock, HARD, tick, Math.max(0, tick - 18) / 188f));
            face.expire(tick);
        }
        assertTrue(face.working(204));
        assertTrue(face.confirm(rock, 205));
        assertFalse(face.working(206));
        assertNull(face.vein());
        assertTrue(face.request(rock, HARD, rock, HARD, 210, 0));
        assertTrue(face.request(rock, HARD, rock, HARD, 220, 0.3f));
        for (int t = 221; t < 270; t++) face.request(rock, HARD, rock, HARD, t, (t % 10) / 40f);
        assertFalse(face.working(270));
        assertFalse(face.request(rock, HARD, rock, HARD, 270, 0.3f));
    }

    @Test
    void neitherHalfOfAStraddledLedgeIsACutAndAFullWaterContactStillRequiresExit() {
        var floor = new BlockPos(108, -56, -148);
        var feet = new Box(108.6, -55, -147.9, 109.2, -53.2, -147.3);
        assertTrue(MiningFace.supports(feet, floor));
        assertTrue(MiningFace.supports(feet, floor.east()));
        assertFalse(MiningFace.supports(feet, floor.west()));
        assertFalse(MiningFace.readyToCut(true, true, false, 300));
        assertFalse(MiningFace.readyToCut(false, false, false, 300));
        assertFalse(MiningFace.readyToCut(true, false, false, 246));
        assertTrue(MiningFace.readyToCut(true, false, false, 300));
    }

    @Test
    void finalDropCanStillBeInPickupDelayAfterTheNewFaceHasBeenSurveyed() {
        var face = new MiningFace();
        var ore = BlockPos.ORIGIN;
        face.request(ore, DIAMOND, ore, DIAMOND, 100, 0);
        assertFalse(face.awaitingDrop(110));
        assertTrue(face.confirm(ore, 128));
        assertFalse(face.freshOpening(134));
        assertTrue(face.awaitingDrop(134));
        assertFalse(face.awaitingDrop(150));
    }

    @Test
    void floodedObsidianNeedsAnIndependentDryLedgeAndCanBeApproachedFromAnotherSide() {
        var pursuit = new MiningFace.Pursuit();
        var rock = new BlockPos(108, -56, -148);
        pursuit.focus(rock, rock.up());
        var stance = pursuit.stance(rock, true, feet -> !feet.equals(rock.north().up()));
        assertFalse(stance.isSatisfied(108, -55, -148)); // the block being mined
        assertFalse(stance.isSatisfied(108, -55, -149)); // wet tread
        assertFalse(stance.isSatisfied(109, -56, -148)); // level with inflow
        assertTrue(stance.isSatisfied(109, -55, -148));
        assertTrue(pursuit.anotherStance(rock.east().up()));
        assertFalse(stance.isSatisfied(109, -55, -148));
        assertTrue(stance.isSatisfied(107, -55, -148));
        assertTrue(pursuit.anotherStance(rock.west().up()));
        assertFalse(pursuit.anotherStance(rock.south().up()));
    }

    @Test
    void deepslateAliasesUseTheSameDropAndVeinPathAsOrdinaryOre() {
        assertEquals(Perception.OreKind.DIAMOND, TaskRunner.gatherOreKind("deepslate_diamond_ore"));
        assertEquals(Perception.OreKind.IRON, TaskRunner.gatherOreKind("deepslate_iron_ore"));
        assertEquals(Perception.OreKind.COAL, TaskRunner.gatherOreKind("coal_ore"));
        assertNull(TaskRunner.gatherOreKind("copper_ore"));
        assertNull(TaskRunner.gatherOreKind("obsidian"));
    }
}
