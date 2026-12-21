package io.gameharness.survival;

import net.minecraft.util.math.Vec3d;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ChargedProjectilesComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DragonBowTest {
    @BeforeAll static void bootstrapItems() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    private static void intercept(Vec3d target, Vec3d movement, Vec3d inherited) {
        intercept(target, movement, inherited, DragonBow.SPEED);
    }

    private static void intercept(Vec3d target, Vec3d movement, Vec3d inherited, double speed) {
        var origin = new Vec3d(12, 72.62, -5);
        var shot = DragonBow.solve(origin, target, movement, inherited, speed);
        assertNotNull(shot);
        Vec3d position = origin, velocity = shot.direction().multiply(speed).add(inherited);
        for (double tick = 0; tick < shot.flightTicks(); tick++) {
            position = position.add(velocity.multiply(Math.min(1, shot.flightTicks() - tick)));
            velocity = velocity.multiply((double) 0.99f).add(0, -.05, 0);
        }
        assertTrue(position.distanceTo(target.add(movement.multiply(shot.flightTicks()))) < 0.001,
            "Vanilla trajectory should reach the predicted target");
    }

    @Test void crossbowArrowsHaveTheirOwnSpeedAndFlightTime() {
        Vec3d target = new Vec3d(70, 95, 22), motion = new Vec3d(.4, 0, -.2);
        intercept(target, motion, Vec3d.ZERO, DragonBow.CROSSBOW_SPEED);
        var origin = new Vec3d(12, 72.62, -5);
        assertTrue(DragonBow.solve(origin, target, motion, Vec3d.ZERO, DragonBow.CROSSBOW_SPEED).flightTicks()
            < DragonBow.solve(origin, target, motion, Vec3d.ZERO).flightTicks());
    }

    @Test void loadedCrossbowsRemainUsableAfterTheLastArrowWasCharged() {
        ItemStack crossbow = new ItemStack(Items.CROSSBOW);
        assertFalse(DragonBow.usableWeapon(crossbow, ItemStack.EMPTY));
        assertTrue(DragonBow.usableWeapon(crossbow, new ItemStack(Items.ARROW)));
        crossbow.set(DataComponentTypes.CHARGED_PROJECTILES, ChargedProjectilesComponent.of(new ItemStack(Items.ARROW)));
        assertTrue(DragonBow.usableWeapon(crossbow, ItemStack.EMPTY));
        crossbow.set(DataComponentTypes.CHARGED_PROJECTILES, ChargedProjectilesComponent.of(new ItemStack(Items.FIREWORK_ROCKET)));
        assertFalse(DragonBow.usableWeapon(crossbow, new ItemStack(Items.ARROW)));
    }

    @Test void unloadedWeaponsNeedCompatibleAmmunitionAndRemainingDurability() {
        ItemStack bow = new ItemStack(Items.BOW);
        assertTrue(DragonBow.usableWeapon(bow, new ItemStack(Items.ARROW)));
        assertTrue(DragonBow.usableWeapon(bow, new ItemStack(Items.SPECTRAL_ARROW)));
        assertFalse(DragonBow.usableWeapon(bow, ItemStack.EMPTY));
        assertFalse(DragonBow.usableWeapon(bow, new ItemStack(Items.FIREWORK_ROCKET)));
        assertFalse(DragonBow.usableWeapon(new ItemStack(Items.DIAMOND_SWORD), new ItemStack(Items.ARROW)));
        bow.setDamage(bow.getMaxDamage());
        assertFalse(DragonBow.usableWeapon(bow, new ItemStack(Items.ARROW)));
    }

    @Test void arrowsReachStationaryTargetsAtDifferentElevations() {
        intercept(new Vec3d(55, 110, 12), Vec3d.ZERO, Vec3d.ZERO);
        intercept(new Vec3d(-15, 55, 45), Vec3d.ZERO, Vec3d.ZERO);
        intercept(new Vec3d(70, 72, -20), Vec3d.ZERO, Vec3d.ZERO);
    }

    @Test void flyingTargetsAndShooterMotionAreBothAccountedFor() {
        intercept(new Vec3d(55, 90, 12), new Vec3d(-.4, .05, .6), Vec3d.ZERO);
        intercept(new Vec3d(55, 90, 12), new Vec3d(.1, -.02, -.4), new Vec3d(.2, -.1, -.12));
    }

    @Test void infeasibleAndInvalidShotsAreRejected() {
        assertNull(DragonBow.solve(Vec3d.ZERO, new Vec3d(1000, 0, 0), Vec3d.ZERO, Vec3d.ZERO));
        assertNull(DragonBow.solve(Vec3d.ZERO, new Vec3d(20, 0, 0), new Vec3d(4, 0, 0), Vec3d.ZERO));
        assertNull(DragonBow.solve(Vec3d.ZERO, new Vec3d(Double.NaN, 0, 0), Vec3d.ZERO, Vec3d.ZERO));
    }

    @Test void flyingTargetsAllowTrackingLagWithoutLooseningCrystalShots() {
        assertTrue(DragonBow.aimTolerance(50, .8) > 2);
        assertTrue(DragonBow.aimTolerance(50, 0) < .6);
        assertEquals(DragonBow.aimTolerance(50, 0), DragonBow.aimTolerance(50, .01));
        assertTrue(DragonBow.aimTolerance(1, 2) <= 3);
        assertTrue(DragonBow.aimTolerance(90, 1) < DragonBow.aimTolerance(30, 1));
    }

    @Test void overheadAndWrappedYawUsePhysicalViewSeparation() {
        // Minecraft quantizes each fromPolar input with a 65536-entry sine table.
        double quantization = 2 * 360.0 / 65536;
        assertEquals(.2, DragonBow.alignmentError(Vec3d.fromPolar(-89.9f, 0),
            Vec3d.fromPolar(-89.9f, 180)), quantization);
        assertEquals(2, DragonBow.alignmentError(Vec3d.fromPolar(0, 179),
            Vec3d.fromPolar(0, -179)), quantization);
        assertEquals(Double.POSITIVE_INFINITY, DragonBow.alignmentError(Vec3d.ZERO, new Vec3d(1, 0, 0)));
    }
}
