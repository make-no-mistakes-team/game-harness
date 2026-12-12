package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import org.junit.jupiter.api.Test;

final class MiningPursuitTest {
    @Test
    void aClimbThatKeepsClosingOnTheIronDoesNotTimeOutAtFourHundredTicks() {
        var pursuit = new MiningFace.Pursuit();
        var ore = new BlockPos(-441, 97, -27);
        assertFalse(pursuit.canSearchElsewhere(ore));
        assertTrue(pursuit.canSearchElsewhere(null));
        for (int tick = 0; tick <= 480; tick++) {
            var feet = new BlockPos(-441, 80 + tick / 30, -54 + tick / 20);
            assertTrue(pursuit.advance(ore, feet));
        }
        // Walking back and forth near the same lip is not continuing progress.
        for (int tick = 0; tick < 300; tick++) pursuit.advance(ore, ore.south(3 + tick % 2));
        assertFalse(pursuit.advance(ore, ore.south(3)));
        assertFalse(pursuit.canSearchElsewhere(null));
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
