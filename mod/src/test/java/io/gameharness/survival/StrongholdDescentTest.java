package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class StrongholdDescentTest {
    private static final String REQUEST = """
        {"v":2,"run":"s","planId":"r","basisLife":2,"basisVisit":4,"basisTick":40,
         "basisDimension":"minecraft:overworld","basisWorkIds":[],"replaceQueue":true,"goalComplete":false,
         "tasks":[{"kind":"dig_down","target":"stronghold","count":-20,
                   "x":null,"y":null,"z":null,"dependsOnPrevious":false},
                  {"kind":"search_rooms","target":"portal_room:entrance","count":1,
                   "x":null,"y":null,"z":null,"dependsOnPrevious":true}]}
        """;
    private static final BlockPos FEET = new BlockPos(-32, 45, 50);
    private final StrongholdDescent descent = new StrongholdDescent();
    private final StrongholdDescent.Lead lead = new StrongholdDescent.Lead(-32,50,true);
    private final Perception sight = new Perception(null,false);
    private final TaskRunner.Task task = StrategistBridge.parsePlan(REQUEST,"s").tasks().getFirst();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p,block.getDefaultState(),false);
    }

    private static Box boots(BlockPos feet) {
        return new Box(feet.getX()+.2,feet.getY(),feet.getZ()+.2,feet.getX()+.8,feet.getY()+1.8,feet.getZ()+.8);
    }

    private boolean permitted(BlockPos feet, java.util.function.Predicate<BlockPos> safe) {
        return descent.check(feet,boots(feet),sight,safe).action() == StrongholdDescent.Action.EXECUTE;
    }

    private void tread(BlockPos p, Block floor) {
        see(p.down(),floor);
        see(p,Blocks.AIR);
        see(p.up(),Blocks.AIR);
    }

    private StrongholdDescent.Result landing(BlockPos feet) {
        return descent.landing(task,lead,feet,Direction.NORTH,sight,0,p -> true);
    }

    @Test void onlyAPaidTrackOrMeasuredCrossingCanGuideADirectOrder() {
        var launch = Vec3d.ofCenter(FEET).add(0,1,0);
        var flight = new EyeFlight(launch,0,10);
        flight.observe(1,1,launch,1);
        flight.observe(1,4,launch.add(-1,-.8,1),4);
        assertNull(StrongholdDescent.lead(flight,List.of()));
        flight.advance(10,9);
        assertEquals(new StrongholdDescent.Lead(-33,51,true), StrongholdDescent.lead(flight,List.of()));
        var other = new EyeFlight(launch,0,5);
        other.observe(7,1,launch,1);
        other.observe(7,20,launch.add(10,4,0),20);
        other.advance(22,4);
        assertNull(StrongholdDescent.lead(other,List.of(other.bearing())));
        var crossing = List.of(new EyeFlight.Bearing(-28,0,0,1,10),other.bearing());
        var estimate = StrongholdDescent.lead(other,crossing);
        assertNotNull(estimate);
        assertFalse(estimate.dive());
        assertTrue(StrongholdDescent.authorized(task,estimate,FEET,true));
        assertNull(StrongholdDescent.lead(null,crossing));
        assertFalse(StrongholdDescent.authorized(task,null,FEET,true));
        assertFalse(StrongholdDescent.authorized(task,lead,FEET,false));
        assertFalse(StrongholdDescent.authorized(task,lead,FEET.north(13),true));
        assertFalse(StrongholdDescent.authorized(new TaskRunner.Task("field",task.kind(),"stronghold",-20,
            null,true,"field"),lead,FEET,true));
        assertFalse(StrongholdDescent.requested(new TaskRunner.Task("ordinary",task.kind(),"staircase",-20,
            null,true,"model")));
        var rooms = StrategistBridge.parsePlan(REQUEST,"s").tasks().getLast();
        assertTrue(StrongholdRooms.authorized(rooms));
        assertEquals(task.id(),rooms.prerequisite());
        for (String invalid : List.of(REQUEST.replace("-20","-65"), REQUEST.replace("-20","321"),
                REQUEST.replaceFirst("\"x\":null,\"y\":null,\"z\":null","\"x\":1,\"y\":1,\"z\":1")))
            assertFalse(StrategistBridge.parsePlan(invalid,"s").invalid().isEmpty());
    }

    @Test void anObservedWallCanHandOffButUnsafeCutsAndOldEvidenceCannot() {
        tread(FEET,Blocks.STONE);
        var wall = FEET.north();
        for (var p : List.of(wall,wall.up(),wall.down())) see(p,Blocks.MOSSY_STONE_BRICKS);
        var result = landing(FEET);
        assertEquals("completed",result.outcome());
        assertTrue(result.detail().contains(wall.toShortString()));
        assertEquals(wall,StrongholdRooms.entrance(FEET,Direction.NORTH,sight,p -> true));
        descent.reset();
        assertNull(descent.landing(task,lead,FEET,Direction.NORTH,sight,4,p -> true));
        assertFalse(descent.status().contains("masonry"));
        descent.reset();
        var unsafe = descent.landing(task,lead,FEET,Direction.NORTH,sight,0,p -> false);
        assertTrue(unsafe == null || !"completed".equals(unsafe.outcome()));
        see(wall.down(),Blocks.LAVA);
        var exposed = landing(FEET);
        assertTrue(exposed == null || !"completed".equals(exposed.outcome()));
    }

    @Test void floorLimitAloneNeverDiscoversARoomAndARoofIsNotAnEntrance() {
        tread(FEET,Blocks.STONE_BRICKS);
        tread(FEET.east(),Blocks.STONE_BRICKS);
        assertNull(landing(FEET));
        assertTrue(descent.status().contains("masonry"));
        var result = landing(FEET.down(2));
        assertEquals("partial",result.outcome());
        assertTrue(result.detail().contains("masonry at"));
        descent.reset();
        var stone = FEET.down(65);
        tread(stone,Blocks.STONE);
        assertEquals("blocked",landing(stone).outcome());
        tread(stone.north(),Blocks.STONE_BRICK_STAIRS);
        assertEquals("completed",landing(stone).outcome());
    }

    @Test void rechecksEachPlannedCutWhenAnUnknownColumnTurnsOutToBeMasonry() {
        tread(FEET,Blocks.STONE);
        assertNull(landing(FEET));
        var at = FEET.north();
        var cuts = List.of(at.up(),at,at.down());
        var step = new Pathfinder.Step(FEET,at.down(),Pathfinder.MoveKind.STAIR_DOWN,cuts,List.of(),12);
        var original = new Pathfinder.Plan(List.of(step,step),true,at.down(2),false);
        var admitted = descent.first(original);
        assertTrue(descent.owns(admitted));
        assertFalse(descent.owns(original));
        assertEquals(1,admitted.steps().size());
        assertFalse(permitted(FEET,p -> true));
        for (var p : cuts) see(p,Blocks.STONE);
        assertTrue(permitted(FEET,p -> true));
        assertFalse(permitted(FEET,p -> !p.equals(at)));
        see(at.down(),Blocks.CRACKED_STONE_BRICKS);
        assertFalse(permitted(FEET,p -> true));
        assertFalse(descent.goal(FEET,sight).allowsStep(step));
        for (var p : cuts) see(p,Blocks.AIR);
        assertTrue(descent.cleared(sight));
    }

    private Pathfinder.Step firstStair(Direction dir) {
        tread(FEET, Blocks.STONE);
        assertNull(landing(FEET));
        var at = FEET.offset(dir);
        var cuts = List.of(at.up(),at,at.down());
        var step = new Pathfinder.Step(FEET,at.down(),Pathfinder.MoveKind.STAIR_DOWN,cuts,List.of(),12);
        descent.first(new Pathfinder.Plan(List.of(step),true,step.to(),false));
        return step;
    }

    @Test void exposeTheUpperFaceThenRecenterBeforeRemovingAnOverlappingLowerCut() {
        for (var dir : Direction.Type.HORIZONTAL) {
            var step = firstStair(dir);
            var low = step.to();
            var center = boots(FEET);
            var edge = center.offset(dir.getOffsetX()*.24,0,dir.getOffsetZ()*.24);
            assertTrue(MiningFace.supports(edge,low));
            assertTrue(MiningFace.supports(edge,FEET.down()));
            for (var cut : step.toBreak()) see(cut,Blocks.STONE);
            for (var cut : List.of(low.up(2),low.up())) {
                var ready = descent.check(FEET,edge,sight,p -> !MiningFace.supports(edge,p));
                assertEquals(StrongholdDescent.Action.EXECUTE, ready.action());
                assertEquals(cut,ready.at());
                see(cut,Blocks.AIR);
            }
            assertEquals(StrongholdDescent.Action.CENTER,
                descent.check(FEET,edge,sight,p -> !MiningFace.supports(edge,p)).action());
            assertEquals(StrongholdDescent.Action.EXECUTE,
                descent.check(FEET,center,sight,p -> !MiningFace.supports(center,p)).action());
            see(low,Blocks.AIR);
            assertTrue(descent.cleared(sight));
            assertFalse(MiningFace.supports(center,low));
            descent.reset();
        }
    }

    @Test void unwitnessedLowerStoneDoesNotPreventOpeningTheVisibleFaceOrAuthorizeABlindCut() {
        var step = firstStair(Direction.NORTH);
        var top = step.to().up(2);
        see(top,Blocks.STONE);
        var ready = descent.check(FEET,boots(FEET),sight,p -> true);
        assertEquals(StrongholdDescent.Action.EXECUTE,ready.action());
        assertEquals(top,ready.at());
        see(top,Blocks.AIR);
        var look = descent.check(FEET,boots(FEET),sight,p -> true);
        assertEquals(StrongholdDescent.Action.INSPECT,look.action());
        assertEquals(step.to().up(),look.at());
        see(step.to().up(),Blocks.STONE);
        assertTrue(permitted(FEET,p -> true));
        see(step.to(),Blocks.LAVA);
        assertFalse(permitted(FEET,p -> true));
        see(step.to(),Blocks.STONE_BRICKS);
        assertFalse(permitted(FEET,p -> true));
    }

    @Test void aRefusalBeforeRouteExecutionChoosesAnotherColumnAndDescends() {
        sight.enterDimension(World.OVERWORLD);
        var paths = new Pathfinder();
        var from = FEET.west(6).south(3);
        for (var p : BlockPos.iterate(from.add(-1,-1,-1),from.add(1,2,1)))
            see(p.toImmutable(),Blocks.STONE);
        tread(from,Blocks.STONE);
        var opts = StrongholdDescent.STAIRS.withBareHandedEscape();
        assertNull(landing(from));
        var first = paths.search(sight,null,from,descent.goal(from,sight),opts);
        var vetoed = descent.first(first).steps().getFirst();
        assertFalse(permitted(from,p -> !vetoed.toBreak().contains(p)));
        assertNull(descent.blocked(from,"unsafe stair cut"));
        assertNull(landing(from));
        var replacement = paths.search(sight,null,from,descent.goal(from,sight),opts);
        assertFalse(replacement.isEmpty());
        var next = descent.first(replacement).steps().getFirst();
        assertNotEquals(vetoed.to(),next.to());
        assertTrue(permitted(from,p -> true));
        assertEquals(from.getY()-1,next.to().getY());
        assertFalse(next.toBreak().contains(from.down()));
        for (var cut : next.toBreak()) see(cut,Blocks.AIR);
        assertTrue(descent.cleared(sight));
    }

    @Test void exposedRoofEdgeCanLeadToAHorizontalOpeningWithoutBreakingTheRoof() {
        for (var side : Direction.Type.HORIZONTAL) {
            var run = new StrongholdDescentTest();
            run.followEdge(side);
        }
    }

    private void followEdge(Direction side) {
        sight.enterDimension(World.OVERWORLD);
        var paths = new Pathfinder();
        var feet = FEET;
        var removed = new HashSet<BlockPos>();
        removed.add(feet);
        removed.add(feet.up());
        var opts = StrongholdDescent.STAIRS.withBareHandedEscape();
        for (int step = 0; step < 7; ++step) {
            for (var p : BlockPos.iterate(feet.add(-1,-1,-1),feet.add(1,2,1))) {
                int across = (p.getX()-FEET.getX())*side.getOffsetX() + (p.getZ()-FEET.getZ())*side.getOffsetZ();
                boolean masonry = across >= 1 && p.getY() < FEET.getY();
                see(p.toImmutable(),masonry ? Blocks.STONE_BRICKS : removed.contains(p) ? Blocks.AIR : Blocks.STONE);
            }
            var result = landing(feet);
            if (result != null) {
                assertEquals("completed", result.outcome(), result.detail());
                assertEquals(feet.offset(side), StrongholdRooms.entrance(feet,side,sight,p -> true));
                return;
            }
            var path = paths.search(sight,null,feet,descent.goal(feet,sight),opts);
            assertFalse(path.isEmpty(),"no safe edge step at " + feet);
            var next = descent.first(path).steps().getFirst();
            assertTrue(permitted(feet,p -> true));
            for (var cut : next.toBreak()) assertFalse(RoomTrail.clue(sight.remembered(cut)));
            removed.addAll(next.toBreak());
            opts = opts.withStairHint(next.to().getX() - feet.getX(),next.to().getZ() - feet.getZ());
            feet = next.to();
        }
        fail("did not hand off to room search");
    }

    @Test void aDeepSearchKeepsARealStaircaseNearTheLeadAcrossReplans() {
        sight.enterDimension(World.OVERWORLD);
        var paths = new Pathfinder();
        var feet = FEET.east(8);
        var supports = new HashSet<BlockPos>();
        var removed = new HashSet<BlockPos>();
        // Price rock without a client inventory, as in the branch-mine tests.
        var opts = StrongholdDescent.STAIRS.withBareHandedEscape();
        for (int step = 0; step < 90 && feet.getY() > task.count(); ++step) {
            supports.add(feet.down());
            removed.add(feet);
            removed.add(feet.up());
            for (var p : BlockPos.iterate(feet.add(-1,-1,-1),feet.add(1,2,1)))
                see(p.toImmutable(),removed.contains(p) ? Blocks.AIR : Blocks.STONE);
            assertNull(landing(feet));
            var path = paths.search(sight,null,feet,descent.goal(feet,sight),opts);
            assertFalse(path.isEmpty(),"no safe step at " + feet);
            var next = descent.first(path).steps().getFirst();
            assertTrue(permitted(feet,p -> true));
            assertTrue(next.toPlace().isEmpty());
            assertTrue(next.to().getY() >= task.count());
            assertTrue(Math.abs(next.to().getY()-feet.getY()) <= 1);
            assertTrue(next.toBreak().stream().noneMatch(supports::contains));
            removed.addAll(next.toBreak());
            opts = opts.withStairHint(next.to().getX() - feet.getX(),next.to().getZ() - feet.getZ());
            feet = next.to();
            if (step > 15) assertTrue(lead.distance(feet.getX(),feet.getZ()) <= 4);
        }
        assertEquals(task.count(),feet.getY());
        assertEquals("partial",landing(feet).outcome());
    }
}
