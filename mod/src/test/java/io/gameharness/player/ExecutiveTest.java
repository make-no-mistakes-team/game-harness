package io.gameharness.player;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

final class ExecutiveTest {
    private static final Cell START=new Cell(0,64,0);
    private static final Scene.Voxel ROCK=new Scene.Voxel("stone",Scene.Surface.SOLID,1);
    private static final Scene.Voxel AIR=new Scene.Voxel("air",Scene.Surface.AIR,0);
    private static final Scene.Voxel LOG=new Scene.Voxel("oak_log",Scene.Surface.SOLID,1);
    private static final Scene.Voxel LAVA=new Scene.Voxel("lava",Scene.Surface.DANGER,0);
    static Scene sample(int tick,Point at,List<Scene.Seen> delta,Map<String,Integer> stock) {
        return new Scene(tick,1,1,"minecraft:overworld",at,at.plus(0,1.62,0),at.cell(),0,0,
             true,false,false,false,false,false,false,20,20,stock,List.of(),null,-1,delta);
    }
    private static void tread(List<Scene.Seen> facts,Cell feet) {
        facts.add(new Scene.Seen(feet.down(),ROCK));
        facts.add(new Scene.Seen(feet,AIR));
        facts.add(new Scene.Seen(feet.up(),AIR));
    }
    private static Policy stock(int revision,String item,int count) {
        return new Policy(revision,List.of(new Policy.Goal(Policy.Want.STOCK,item,count,null,90)),Set.of(),Map.of(),Map.of());
    }

    @Test void releaseAnAirborneCollisionWhileStillSteeringThroughAnActualFall() {
        var facts=new ArrayList<Scene.Seen>();
        for(int i=0;i<6;i++)tread(facts,START.plus(0,0,i));
        facts.add(new Scene.Seen(START.plus(0,1,5),LOG));
        try(var world=new WorldMemory();var actor=new Executive(world,"wooden_pickaxe",Set.of())) {
            var walk=actor.tick(sample(1,START.base(),facts,Map.of()));
            assertNotNull(walk.frame().move());
            for(int i=2;i<=16;i++) {
                var point=START.base().plus(0,i<=6 ? 1.4-i*.2 : .2,0);
                var scene=new Scene(i,1,1,"minecraft:overworld",point,point.plus(0,1.62,0),
                    point.cell(),0,0,false,true,false,false,false,false,false,20,20,
                    Map.of(),List.of(),null,-1,List.of());
                var next=actor.tick(scene);
                if(i==6)assertNotNull(next.frame().move());
                if(i>=14) {
                    assertNull(next.frame().move());
                    assertEquals("release sustained climbing contact",next.reason());
                }
            }
        }
    }

    @Test void retainingAnObjectiveKeepsTheCounterAndGridAcrossARevision() {
        var first=stock(1,"wooden_pickaxe",1);
        assertTrue(first.sameCommitment(stock(2,"wooden_pickaxe",1)));
        assertFalse(first.sameCommitment(stock(3,"iron_pickaxe",1)));
        assertFalse(first.sameCommitment(stock(4,"wooden_pickaxe",2)));
        assertFalse(first.sameCommitment(new Policy(5,first.goals(),Set.of("craft"),Map.of(),Map.of())));
        assertFalse(first.sameCommitment(new Policy(6,first.goals(),Set.of(),Map.of("stick",2),Map.of())));
    }

    @Test void anObservedResourceOutlivesTheFirstPartialPath() {
        try(var world=new WorldMemory();var actor=new Executive(world,"custom",Set.of())) {
            actor.accept(stock(1,"logs",1));
            var delta=new ArrayList<Scene.Seen>();
            // Both sources are still leads. Only the front route opens.
            for(int i=-2;i<=2;i++)tread(delta,START.plus(0,0,i));
            delta.add(new Scene.Seen(START.plus(0,1,8),LOG));
            delta.add(new Scene.Seen(START.plus(0,1,-9),LOG));
            for(int i=0;i<6;i++) {
                if(i==4)for(int j=3;j<=7;j++)tread(delta,START.plus(0,0,j));
                var d=actor.tick(sample(i+1,START.plus(0,0,Math.min(i,2)).base(),delta,Map.of()));
                if(i==2 || i==3)assertEquals("inspect",d.method());
                if(i>=4)assertTrue(d.frame().move()!=null && d.frame().move().z()>START.z()+3);
                if(d.frame().gaze()!=null)assertTrue(d.frame().gaze().z()>START.z()+2);
                delta.clear();
            }
        }
    }

