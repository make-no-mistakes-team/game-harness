package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class StandingWorkTest {
    private static final String REQUEST = """
        {"run":"run","v":2,"basisLife":2,"basisVisit":4,"basisDimension":"minecraft:overworld",
         "basisTick":40,"basisWorkIds":[],"planId":"new","tasks":[
           {"kind":"explore","target":"seek:passage","count":48,
            "x":null,"y":null,"z":null,"dependsOnPrevious":false}],
         "replaceQueue":false,"goalComplete":false,
         "intents":[{"job":"new-1","radius":16,"ticks":900,"cuts":0,"placements":0}]}
        """;
    private final BlockPos home = new BlockPos(0, 40, 0);
    private final Perception sight = new Perception(null,false);
    private final Pathfinder paths = new Pathfinder();
    private final StandingWork goals = new StandingWork();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void onlyARealNewPhysicalGoalCanOwnRecovery() {
        var wire = StrategistBridge.parsePlan(REQUEST, "run");
        assertTrue(wire.invalid().isEmpty());
        for (String invalid : List.of(REQUEST.replace("new-1","wrong"),
                REQUEST.replace("\"radius\":16","\"radius\":25"),
                REQUEST.replace("\"cuts\":0","\"cuts\":1"),
                REQUEST.replace("\"placements\":0","\"placements\":1"),
                REQUEST.replace("explore","use_item"), REQUEST.replace("900","900.5")))
            assertFalse(StrategistBridge.parsePlan(invalid, "run").invalid().isEmpty(), invalid);
        var task = wire.tasks().getFirst();
        admitted(wire);
        var session = goals.begin(task, home, 100, "partial", "west closed");
        assertNotNull(session);
        var alias = new OrderLedger.Disposition("alias","retained",task.id(),"");
        var retain = new OrderLedger.Change(new OrderLedger.Admission(true,"",List.of(alias)),true,task,null);
        goals.admit(wire.intents(), retain, List.of());
        assertEquals(300, goals.current(task).snapshot(700).get("ticksLeft").getAsInt());
        goals.admit(List.of(), new OrderLedger.Change(new OrderLedger.Admission(true,"",List.of()),true,null,null), List.of());
        assertNull(goals.current(task));
        assertNull(goals.begin(task,home,701,"blocked",""));
        admitted(wire);
        goals.reset();
        assertNull(goals.begin(task,home,710,"partial",""));
    }

    private void admitted(StrategistBridge.IncomingPlan wire) {
        var ledger = new OrderLedger();
        var queue = new ArrayDeque<Task>();
        var change = ledger.admit(null,false,queue,wire.tasks(),false,Set.of(),40,45,t->false,r->{});
        assertTrue(change.admission().accepted(), change.admission().reason());
        goals.admit(wire.intents(),change,queue);
        assertTrue(goals.armed(queue.getFirst()));
    }

    @Test void aDependentFollowerCannotCoverFailureOfItsOwnParent() {
        var task = StrategistBridge.parsePlan(REQUEST,"run").tasks().getFirst();
        var child = new Task("b", TaskKind.CRAFT,"planks",4,null,true,"model",task.id());
        var next = new Task("c", TaskKind.NAVIGATE,"camp",2,home,true,"model");
        assertFalse(StandingWork.hasIndependentWork(task,List.of(child)));
        assertTrue(StandingWork.hasIndependentWork(task,List.of(child,next)));
    }

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void tread(BlockPos at) {
        see(at.down(), Blocks.STONE);
        for (int i = 0; i <= 2; i++) see(at.up(i), Blocks.AIR);
    }

    @Test void disconnectedSourcesDoNotHideAReachableFaceAndAChangedMaterialRevokesTheWalk() {
        for (var order : List.of("mine_ore iron iron_ore", "mine_stone stone stone",
                "gather_wood logs oak_log", "gather_flint flint gravel")) {
            goals.reset();
            var parts = order.split(" ");
            var wire = StrategistBridge.parsePlan(REQUEST.replace("explore", parts[0])
                .replace("seek:passage", parts[1]).replace("48","4"), "run");
            assertTrue(wire.invalid().isEmpty(), order);
            admitted(wire);
            goals.visitStart = 0;
            var session = goals.begin(wire.tasks().getFirst(), home, 20, "partial", "first source blocked");
            var block = net.minecraft.registry.Registries.BLOCK.get(net.minecraft.util.Identifier.ofVanilla(parts[2]));
            for (int n=0; n<=4; n++) tread(home.east(n));
            see(home.west(3), block);
            see(home.east(5), block);
            assertTrue(session.choose(actions(home), home, 20), order + session.reason);
            assertEquals(StandingWork.Method.APPROACH_SOURCE, session.current.method());
            assertEquals(home.east(4), session.current.at());
            assertEquals(home.east(5), session.current.source());
            assertTrue(session.current.path().steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
            see(home.east(5), Blocks.AIR);
            assertFalse(actions(home).valid(session,session.current));
            assertFalse(session.choose(actions(home),home,21));
        }
    }

    @Test void checkingForAnAlternativeDoesNotDestroyExistingWorkOrRenewUsedAuthority() {
        var wire = StrategistBridge.parsePlan(REQUEST, "run");
        admitted(wire);
        var task = wire.tasks().getFirst();
        var preview = goals.begin(task, home, 20, "partial", "pinned");
        assertFalse(preview.choose(actions(home), home, 20));
        goals.declinePreview(preview);
        assertTrue(goals.armed(task));
        wing(Direction.NORTH,Direction.EAST);
        var session = goals.begin(task, home, 30, "partial", "pinned");
        assertTrue(session.choose(actions(home),home,30));
        assertThrows(IllegalStateException.class, () -> goals.declinePreview(session));
        assertFalse(goals.armed(task));
    }

    @Test void aBlindSearchCanReturnToItsObservedOpeningButCannotBuildOrStepThroughChangedGround() {
        var wire = StrategistBridge.parsePlan(REQUEST, "run");
        admitted(wire);
        var session = goals.begin(wire.tasks().getFirst(),home,30,"blind","lost opening");
        for (int i=0; i<=6; i++) tread(home.east(i));
        session.lastView = home.east(6);
        assertTrue(session.choose(actions(home),home,30));
        assertEquals(StandingWork.Method.RETURN_TO_VIEW,session.current.method());
        see(home.east(3),Blocks.LAVA);
        assertFalse(actions(home).valid(session,session.current));
        assertFalse(session.choose(actions(home),home,31));
    }

    private void wing(Direction exit, Direction beyond) {
        for (int i=0; i<=4; i++) tread(home.offset(exit,i));
        var turn = home.offset(exit,4);
        for (int i=1; i<=2; i++) tread(turn.offset(beyond,i));
        for (int i=1; i<=3; i++) for (int j=0; j<3; j++)
            see(home.offset(exit,i).offset(beyond).up(j), Blocks.GRANITE);
    }

    private StandingActions actions(BlockPos feet) {
        return new StandingActions(goals, sight, paths, feet, Vec3d.ZERO, p -> true, e -> false, null);
    }

    @Test void afterTwoPhysicalRefusalsFollowRealKeysToAThirdViewAndRequireAnObservedResult() {
        var wire = StrategistBridge.parsePlan(REQUEST,"run");
        admitted(wire);
        var work = wire.tasks().getFirst();
        var session = goals.begin(work,home,100,"partial","dead end");
        wing(Direction.WEST, Direction.NORTH);
        wing(Direction.EAST, Direction.SOUTH);
        wing(Direction.NORTH, Direction.EAST);
        for (int tick=100;tick<102;tick++) {
            assertTrue(session.choose(actions(home), home, tick), session.reason);
            var view = session.current.view();
            goals.views.start(view);
            var lost = view.plan().steps().getFirst().to();
            see(lost.up(), Blocks.STONE);
            assertFalse(goals.views.valid(view,sight,0,p->true));
        }
        assertTrue(session.choose(actions(home),home,102), session.reason);
        assertEquals(3,session.attempts);
        var choice = session.current;
        assertFalse(goals.views.gained(choice.view(),sight,0));
        goals.views.start(choice.view());
        var pos = Vec3d.ofBottomCenter(home);
        var velocity = Vec3d.ZERO;
        var drive = new Locomotion(new FootingGuard(sight::getObserved,sight::getObserved),sight,new Motor.WorkStance());
        int stepIndex = 0;
        int moving = 0;
        for (int tick=102;tick<=141;tick++) {
            var feet = BlockPos.ofFloored(pos);
            if (feet.equals(choice.at())) break;
            assertTrue(session.choose(actions(feet),feet,tick),session.reason);
            assertSame(choice,session.current);
            var step = choice.path().steps().get(stepIndex);
            if (RouteExecutor.reached(pos,true,step,false,false)) step = choice.path().steps().get(++stepIndex);
            var goal = Vec3d.ofBottomCenter(step.to());
            var d = goal.subtract(pos);
            float yaw = RouteExecutor.landingYaw(step);
            drive.beginTick(tick,pos,true,false);
            drive.toward(Locomotion.Mode.ROUTE, d.horizontalLength(), (float)Math.toDegrees(Math.atan2(-d.x,d.z)),
                yaw,false,false,false,null);
            var keys = drive.resolve(new Locomotion.Body(pos,velocity,yaw,20,true,false,false,false),false,false,false);
            var move = velocity.add(keys.direction(yaw).multiply(.098));
            if (move.horizontalLength() > .03) moving++;
            assertNotEquals(StridePassage.Clearance.BLOCKED, StridePassage.check(sight,pos,move.x,move.z));
            pos = pos.add(move);
            velocity = move.multiply(.546);
        }
        assertTrue(moving > 10);
        assertEquals(choice.at(),BlockPos.ofFloored(pos));
        assertFalse(goals.views.gained(choice.view(),sight,0));
        see(choice.view().question(),Blocks.GRANITE);
        assertTrue(goals.views.gained(choice.view(),sight,0));
        assertFalse(session.choose(actions(home),home,1000), "the allowance cannot be extended by a method change");
    }

    // A long but fully observed winding route fits within one local grant.
    // Two changes close the shortcuts. The provider has no role for 900 ticks.
    @Test void displacedApproachesStillReachTheOriginalWaypointAcrossFortyFiveSeconds() {
        var raw = com.google.gson.JsonParser.parseString(REQUEST).getAsJsonObject();
        var action = raw.getAsJsonArray("tasks").get(0).getAsJsonObject();
        action.addProperty("kind", "navigate");
        action.addProperty("target", "destination");
        action.addProperty("count", 1);
        action.addProperty("x", 0);
        action.addProperty("y", 40);
        action.addProperty("z", 16);
        var bounds = raw.getAsJsonArray("intents").get(0).getAsJsonObject();
        bounds.addProperty("radius", 24);
        bounds.addProperty("ticks", 1200);
        var wire = StrategistBridge.parsePlan(raw.toString(),"run");
        admitted(wire);
        var task = wire.tasks().getFirst();
        var session = goals.begin(task, home, 0, "partial", "interrupted overland route");
        for (int z=0;z<=16;z+=2) {
            for (int x=-14;x<=14;x++) tread(home.add(x,0,z));
            if (z<16) tread(home.add(z%4==0 ? 14 : -14,0,z+1));
        }
        for (int x=0;x<=1;x++) tread(home.add(x,0,1));
        for (int i=0;i<2;i++) {
            assertTrue(session.choose(actions(home),home,i),session.reason);
            assertEquals(StandingWork.Method.REACH,session.current.method());
            var shortcut = session.current.path().steps().stream().map(Pathfinder.Step::to)
                .filter(p->p.getZ()==1).findFirst().orElseThrow();
            assertTrue(shortcut.getX()==0 || shortcut.getX()==1);
            see(shortcut.up(), Blocks.STONE);
        }
        assertTrue(session.choose(actions(home),home,2),session.reason);
        assertEquals(3,session.attempts);
        var chosen = session.current;
        assertEquals(StandingWork.Method.REACH,chosen.method());
        var steps = chosen.path().steps();
        assertTrue(steps.size()>200);
        var drive = new Locomotion(new FootingGuard(sight::getObserved,sight::getObserved),sight,new Motor.WorkStance());
        var pos = Vec3d.ofBottomCenter(home);
        var velocity = Vec3d.ZERO;
        int index=0, lastReached=2, worst=0;
        for (int tick=2; tick<1200; tick++) {
            var feet = BlockPos.ofFloored(pos);
            if (feet.getSquaredDistance(task.pos()) <= 1) {
                assertTrue(tick >= 900, "exercise the complete slow decision interval");
                assertTrue(worst < 40, "each new tread should take less than two seconds");
                assertEquals(3,session.attempts);
                return;
            }
            assertTrue(session.choose(actions(feet), feet, tick), session.reason);
            assertSame(chosen,session.current);
            assertFalse(session.stalled(tick,pos,true),"no paid forward progress at " + tick);
            var step = steps.get(index);
            var next = index+1<steps.size() ? steps.get(index+1) : null;
            boolean corner = next != null && !step.to().subtract(step.from()).equals(next.to().subtract(next.from()));
            if (RouteExecutor.reached(pos,true,step,corner,next==null)) {
                worst = Math.max(worst,tick-lastReached);
                lastReached = tick;
                step = steps.get(++index);
            }
            var aim = Vec3d.ofBottomCenter(step.to()).subtract(pos);
            float yaw = RouteExecutor.landingYaw(step);
            drive.beginTick(tick,pos,true,false);
            drive.toward(Locomotion.Mode.ROUTE,aim.horizontalLength(),(float)Math.toDegrees(Math.atan2(-aim.x,aim.z)),
                yaw,false,false,false,null);
            var keys = drive.resolve(new Locomotion.Body(pos,velocity,yaw,20,true,false,false,false),false,false,false);
            var motion = velocity.add(keys.direction(yaw).multiply(.098));
            assertNotEquals(StridePassage.Clearance.BLOCKED, StridePassage.check(sight,pos,motion.x,motion.z));
            pos = pos.add(motion);
            assertTrue(LavaSurvey.tread(sight, BlockPos.ofFloored(pos)));
            velocity = motion.multiply(.546);
        }
        fail("goal still outstanding after the grant expired");
    }

    @Test void noSafeOpportunityIsARealFailureAndCannotBeMadeIntoACameraLoop() {
        var wire = StrategistBridge.parsePlan(REQUEST,"run");
        admitted(wire);
        var session = goals.begin(wire.tasks().getFirst(),home,100,"partial","no passage");
        tread(home);
        assertFalse(session.choose(actions(home),home,100));
        assertEquals(StandingWork.Phase.EXHAUSTED,session.phase);
        assertEquals(0,session.attempts);
    }

    @Test void aSingleBlockerIsVisibleEvenAfterManySmallPausesAndSafetyKeepsItsOwnClock() {
        var watch = new ContinuityWatch();
        for (int i=0;i<60;i++) watch.sample(i*50_000_000L,1,1,(i&1)==0,false,false);
        watch.sample(3_000_000_000L,1,1,true,false,false);
        assertEquals(3,watch.sample(13_000_000_000L,1,1,true,false,false).level());
        assertEquals(10,watch.sample(13_000_000_001L,1,1,true,false,false).level());
        var shield = watch.sample(14_000_000_000L,1,1,false,true,false);
        assertEquals(0,shield.idleMs());
        assertEquals(14_000,shield.regionMs());
        assertEquals(0,watch.sample(15_000_000_000L,2,2,true,false,false).regionMs());
    }
}
