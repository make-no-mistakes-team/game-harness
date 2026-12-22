package io.gameharness.player;

import io.gameharness.player.Scene.Seen;
import io.gameharness.player.Scene.Surface;
import io.gameharness.player.Scene.Voxel;
import java.io.DataInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class WorldMemoryTest {
    private static final Cell AT = new Cell(-17,-34,27);
    private static final Voxel ORE = new Voxel("iron_ore",Surface.SOLID,1);
    private static final Voxel AIR = new Voxel("air",Surface.AIR,0);
    private static final Voxel FLOOR = new Voxel("contact_support",Surface.SOLID,1);
    private static final Voxel BODY = new Voxel("contact_air",Surface.PASSABLE,0);
    private static final String HOME = "minecraft:overworld";
    private static final String NETHER = "minecraft:the_nether";

    private static Scene view(int tick, int life, int visit, String dim, Seen... cells) {
        return new Scene(tick,life,visit,dim,AT.up().base(),AT.up().base().plus(0,1.62,0),
            AT.up(),0,0,true,false,false,false,false,false,false,20,20,
            Map.of(), List.of(),null,-1,List.of(cells));
    }

    private static Scene view(int tick, Seen... cells) { return view(tick,1,1,HOME,cells); }
    private static void warm(WorldMemory map, Cell site, int tick) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (map.loading(site) && System.nanoTime() < end) {
            map.update(view(tick++));
            Thread.sleep(1);
        }
        assertFalse(map.loading(site));
    }

    @Test void aRememberedLandingRequiresNewEvidenceBeforeASecondVisitCanUseIt() {
        var map=new WorldMemory();
        map.update(view(1,new Seen(AT,ORE)));
        assertEquals(ORE,map.geometry(AT));
        map.update(view(2,2,2,HOME));
        assertEquals(ORE,map.read(AT));
        assertNull(map.geometry(AT));
        map.update(view(3,2,2,HOME,new Seen(AT,FLOOR)));
        assertEquals("contact_support",map.geometry(AT).id());
        assertEquals(-1,map.lastSeen(AT));
        map.update(view(4,2,2,HOME,new Seen(AT,AIR)));
        assertEquals(AIR,map.geometry(AT));
    }

    @Test void aColdWoodlandLeadCanGuideTheReturnButCannotProvideAStep(@TempDir Path path) throws Exception {
        var crown=AT.plus(175,4,0);
        try(var map=new WorldMemory(path)) {
            map.update(view(1,new Seen(crown,new Voxel("mangrove_leaves",Surface.PARTIAL,1))));
        }
        try(var map=new WorldMemory(path)) {
            var cues=new SearchCues(map);
            Cell answer=null;
            for(int t=1;t<=300 && answer==null;t++) {
                var scene=view(t);
                map.update(scene);
                answer=cues.woodland(scene,"logs");
                Thread.sleep(2);
            }
            assertEquals(crown,answer);
            assertNull(map.geometry(crown));
            map.update(view(400,new Seen(crown,AIR)));
            assertNull(cues.woodland(view(400),"logs"));
        }
    }

    @Test void visibleChangesReplaceLeadsButTheAbsenceOfASampleDoesNot() {
        var map = new WorldMemory();
        assertNull(map.read(AT));
        map.update(view(10,new Seen(AT,ORE)));
        long before = map.revision();
        assertEquals(1,map.newCells());
        map.update(view(11,new Seen(AT,ORE)));
        assertEquals(before,map.revision());
        assertEquals(0,map.newCells());
        map.update(view(20));
        assertEquals(11,map.lastSeen(AT));
        assertEquals(List.of(AT),map.nearest(AT,ORE::equals,20,1));
        assertNull(map.read(AT.down()));
        map.update(view(21,new Seen(AT,AIR)));
        assertTrue(map.revision()>before);
        assertEquals(AIR,map.read(AT));
        assertEquals(21,map.lastSeen(AT));
        assertTrue(map.nearest(AT,ORE::equals,20,1).isEmpty());
    }

    @Test void anonymousSupportDoesNotRefreshAResourceOrNameANewOne() {
        var map = new WorldMemory();
        map.update(view(100,new Seen(AT,ORE)));
        map.update(view(101,new Seen(AT,FLOOR),new Seen(AT.down(),FLOOR)));
        assertEquals(ORE,map.read(AT));
        assertEquals(100,map.lastSeen(AT));
        assertEquals(-1,map.lastSeen(AT.down()));
        assertEquals(List.of(AT),map.nearest(AT,Voxel::support,8,2));
        map.update(view(120,new Seen(AT,BODY)));
        assertTrue(map.read(AT).clear());
        assertEquals(-1,map.lastSeen(AT));
        assertTrue(map.nearest(AT,ORE::equals,8,1).isEmpty());
    }

    @Test void scopesShareOnlyTerrainFromTheCorrectDimension() {
        var map = new WorldMemory();
        map.update(view(1,new Seen(AT,ORE)));
        map.update(view(2,2,1,HOME));
        assertEquals(ORE,map.read(AT));
        assertEquals(-1,map.lastSeen(AT));
        map.update(view(3,2,2,NETHER,new Seen(AT,AIR)));
        assertEquals(AIR,map.read(AT));
        assertTrue(map.nearest(AT,ORE::equals,40,1).isEmpty());
        map.update(view(4,2,3,HOME));
        assertEquals(ORE,map.read(AT));
        assertEquals(-1,map.lastSeen(AT));
    }

    @Test void nearbyAndNearestRespectNegativeCoordinatesSectionsAndDistance() {
        var map = new WorldMemory();
        var a = AT.plus(-2,0,0);
        var b = AT.plus(2,0,0);
        var far = AT.plus(17,0,0);
        map.update(view(0,new Seen(far,ORE),new Seen(b,ORE),new Seen(a,ORE),new Seen(AT,AIR)));
        assertEquals(List.of(a,b),map.nearest(AT,v -> v.equals(ORE) && map.read(AT).clear(),17,2));
        assertEquals(List.of(far),map.nearest(far,ORE::equals,0,2));
        assertEquals(3,map.nearby(AT,2).size());
        assertEquals(0,map.lastSeen(AT));
        assertEquals(List.of(),map.nearest(AT,ORE::equals,1,5));
        assertTrue(map.nearby(AT,Integer.MAX_VALUE).contains(far));
    }

    @Test void rotatingViewsPreserveEveryFrameAcrossHundredsOfSections(@TempDir Path path) throws Exception {
        var samples=new Seen[600];
        for(int i=0;i<samples.length;i++)
            samples[i]=new Seen(AT.plus(16*(i%10),16*((i/10)%6),16*(i/60)),AIR);
        try(var writer=new WorldArchive(path)) {
            for(int t=1;t<=512;t++) {
                writer.record(view(t,samples));
                if(t%8==0)Thread.sleep(8);
            }
        }
        try(var input=new DataInputStream(new GZIPInputStream(Files.newInputStream(path.resolve("history.gz"))))) {
            input.readInt();
            for(int t=1;t<=512;t++) {
                assertEquals(t,input.readInt());
                input.readInt();input.readInt();
                assertEquals(HOME,input.readUTF());
                assertEquals(0,input.readInt());
                assertEquals(samples.length,input.readInt());
                for(int n=0;n<samples.length;n++) {
                    input.skipNBytes(12);
                    int code=input.readInt();
                    if(code<0) {input.readUTF();input.readUTF();input.readDouble();}
                    else assertEquals(0,code);
                }
            }
            assertEquals(-1,input.readInt());
            assertEquals(-1,input.read());
        }
    }

    @Test void durableRestoreNeverPromotesOldFactsOrOverwritesANewerObservation(@TempDir Path root) throws Exception {
        var path = root.resolve("branch");
        try (var map = new WorldMemory(path)) {
            map.update(view(22,new Seen(AT,ORE),new Seen(AT.down(),ORE)));
            map.update(view(23,1,2,NETHER,new Seen(AT,AIR)));
        }
        try (var map = new WorldMemory(path)) {
            map.update(view(1,new Seen(AT,AIR),new Seen(AT.down(),FLOOR)));
            warm(map,AT,2);
            assertEquals(AIR,map.read(AT));
            assertEquals(1,map.lastSeen(AT));
            assertEquals(ORE,map.read(AT.down()));
            assertEquals(-1,map.lastSeen(AT.down()));
        }
        try (var map = new WorldMemory(path)) {
            map.update(view(1));
            warm(map,AT,2);
            assertEquals(AIR,map.read(AT));
            assertEquals(-1,map.lastSeen(AT));
        }
        try (var other = new WorldMemory(root.resolve("independent"))) {
            other.update(view(1));
            warm(other,AT,2);
            assertNull(other.read(AT));
        }
        try (var input = new DataInputStream(new GZIPInputStream(Files.newInputStream(path.resolve("history.gz"))))) {
            input.readInt();
            assertEquals(22,input.readInt(),"historical tick survives replacement");
            assertTrue(input.readAllBytes().length > 100);
        }
    }

    @Test void evictAndReloadWithoutResurrectingSpentMaterial(@TempDir Path path) throws Exception {
        var far = AT.plus(2000,0,0);
        try (var map = new WorldMemory(path,1)) {
            map.update(view(1,new Seen(AT,ORE)));
            map.update(view(2,new Seen(far,ORE)));
            assertEquals(List.of(far),map.nearest(AT,ORE::equals,2500,2));
            assertNull(map.read(AT));
            warm(map,AT,3);
            assertEquals(ORE,map.read(AT));
            map.update(view(900,new Seen(AT,AIR)));
            map.update(view(901,new Seen(far,AIR)));
            warm(map,AT,902);
            assertEquals(AIR,map.read(AT));
        }
    }

    @Test void storageFailureAndInterruptedArchiveAreReported(@TempDir Path path) throws Exception {
        Files.createFile(path.resolve("pending"));
        assertThrows(IllegalStateException.class, () -> new WorldMemory(path).close());
        Path invalid = Files.createFile(path.resolve("file"));
        assertThrows(IllegalStateException.class, () -> new WorldMemory(invalid).close());
    }

    private static Cell findRemote(WorldMemory map, int tick) throws Exception {
        long end = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < end) {
            var found = map.distant(AT,ORE.id());
            if (found.isPresent()) return found.get();
            map.update(view(tick++));
            Thread.sleep(1);
        }
        throw new AssertionError("Cold deposit did not load");
    }

    @Test void remoteQueryRechecksTheNearestLeadAndSkipsTheDepletedOne(@TempDir Path path) throws Exception {
        var east = AT.plus(2600,0,0);
        var west = AT.plus(-3000,0,0);
        try (var map = new WorldMemory(path)) {
            map.update(view(1,new Seen(east,ORE),new Seen(west,ORE),new Seen(east.down(),AIR)));
            map.update(view(2,1,2,NETHER,new Seen(AT.up(),ORE)));
        }
        try (var map = new WorldMemory(path)) {
            map.update(view(1));
            assertTrue(map.distant(AT,ORE.id()).isEmpty());
            assertEquals(east,findRemote(map,2));
            assertEquals(-1,map.lastSeen(east));
            map.update(view(2000,new Seen(east,AIR)));
            assertTrue(map.distant(AT,ORE.id()).isEmpty());
            assertEquals(west,findRemote(map,2001));
            assertEquals(AIR,map.read(east));
        }
        try (var map = new WorldMemory(path)) {
            map.update(view(1));
            assertEquals(west,findRemote(map,2));
        }
    }

    @Test void lateArchiveCannotUndoAnObservedContradiction(@TempDir Path path) throws Exception {
        try (var map = new WorldMemory(path)) {
            map.update(view(1,new Seen(AT,ORE)));
        }
        try (var map = new WorldMemory(path)) {
            map.update(view(1,new Seen(AT,BODY),new Seen(AT,FLOOR)));
            warm(map,AT,2);
            assertEquals(FLOOR,map.read(AT));
            assertTrue(map.nearest(AT,ORE::equals,1,1).isEmpty());
        }
    }

    @Test void corruptedSectionBlocksUseInsteadOfSupplyingInventedTerrain(@TempDir Path path) throws Exception {
        try (var map = new WorldMemory(path)) {
            map.update(view(1,new Seen(AT,ORE)));
        }
        try (var files = Files.newDirectoryStream(path,"*.section")) {
            Files.write(files.iterator().next(),new byte[]{0,1});
        }
        var map = new WorldMemory(path);
        assertThrows(IllegalStateException.class, () -> {
            try (map) {
                map.update(view(2));
                warm(map,AT,3);
            }
        });
    }

    @Test void rememberedContactsKeepTheirLastVisibleTickAndExpireAcrossVisits() {
        var map = new WorldMemory();
        var near = new Scene.Contact(12,"blaze",AT.plus(0,0,3).center(),true,false,null);
        var far = new Scene.Contact(16,"blaze",AT.plus(0,0,23).center(),true,true,null);
        map.update(new Scene(91,1,1,HOME,AT.base(),AT.up().center(),AT,0,0,true,false,
            false,false,false,false,false,20,20,Map.of(),List.of(far,near),null,-1,List.of()));
        map.update(view(100));
        assertEquals(91,map.contactTick("blaze"));
        assertEquals(near,map.recent("blaze",91).orElseThrow());
        assertTrue(map.recent("blaze",92).isEmpty());
        map.update(view(101,1,2,NETHER));
        assertTrue(map.recent("blaze",0).isEmpty());
        assertEquals(-1,map.contactTick("blaze"));
    }
}