    @Test void nearbyUnreachableSiblingsShareOneInspectionBudgetEvenWithNoModelReply() {
        try(var world=new WorldMemory();var actor=new Executive(world,"custom",Set.of())) {
            actor.accept(stock(1,"logs",1));
            var facts=new ArrayList<Scene.Seen>();
            for(int x=-5;x<=0;x++)tread(facts,START.plus(x,0,0));
            for(int z=-1;z<=1;z++)for(int y=0;y<4;y++)facts.add(new Scene.Seen(START.plus(6,y,z),LOG));
            int extension=0,departure=0;
            for(int t=1;t<=62;t++) {
                if(t%7==0)actor.accept(stock(t,"logs",1));
                var d=actor.tick(sample(t,START.base(),facts,Map.of()));
                if(d.reason().startsWith("extend approach"))extension++;
                if(d.frame().move()!=null && d.frame().move().x()<START.base().x()){departure=t;break;}
            }
            assertTrue(extension<=16,"renewed the same stance for "+extension);
            assertTrue(departure>0 && departure<=44,"no new viewpoint");
        }
    }

    @Test void explorationCanOutrankAnAttractiveResourceAndYieldToAnUrgentChange() {
        try(var world=new WorldMemory();var actor=new Executive(world,"custom",Set.of())) {
            actor.accept(new Policy(1,List.of(new Policy.Goal(Policy.Want.EXPLORE,"area",4,null,100),
                new Policy.Goal(Policy.Want.STOCK,"logs",2,null,5)),Set.of(),Map.of(),Map.of()));
            var facts=new ArrayList<Scene.Seen>();tread(facts,START);
            facts.add(new Scene.Seen(START.plus(1,1,0),LOG));
            var d=actor.tick(sample(1,START.base(),facts,Map.of()));
            assertEquals("explore",d.choices().getFirst().verb());
            assertNotEquals(Frame.Action.MINE,d.frame().action());
            actor.accept(stock(2,"logs",1));
            assertEquals(Frame.Action.MINE,actor.tick(sample(2,START.base(),facts,Map.of())).frame().action());
        }
    }

    @Test void pickupAcrossALipMustNotDisqualifyTheNextCutWhileFalling() {
        var facts=new ArrayList<Scene.Seen>();
        tread(facts,START);
        var lower=START.plus(0,-1,1);
        tread(facts,lower);
        facts.add(new Scene.Seen(lower.up().up(),AIR));
        facts.add(new Scene.Seen(START.plus(0,0,2),ROCK));
        var drop=new Scene.Contact(12,"item",lower.base(),false,false,"cobblestone");
        var kit=Map.of("wooden_pickaxe",1,"stick",2,"crafting_table",1);
        try(var world=new WorldMemory();var actor=new Executive(world,"stone_pickaxe",Set.of())) {
            for(int t=1;t<=8;t++) {
                double y=t<=2?0:t<=6?-(t-2)*.19:-1;
                Point p=START.base().plus(0,y,t==1?0:.91);
                boolean onGround=t<3 || t>=7;
                var held=t<5 ? kit:Map.of("wooden_pickaxe",1,"stick",2,"crafting_table",1,"cobblestone",1);
                var s=new Scene(t,1,1,"minecraft:overworld",p,p.plus(0,1.62,0),p.cell(),0,30,
                    onGround,false,false,false,false,false,false,20,20,held,t<5?List.of(drop):List.of(),null,-1,facts);
                var decision=actor.tick(s);
                if(t>1 && t<7) {
                    assertEquals("land",decision.method(),"tick "+t);
                    assertEquals(lower.base(),decision.frame().move());
                }
                if(t>=7)assertEquals(Frame.Action.MINE,decision.frame().action(),decision.toString());
            }
        }
    }

    @Test void delayedPolicyCannotSpendARestrictionOrRenewAnOldGoal() {
        try(var world=new WorldMemory();var actor=new Executive(world,"custom",Set.of("mine"))) {
            assertTrue(actor.accept(stock(1,"logs",1)));
            assertFalse(actor.accept(stock(1,"stone",12)));
            var facts=new ArrayList<Scene.Seen>();tread(facts,START);
            facts.add(new Scene.Seen(START.plus(1,1,0),LOG));
            for(int t=1;t<=260;t++) {
                var decision=actor.tick(sample(t,START.base(),facts,Map.of()));
                assertNotEquals(Frame.Action.MINE,decision.frame().action());
            }
            assertTrue(actor.stalled(260)>200,"looking at a sealed situation must not hide a physical stall");
        }
    }

