package io.gameharness.survival;

import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RangedSkillTest {
    @BeforeAll
    static void bootstrapItems() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    @Test
    void leadsAnAscendingTargetAndAccountsForShooterMomentum() {
        Vec3d eye = new Vec3d(0, 1.62, 0), point = new Vec3d(0, 11, 40);
        Vec3d movement = new Vec3d(-.13, 0, .04), flight = new Vec3d(.45, .2, -.09);
        BowShot shot = BowShot.intercept(eye, movement, point, flight);
        assertNotNull(shot);
        assertTrue(shot.direction().x > .1);
        assertIntercept(shot, eye, movement, point, flight);
        assertFalse(shot.ready(24, point.subtract(eye).normalize(), .3));
    }

    @Test
    void fullDrawAndAlignmentAreBothRequiredEvenWhenHoldingOnAHighCrystal() {
        Vec3d point = new Vec3d(53, 38, 0);
        BowShot shot = BowShot.intercept(Vec3d.ZERO, Vec3d.ZERO, point, Vec3d.ZERO);
        assertNotNull(shot);
        assertIntercept(shot, Vec3d.ZERO, Vec3d.ZERO, point, Vec3d.ZERO);
        assertFalse(shot.ready(19, shot.direction(), .6));
        assertFalse(shot.ready(20, point.normalize(), .6));
        assertTrue(shot.ready(20, shot.direction(), .6));
        assertNull(BowShot.intercept(Vec3d.ZERO, Vec3d.ZERO, new Vec3d(8, 95, 0), Vec3d.ZERO));
        assertNull(BowShot.intercept(Vec3d.ZERO, Vec3d.ZERO, point, new Vec3d(3.1, 0, 0)));
    }

    private static void assertIntercept(BowShot shot, Vec3d eye, Vec3d shooter, Vec3d target, Vec3d motion) {
        // Forward integration independent of the solver's accumulated displacement coefficients.
        Vec3d arrow = eye.add(0, -.1, 0), velocity = shot.direction().multiply(3).add(shooter);
        for (double t = shot.ticks(); t > 0; t--) {
            arrow = arrow.add(velocity.multiply(Math.min(1, t)));
            velocity = velocity.multiply(.99f).add(0, -.05, 0);
        }
        assertTrue(arrow.distanceTo(target.add(motion.multiply(shot.ticks()))) < .003);
    }

    @Test
    void aClearStraightRayDoesNotJustifyShootingThroughAnOverhangOrBystander() {
        Vec3d point = new Vec3d(0, 0, 57);
        BowShot shot = BowShot.intercept(Vec3d.ZERO, Vec3d.ZERO, point, Vec3d.ZERO);
        assertNotNull(shot);
        Box ceiling = new Box(-1, 1.5, 25, 1, 5, 30);
        assertTrue(ceiling.raycast(Vec3d.ZERO, point).isEmpty());
        assertFalse(shot.clear(shot.direction(), (a, b) -> ceiling.raycast(a, b).isEmpty()));
        Box other = new Box(-.25, 0, 3, .25, 2, 4);
        assertFalse(shot.clear(shot.direction(), (a, b) -> !RangedSkill.crosses(other, a, b)));
        assertTrue(shot.clear(shot.direction(), (a, b) -> !RangedSkill.crosses(other.offset(2, 0, 0), a, b)));
        assertTrue(shot.clear(shot.direction(), (a, b) -> !RangedSkill.crosses(other.offset(0, 0, 55), a, b)));
    }

    @Test
    void reacquiringAfterCoverOrTeleportDoesNotReuseAStaleLead() {
        var first = new Vec3d(4, 2, 8);
        var next = first.add(.5, 0, 0);
        var lead = RangedSkill.observedMotion(first, next, 1, Vec3d.ZERO);
        assertTrue(lead.x > 0 && lead.x < .5);
        assertEquals(Vec3d.ZERO, RangedSkill.observedMotion(first, next, 6, lead));
        assertEquals(Vec3d.ZERO, RangedSkill.observedMotion(next, next.add(12, 0, 0), 1, lead));
        assertEquals(Vec3d.ZERO, RangedSkill.observedMotion(null, next, 1, lead));
    }

    @Test
    void aThreatTakingOverTheDrawCanSwitchToMeleeOrAnEmptyHandInsteadOfFiring() {
        var hotbar = new SimpleInventory(9);
        hotbar.setStack(8, new ItemStack(Items.BOW));
        hotbar.setStack(0, new ItemStack(Items.LAVA_BUCKET));
        hotbar.setStack(2, new ItemStack(Items.BOW));
        int slot = RangedSkill.cancellationSlot(hotbar, 8);
        assertTrue(hotbar.getStack(slot).isEmpty());
        hotbar.setStack(5, new ItemStack(Items.IRON_SWORD));
        assertEquals(5, RangedSkill.cancellationSlot(hotbar, 8));
        for (int i = 0; i < 9; i++) hotbar.setStack(i, new ItemStack(Items.BOW));
        assertNotEquals(8, RangedSkill.cancellationSlot(hotbar, 8));
    }

    @Test
    void disappearanceAndUnrelatedBlastsAreNeverCrystalProof() {
        assertFalse(RangedSkill.safeCrystalDistance(12 * 12));
        assertTrue(RangedSkill.safeCrystalDistance(14 * 14));
        var impact = new RangedSkill.Impact();
        var crystal = new Vec3d(24, 10, 0);
        impact.explosion(crystal, 100);
        assertFalse(impact.confirmed(101, false, true));
        impact.attack(100, 10, crystal);
        assertFalse(impact.confirmed(101, false, true));
        impact.explosion(crystal, 110);
        assertFalse(impact.confirmed(110, false, true));
        impact.attack(110, 10, crystal);
        impact.explosion(crystal, 112);
        impact.explosion(crystal.add(0, 0, 4), 120);
        assertFalse(impact.confirmed(121, false, true));
        assertTrue(impact.waiting(140));
        impact.explosion(crystal, 141);
        assertTrue(impact.confirmed(142, false, true));
        impact.attack(160, 10, crystal);
        impact.explosion(crystal, 171);
        assertFalse(impact.confirmed(172, false, false));
        assertFalse(impact.confirmed(200, false, true));
        assertFalse(impact.waiting(225));
    }

    @Test
    void aDeathRequiresAnAttackOnTheSameLifeAndACompatibleImpactWindow() {
        var impact = new RangedSkill.Impact();
        assertFalse(impact.confirmed(100, true, false));
        impact.attack(101, 12, null);
        assertFalse(impact.confirmed(103, false, false));
        assertTrue(impact.waiting(110));
        assertFalse(impact.confirmed(113, false, true));
        assertFalse(impact.confirmed(150, true, false));
        impact.attack(160, 0, null);
        assertTrue(impact.confirmed(161, true, false));
        impact.clear();
        assertFalse(impact.confirmed(162, true, true));
        impact.attack(180, 15, null);
        impact.sawDeathFlight(195);
        assertFalse(impact.confirmed(210, false, false));
        assertTrue(impact.waiting(230));
        assertTrue(impact.confirmed(250, true, false));
    }
}
