package io.gameharness.survival;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.entity.EntityPose;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FireContactTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final Map<BlockPos, BlockState> world = new HashMap<>();
    private final BlockPos pad = new BlockPos(-4, 25, -8);
    private final Vec3d center = Vec3d.ofBottomCenter(pad);
    private final BlockState rock = Blocks.NETHERRACK.getDefaultState();
    private final BlockState fire = Blocks.FIRE.getDefaultState();
    private final FootingGuard guard = new FootingGuard(world::get, world::get);

    private void tread(BlockPos feet) {
        world.put(feet, Blocks.AIR.getDefaultState());
        world.put(feet.up(), Blocks.AIR.getDefaultState());
        world.put(feet.down(), rock);
    }

    private static Box body(Vec3d at) {
        return new Box(at.x - .3, at.y, at.z - .3, at.x + .3, at.y + 1.8, at.z + .3);
    }

    @Test void residualSidewaysMomentumCannotLiftTheShoulderIntoFire() {
        tread(pad);
        world.put(pad.south(), rock);
        world.put(pad.south().up(), fire);
        assertEquals(FootingGuard.Action.BRAKE, guard.check(center, new Vec3d(0, 0, .061), 0, 0,
            false, true, null, true, 20));
        assertNotEquals(FootingGuard.Action.BRAKE, guard.check(center, new Vec3d(0, 0, -.03), 0, 0,
            false, true, null, true, 20));
        assertTrue(guard.enteringFire(center, Vec3d.ZERO, .707, .707, false));
        world.put(pad.south().up(), Blocks.AIR.getDefaultState());
        assertFalse(guard.enteringFire(center, Vec3d.ZERO, .707, .707, false));
    }

    @Test void overlappingASideFlameCanBeSolvedByCenteringButNotAboveAnOpenDrop() {
        tread(pad);
        var side = pad.south();
        var at = center.add(0, 0, .21);
        world.put(side, fire);
        world.put(side.down(), rock);
        assertEquals(side, FireContact.touching(body(at), world::get));
        assertEquals(pad, FireContact.exit(at, world::get));
        assertFalse(guard.enteringFire(at, Vec3d.ZERO, 0, -1, false));
        assertNull(FireContact.touching(body(center), world::get));
        world.put(pad.down(), Blocks.AIR.getDefaultState());
        assertNull(FireContact.exit(at, world::get), "do not walk off the supporting heel");
        assertEquals(side, FireContact.touching(body(at), world::get));
        world.put(side, Blocks.AIR.getDefaultState());
        assertNull(FireContact.touching(body(at), world::get), "burning after clearing fire is a different state");
    }

    @Test void onlyALevelDryExitWithHeadroomCanPreemptAContactPunch() {
        tread(pad);
        world.put(pad, Blocks.SOUL_FIRE.getDefaultState());
        world.put(pad.north(), Blocks.LAVA.getDefaultState());
        tread(pad.west());
        world.put(pad.west().up(), fire);
        assertNull(FireContact.exit(center, world::get));
        tread(pad.east());
        assertEquals(pad.east(), FireContact.exit(center, world::get));
        assertNotEquals(FootingGuard.Action.BRAKE, guard.check(center, Vec3d.ZERO, 1, 0, false, false, null, true, 17));
    }

    @Test void aVetoedEscapeFallsBackToPunchingInsteadOfWalkingInPlaceUntilDeath() {
        tread(pad);
        world.put(pad, fire);
        tread(pad.east());
        world.put(pad.east().north(), fire);
        var at = center.add(-.10, 0, -.10);
        var escape = new FireContact.Escape();
        assertEquals(pad.east(), FireContact.exit(at, world::get));
        assertEquals(FootingGuard.Action.BRAKE, guard.check(at, Vec3d.ZERO, .87, -.49, false,
            false, null, true, 14), "the shoulder would enter another burning cell");
        assertEquals(pad.east(), escape.step(50, at, pad, world::get));
        for (int tick = 51; tick < 56; tick++) escape.step(tick, at, pad, world::get);
        for (int tick = 56; tick <= 65; tick++)
            assertNull(escape.step(tick, at, pad, world::get), "hold the crouched punch through the turn");
        assertEquals(pad.east(), escape.step(90, at, pad, world::get), "a new contact can leave normally");
    }

    @Test void aSlowButSuccessfulCrouchedEscapeKeepsWalkingAndCanHandleAnotherFlame() {
        tread(pad);
        world.put(pad, fire);
        tread(pad.south());
        var escape = new FireContact.Escape();
        for (int tick = 1; tick <= 14; tick++)
            assertEquals(pad.south(), escape.step(tick, center.add(0, 0, tick * .045), pad, world::get));
        world.put(pad.south(), fire);
        assertNull(escape.step(15, center, pad, world::get));
        world.put(pad, Blocks.AIR.getDefaultState());
        assertEquals(pad, escape.step(16, center.add(0, 0, .35), pad.south(), world::get));
    }

    @Test void aFlameClickCannotFollowTheOutlineIntoItsSupportOrABlockCorrection() {
        var flame = pad.south();
        var floor = new HeldMining.Support(flame.down(), rock);
        var sight = new LavaBreach.Sight(pad, world::get, world::get);
        var axe = new ItemStack(Items.STONE_AXE);
        for (var state : List.of(fire, Blocks.SOUL_FIRE.getDefaultState())) {
            world.put(flame, state);
            var use = new HeldMining(3, null, null, flame, state, center, EntityPose.CROUCHING, true,
                floor, 2, axe, HeldMining.Purpose.PUT_OUT_FIRE, () -> true);
            assertTrue(use.safeCut(sight, true, false, true));
            var endpoint = FireContact.contact(flame);
            assertEquals(flame, BlockPos.ofFloored(endpoint));
            assertTrue(endpoint.y - flame.getY() < .0625);
            world.put(flame, rock);
            assertFalse(use.safeCut(sight, true, false, true));
            var other = new HeldMining(3, null, null, flame, rock, center, EntityPose.CROUCHING, true,
                floor, 2, axe, HeldMining.Purpose.PUT_OUT_FIRE, () -> true);
            assertFalse(other.safeCut(sight, true, false, true));
        }
    }
}
