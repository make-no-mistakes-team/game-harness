package io.gameharness.player;

import static io.gameharness.player.Frame.Action.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.player.Scene.Contact;
import io.gameharness.player.Scene.Voxel;
import io.gameharness.player.Scene.Surface;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class TacticsTest {
    private static final Voxel BLOCK = new Voxel("stone",Surface.SOLID,1);
    private static final Voxel AIR = new Voxel("air",Surface.AIR,0);
    private static final Voxel FIRE = new Voxel("fire",Surface.DANGER,0);
    private static final Policy PLAY = new Policy(1,List.of(),Set.of(),Map.of(),Map.of());
    private static final Policy PEACE = new Policy(2,List.of(),Set.of("attack"),Map.of(),Map.of());
    private static final Cell BASE = new Cell(0,51,0);
    private final Map<Cell,Voxel> terrain = new HashMap<>();
    private final Tactics ai = new Tactics();
    private Cell feet = BASE;
    private int tick, hit = -1, life = 1, visit = 1, hunger = 19;
    private float health = 20;
    private boolean collision;
    private Map<String,Integer> pack = Map.of("iron_sword",1,"shield",1,"bread",2);
    private final Contact shot = new Contact(88,"small_fireball",BASE.base().plus(3,1,0),false,true,null);

    private Scene see(Contact... contacts) {
        return new Scene(++tick,life,visit,"minecraft:the_nether",feet.base(),feet.base().plus(0,1.62,0),
            feet,-90,0,true,collision,false,false,false,false,false,health,hunger,pack,List.of(contacts),null,hit,List.of());
    }

    private void floor(int x,int z) {
        Cell p = BASE.plus(x,0,z);
        terrain.put(p.down(),BLOCK);
        terrain.put(p,AIR);
        terrain.put(p.up(),AIR);
        terrain.put(p.up().up(),AIR);
    }

    private Contact mob(int id,String kind,double x,double z,boolean hostile,boolean attack) {
        return new Contact(id,kind,BASE.base().plus(x,0,z),hostile,attack,null);
    }

    private Contact blaze(double distance,boolean firing) {
        return mob(1,"blaze",distance,0,true,firing);
    }

    @Test void lossOfSightDoesNotInviteUnarmedReturnToTheFiringLane() {
        pack=Map.of();
        for(int x=-10;x<=2;x++)for(int z=-1;z<=1;z++)floor(x,z);
        var archer=mob(21,"pillager",10,0,true,true);
        var first=ai.protect(see(archer),PLAY,terrain::get);
        assertTrue(first.move().x()<feet.base().x());
        assertEquals(NONE,first.action());
        for(int i=1;i<=5;i++) {
            feet=BASE.plus(-i,0,0);
            var view=see();
            var step=ai.protect(view,PLAY,terrain::get);
            assertTrue(step.move().x()<feet.base().x());
            assertEquals(-1,step.entity());
            assertTrue(step.gaze().x()<feet.base().x());
            assertTrue(ai.exposure(view,BASE)>ai.exposure(view,BASE.plus(-8,0,0)));
        }
        visit++;
        var next=see();
        assertNull(ai.protect(next,PLAY,terrain::get));
        assertEquals(0,ai.exposure(next,BASE));
    }

    @Test void pressesTheAttackUnderGuardThenSwapsToReachWithoutClaimingAHit() {
        for (int i=0;i<8;i++) floor(i,0);
        var fire = ai.protect(see(blaze(7,true)),PLAY,terrain::get);
        assertEquals(BLOCK_ACTION,fire.action());
        assertEquals(BASE.plus(1,0,0).base(),fire.move());
        assertFalse(fire.sprint());
        assertEquals(-1,ai.lastEffectTick());
        feet = feet.plus(1,0,0);
        ai.protect(see(blaze(7,true)),PLAY,terrain::get);
        assertEquals(tick,ai.lastEffectTick());
        var target = blaze(6,false);
        var snapshot = see(target);
        assertNull(ai.protect(snapshot,PLAY,terrain::get));
        var advance = ai.pursue(snapshot,PLAY,terrain::get,target);
        assertTrue(advance.sprint());
        assertEquals(NONE,advance.action());
        assertEquals("iron_sword",advance.item());
        var near = blaze(3,false);
        var turn = ai.protect(see(near),PLAY,terrain::get);
        assertEquals(NONE,turn.action());
        hit = 1;
        var swing = ai.protect(see(near),PLAY,terrain::get);
        assertEquals(ATTACK,swing.action());
        assertTrue(ai.lastEffectTick() < tick);
        assertEquals(1,swing.entity());
        assertNotEquals(ATTACK, ai.protect(see(near),PEACE,terrain::get).action());
        assertNull(ai.pursue(see(near),PEACE,terrain::get,near));
        assertNull(ai.pursue(see(),PLAY,terrain::get,near));
    }

    private static final Frame.Action BLOCK_ACTION = Frame.Action.BLOCK;

    @Test void anIncomingShotAndEvenALastProjectileOverrideAnOtherwiseValidSwing() {
        hit = 1;
        assertEquals(BLOCK_ACTION,ai.protect(see(blaze(2,false),shot),PLAY,terrain::get).action());
        assertEquals(BLOCK_ACTION,ai.protect(see(shot),PLAY,terrain::get).action());
        assertNull(ai.protect(see(),PLAY,terrain::get));
        assertNull(ai.protect(see(blaze(42,true)),PLAY,terrain::get));
        assertNull(ai.pursue(see(shot),PLAY,terrain::get,shot));
        assertEquals(-1,ai.lastEffectTick());
    }

    @Test void lowCoverKeepsFeetStillDuringTheChallengeButDoesNotAuthorizeBlindSwings() {
        floor(0,0);
        terrain.put(feet.up().up(),BLOCK);
        var end = mob(2,"enderman",5,0,false,false);
        assertNull(ai.protect(see(end),PLAY,terrain::get));
        var challenge = ai.pursue(see(end),PLAY,terrain::get,end);
        assertTrue(challenge.gaze().y() > feet.y()+2);
        assertNull(challenge.move());
        assertEquals(NONE,challenge.action());
        hit = 2;
        var near = mob(2,"enderman",2,0,true,true);
        assertEquals(ATTACK,ai.protect(see(near),PLAY,terrain::get).action());
        assertNull(ai.pursue(see(),PLAY,terrain::get,near));
        terrain.remove(feet.up().up());
        assertNull(ai.pursue(see(end),PLAY,terrain::get,end));
    }

    @Test void protectNeutralBystandersEvenWithAnExcellentSword() {
        floor(0,0);
        var near = mob(2,"enderman",2,0,true,true);
        var stranger = mob(4,"zombified_piglin",2,1.2,false,false);
        hit = 2;
        assertNotEquals(ATTACK,ai.protect(see(near,stranger),PLAY,terrain::get).action());
        pack = Map.of("stone_axe",1,"diamond_sword",1);
        var swing = ai.protect(see(near,stranger),PLAY,terrain::get);
        assertEquals(ATTACK,swing.action());
        assertEquals("stone_axe",swing.item());
        hit = 4;
        assertNotEquals(ATTACK,ai.protect(see(near,stranger),PLAY,terrain::get).action());
    }

    @Test void noStepToAnUnseenFloorOrAReignitedTreadAndNoFalseJump() {
        floor(0,0);
        assertNull(ai.protect(see(blaze(8,true)),PLAY,terrain::get).move());
        floor(1,0);
        terrain.put(BASE.down(),new Voxel("soul_sand",Surface.PARTIAL,.875));
        var step = ai.protect(see(blaze(8,true)),PLAY,terrain::get);
        assertFalse(step.jump());
        assertNotNull(step.move());
        terrain.put(BASE.plus(1,0,0),FIRE);
        assertNull(ai.protect(see(blaze(8,true)),PLAY,terrain::get).move());
    }

    @Test void aLostShieldTriggersACourseToCoverAndARealMealCanStartBehindTheWall() {
        for (int z=0;z<=3;z++) floor(0,z);
        var wall = BASE.plus(1,0,1);
        terrain.put(wall,BLOCK);
        terrain.put(wall.up(),BLOCK);
        assertFalse(CombatLane.screened(terrain::get,BASE.base().plus(6,1.55,0),feet.base()));
        var fire = blaze(6,true);
        pack = Map.of("bread",1);
        health = 12;
        hunger = 14;
        var sidestep = ai.protect(see(fire),PLAY,terrain::get);
        assertEquals(feet.plus(0,0,1).base(),sidestep.move());
        assertNotEquals(BLOCK_ACTION,sidestep.action());
        assertEquals(-1,ai.lastEffectTick());
        feet = feet.plus(0,0,1);
        var recover = ai.protect(see(),PLAY,terrain::get);
        assertEquals(EAT,recover.action());
        assertEquals(tick,ai.lastEffectTick());
        assertEquals("bread",recover.item());
        assertEquals(EAT,ai.protect(see(),PLAY,terrain::get).action());
        hunger = 18;
        assertNull(ai.protect(see(),PLAY,terrain::get));
    }

    @Test void silentShooterPoseYieldsToNavigationButAnIncomingShotStillGetsTheShield() {
        floor(0,0);
        for (int i=0; i<50; i++) ai.protect(see(blaze(8,true)),PLAY,terrain::get);
        assertNull(ai.protect(see(blaze(8,true)),PLAY,terrain::get));
        assertNull(ai.protect(see(blaze(8,true)),PLAY,terrain::get));
        assertEquals(BLOCK_ACTION,ai.protect(see(blaze(8,true),shot),PLAY,terrain::get).action());
    }

    @Test void aShooterComingCloserCannotBuyAnAdvanceReceipt() {
        floor(0,0);
        floor(1,0);
        ai.protect(see(blaze(8,true)),PLAY,terrain::get);
        ai.protect(see(blaze(6,true)),PLAY,terrain::get);
        assertEquals(-1,ai.lastEffectTick());
    }

    @Test void lifeAndVisitChangesDiscardAllAcquiredEffectsAndPlans() {
        floor(0,0);
        floor(1,0);
        ai.protect(see(blaze(7,true)),PLAY,terrain::get);
        feet = feet.plus(1,0,0);
        ai.protect(see(blaze(7,true)),PLAY,terrain::get);
        assertEquals(tick,ai.lastEffectTick());
        visit++;
        assertNull(ai.protect(see(),PLAY,terrain::get));
        assertEquals(-1,ai.lastEffectTick());
    }
}