    @Test void aLostViewAtContactCannotTurnAnApproachIntoAPingPongLoop() {
        try(var world=new WorldMemory();var actor=new Executive(world,"custom",Set.of())) {
            actor.accept(stock(1,"logs",1));
            var p=START.base();
            var facts=new ArrayList<Scene.Seen>();
            for(int i=-8;i<=8;i++)tread(facts,START.plus(0,0,i));
            var first=new Scene.Contact(4,"item",p.plus(0,0,6),false,false,"oak_log");
            var second=new Scene.Contact(5,"item",p.plus(0,0,-2),false,false,"oak_log");
            for(int tick=1;tick<=34;tick++) {
                if(tick==15)actor.accept(stock(2,"logs",1));
                var scene=new Scene(tick,1,1,"minecraft:overworld",p,p.plus(0,1.62,0),p.cell(),0,0,
                    true,false,false,false,false,false,false,20,20,Map.of(),
                    tick<13?List.of(first):List.of(second),null,-1,tick==1?facts:List.of());
                var f=actor.tick(scene).frame();
                assertNotNull(f.move(),"dropped approach on tick "+tick);
                assertTrue(f.move().z()>p.z()-.1,"reversed at "+tick);
                p=p.plus(0,0,.165);
            }
            assertTrue(p.distance(first.position())<.6);
            var paid=actor.tick(sample(35,p,List.of(),Map.of("oak_log",1)));
            assertTrue(paid.choices().isEmpty());
        }
    }

    @Test void aRealFailureSurvivesAChangeOfMethodUntilEvidenceOrCooldown() {
        var memory=new Intentions();
        for(int i=1;i<=36;i++) {
            assertTrue(memory.advance("a",i*2,4));
            assertTrue(memory.advance("b",i*2+1,4));
        }
        assertFalse(memory.advance("a",74,4));
        assertFalse(memory.available("a",75));
        assertTrue(memory.available("b",75));
        memory.reset();
        assertTrue(memory.available("a",76));
    }

    @Test void actualStockCancelsOutstandingWorkBeforeAnotherCut() {
        try(var world=new WorldMemory();var actor=new Executive(world,"custom",Set.of())) {
            actor.accept(stock(1,"logs",1));
            var facts=new ArrayList<Scene.Seen>();tread(facts,START);
            facts.add(new Scene.Seen(START.plus(1,1,0),LOG));
            assertEquals(Frame.Action.MINE,actor.tick(sample(1,START.base(),facts,Map.of())).frame().action());
            var d=actor.tick(sample(2,START.base(),facts,Map.of("oak_log",1)));
            assertNotEquals(Frame.Action.MINE,d.frame().action());
            assertEquals("gained oak_log",d.effect());
        }
    }

    @Test void fiveSimulatedMinutesNoNeuralCallbackTwoClosuresAndAChangedStock() {
        try(var world=new WorldMemory();var actor=new Executive(world,"custom",Set.of())) {
            var p=START.base();
            var facts=new ArrayList<Scene.Seen>();
            var goal=START.plus(0,0,1240);
            for (int i=0;i<1242;i++) for(int x=-2;x<=2;x++)tread(facts,START.plus(x,0,i));
            world.update(sample(1,p,facts,Map.of()));
            assertTrue(actor.accept(new Policy(1,List.of(
                new Policy.Goal(Policy.Want.REACH,"ridge",1,goal,90)),Set.of(),Map.of(),Map.of())));
            Motion.Applied prior=new Motion.Applied(0,0,false,false,false,Frame.Action.NONE,"");
            int maxGap=0,stopped=0,blocked=0;
            var hazards=new HashSet<Cell>();
            for(int tick=2;tick<=6001;tick++) {
                var change=new ArrayList<Scene.Seen>();
                if(tick==50 || tick==72) {
                    var obstacle=p.cell().plus(0,0,2);
                    hazards.add(obstacle);
                    change.add(new Scene.Seen(obstacle,LAVA));blocked++;
                }
                var scene=sample(tick,p,change,tick<64? Map.of():Map.of("oak_log",1));
                var decision=actor.tick(scene);
                prior=Motion.stride(scene,decision.frame(),0,0,prior);
                double speed=.164/Math.max(1,Math.hypot(prior.forward(),prior.right()));
                p=p.plus(-prior.right()*speed,0,prior.forward()*speed);
                assertFalse(hazards.contains(p.cell()),"entered fire at "+tick);
                stopped=decision.effect().isEmpty()?stopped+1:0;
                maxGap=Math.max(maxGap,stopped);
            }
            assertEquals(2,blocked);
            assertTrue(p.z()>860,"failed to cross obstacle course, final "+p);
            assertTrue(maxGap<60,"largest gap "+maxGap);
        }
    }
}
