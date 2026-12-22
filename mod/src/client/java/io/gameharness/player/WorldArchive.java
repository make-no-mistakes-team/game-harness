package io.gameharness.player;

import io.gameharness.player.Scene.Seen;
import io.gameharness.player.Scene.Voxel;
import io.gameharness.player.WorldMemory.Key;
import java.io.*;
import java.nio.file.*;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Single writer, ordered reads. Only detached facts cross this interface.
 * The history is append-only. Current beliefs are compacted by section.
 * The pending marker blocks reopening a partially saved branch.
 */
final class WorldArchive implements AutoCloseable {
    private static final int MAGIC = 0x47484d31; // GHM1
    private interface Command {}
    private record Frame(int tick, int life, int visit, String dimension, List<Seen> samples,
                         List<Scene.Contact> contacts) implements Command {}
    private record Request(Key key, long token) implements Command {}
    record Loaded(Key key, long token, Map<Integer,Voxel> blocks) {}
    record Query(String dimension, Cell from, String id) implements Command {}
    record Result(Query query, Cell at) {}
    private static final int SEARCHES = 8;
    private final ArrayBlockingQueue<Result> matches = new ArrayBlockingQueue<>(SEARCHES);
    private int searches;

    private static final Command FINISH = new Command() {};
    private final ArrayBlockingQueue<Command> inbox = new ArrayBlockingQueue<>(384);
    private static final int MAX_REQUESTS = 64;
    private final ArrayBlockingQueue<Loaded> results = new ArrayBlockingQueue<>(MAX_REQUESTS);
    private final Path directory;
    private final Thread worker;
    private volatile Throwable failure;
    private int outstanding;
    // Keep an entire viewing volume resident without a boxed map
    // entry for every air sample. At most 32 MiB of compressed object
    // references for the cell arrays. Reads get detached snapshots.
    private static final int CAPACITY=2048;
    private static final class Section {
        final Voxel[] blocks=new Voxel[WorldMemory.SIZE];
        final BitSet known=new BitSet(WorldMemory.SIZE);
        void put(int i,Voxel value) {blocks[i]=value;known.set(i);}
        Map<Integer,Voxel> snapshot() {
            var copy=new HashMap<Integer,Voxel>();
            for(int i=known.nextSetBit(0);i>=0;i=known.nextSetBit(i+1))copy.put(i,blocks[i]);
            return copy;
        }
    }
    private final LinkedHashMap<Key,Section> sections = new LinkedHashMap<>(128, .75f, true);
    private final java.util.Set<Key> dirty = new java.util.HashSet<>();

    WorldArchive(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
        worker = Thread.ofPlatform().daemon().name("observed-world-archive").start(this::run);
    }

    void check() {
        if (failure != null) throw new IllegalStateException("Observed world archive failed",failure);
    }

    boolean request(Key key, long token) {
        check();
        if (outstanding >= MAX_REQUESTS
                || !inbox.offer(new Request(key,token))) return false;
        outstanding++;
        return true;
    }

    Loaded poll() {
        Loaded load = results.poll();
        if (load != null) outstanding--;
        return load;
    }

    boolean search(Query query) {
        check();
        if (searches >= SEARCHES || !inbox.offer(query)) return false;
        searches++;
        return true;
    }

    Result result() {
        var match = matches.poll();
        if (match != null) searches--;
        return match;
    }

    void record(Scene scene) {
        check();
        if (scene.observations().isEmpty() && scene.contacts().isEmpty()) return;
        var frame = new Frame(scene.tick(),scene.life(),scene.visit(),scene.dimension(),
            List.copyOf(scene.observations()),List.copyOf(scene.contacts()));
        if (!inbox.offer(frame)) {
            failure = new IllegalStateException("Observation backlog cannot preserve history");
            check();
        }
    }

    private void run() {
        try {
            Files.createDirectories(directory);
            if (Files.isSymbolicLink(directory)) throw new IOException("World directory must be private");
            var pending = Files.createFile(directory.resolve("pending"));
            try (var file = Files.newOutputStream(directory.resolve("history.gz"),
                    StandardOpenOption.CREATE,StandardOpenOption.APPEND,LinkOption.NOFOLLOW_LINKS);
                    var log = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(new BufferedOutputStream(file),65536,true),65536))) {
                log.writeInt(MAGIC);
                int pendingFrames = 0;
                for (;;) {
                    Command cmd = inbox.take();
                    if (cmd == FINISH) break;
                    if (cmd instanceof Request request) {
                        var cells = section(request.key).snapshot();
                        results.add(new Loaded(request.key,request.token,cells));
                    } else if (cmd instanceof Query query) {
                        matches.add(new Result(query, locate(query)));
                    } else if (cmd instanceof Frame frame) {
                        append(frame,log);
                        if (++pendingFrames >= 40) {
                            log.flush();
                            pendingFrames = 0;
                        }
                    }
                }
                log.writeInt(-1);
                for (var entry : sections.entrySet()) write(entry.getKey(),entry.getValue());
            }
            if (failure == null) Files.delete(pending);
        } catch (Exception problem) {
            failure = problem;
        }
    }

    private void append(Frame frame, DataOutputStream log) throws IOException {
        // Store every sample, including unchanged observations, so the
        // witness age can be reconstructed at any earlier decision boundary.
        log.writeInt(frame.tick);
        log.writeInt(frame.life);
        log.writeInt(frame.visit);
        log.writeUTF(frame.dimension);
        log.writeInt(frame.contacts.size());
        for (var contact : frame.contacts) {
            log.writeInt(contact.id());
            log.writeUTF(contact.kind());
            log.writeDouble(contact.position().x());
            log.writeDouble(contact.position().y());
            log.writeDouble(contact.position().z());
            log.writeBoolean(contact.hostile());
            log.writeBoolean(contact.attacking());
            log.writeUTF(contact.drop() == null ? "" : contact.drop());
        }
        log.writeInt(frame.samples.size());
        var palette = new HashMap<Voxel,Integer>();
        Key last = null;
        Section cells = null;
        for (Seen seen : frame.samples) {
            Cell p = seen.cell();
            Voxel block = seen.block();
            log.writeInt(p.x());
            log.writeInt(p.y());
            log.writeInt(p.z());
            Integer code = palette.get(block);
            if (code == null) {
                log.writeInt(-1);
                writeBlock(log,block);
                palette.put(block,palette.size());
            } else log.writeInt(code);
            Key key = Key.of(frame.dimension,p);
            if (!key.equals(last)) {
                cells = section(key);
                last = key;
            }
            int i = WorldMemory.index(p);
            Voxel old = cells.blocks[i];
            Voxel next = WorldMemory.reconcile(old,block);
            if (!next.equals(old)) {
                cells.put(i,next);
                dirty.add(key);
            }
        }
    }

    private static String name(String dim) throws IOException {
        if (!dim.matches("[a-z0-9_.-]+(:[a-z0-9_.-]+)?")) throw new IOException("Invalid dimension key");
        return dim.replace(':','@');
    }

    private Path location(Key key) throws IOException {
        return directory.resolve(name(key.dimension()) + "_" + key.x() + "_" + key.y() + "_" + key.z() + ".section");
    }

    // One small file per material per section. The cold index offers
    // leads only. The consumer must re-read the page before using one.
    private Path index(String dim, String id) throws IOException {
        if (!id.matches("[a-z0-9_.-]+")) throw new IOException("Invalid resource name");
        Path path = directory.resolve("index_" + name(dim) + "=" + id);
        if (Files.isSymbolicLink(path)) throw new IOException("Invalid index directory");
        return path;
    }

    private static boolean named(Voxel block) {
        return !WorldMemory.contact(block) && block.surface() != Scene.Surface.AIR;
    }

    private static BitSet mask(Section section, String id) {
        var cells = new BitSet();
        for(int i=section.known.nextSetBit(0);i>=0;i=section.known.nextSetBit(i+1)) {
            var b=section.blocks[i];
            if(named(b) && id.equals(b.id()))cells.set(i);
        }
        return cells;
    }

    private static Cell nearer(Cell from, Cell best, Key key, BitSet marked) {
        for (int i = marked.nextSetBit(0); i >= 0; i = marked.nextSetBit(i+1)) {
            var next = key.position(i);
            if (best == null || next.distance(from) < best.distance(from)) best = next;
        }
        return best;
    }

    private Cell locate(Query query) throws IOException {
        Cell best = null;
        for (var entry : sections.entrySet()) {
            var key = entry.getKey();
            if (key.dimension().equals(query.dimension()))
                best = nearer(query.from(),best,key,mask(entry.getValue(),query.id()));
        }
        Path folder = index(query.dimension(),query.id());
        if (Files.notExists(folder)) return best;
        try (var stream = Files.newDirectoryStream(folder,"*.bits")) {
            for (var entry : stream) {
                String[] parts = entry.getFileName().toString().split("[_.]");
                Key key = new Key(query.dimension(), Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                    Integer.parseInt(parts[2]));
                if (sections.containsKey(key)) continue;
                try (var in = Files.newInputStream(entry,LinkOption.NOFOLLOW_LINKS)) {
                    byte[] data = in.readNBytes(SIZE_BYTES + 1);
                    if (data.length > SIZE_BYTES) throw new IOException("Invalid resource index");
                    best = nearer(query.from(),best,key,BitSet.valueOf(data));
                }
            }
        }
        return best;
    }

    private static final int SIZE_BYTES = WorldMemory.SIZE / 8;
    private final Map<Key,java.util.Set<String>> previousNames = new HashMap<>();

    private void updateIndex(Key key, Map<Integer,Voxel> blocks) throws IOException {
        var previous = previousNames.remove(key);
        if (!dirty.contains(key)) return;
        var masks = new HashMap<String,BitSet>();
        blocks.forEach((i,b) -> {
            if (named(b)) masks.computeIfAbsent(b.id(),ignored -> new BitSet()).set(i);
        });
        String file = key.x() + "_" + key.y() + "_" + key.z() + ".bits";
        for (String id : previous)
            if (!masks.containsKey(id)) Files.deleteIfExists(index(key.dimension(),id).resolve(file));
        for (var entry : masks.entrySet()) {
            Path folder = index(key.dimension(),entry.getKey());
            Files.createDirectories(folder);
            Files.write(folder.resolve(file),entry.getValue().toByteArray(),StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,LinkOption.NOFOLLOW_LINKS);
        }
    }

    private Section section(Key key) throws IOException {
        var existing = sections.get(key);
        if (existing != null) return existing;
        if (sections.size() >= CAPACITY) {
            var evicted = sections.pollFirstEntry();
            write(evicted.getKey(),evicted.getValue());
        }
        var blocks = new Section();
        Path path = location(key);
        try (var raw = Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS);
                var input = new DataInputStream(new GZIPInputStream(new BufferedInputStream(raw)))) {
            if (input.readInt() != MAGIC) throw new IOException("Unknown world section version");
            int size = input.readUnsignedShort();
            if (size > WorldMemory.SIZE) throw new IOException("Invalid section size");
            // All cells with one material share its immutable value.
            var palette = new Voxel[size];
            int added = 0;
            for (int j=0; j<size; j++) {
                int i = input.readUnsignedShort();
                int code = input.readUnsignedShort();
                if (code > added || i >= WorldMemory.SIZE || blocks.known.get(i))
                    throw new IOException("Invalid cell index");
                if (code == added) palette[added++] = readBlock(input);
                blocks.put(i,palette[code]);
            }
            if (input.read() != -1) throw new IOException("Trailing section data");
        } catch (NoSuchFileException absent) {
            // No such section was observed in this branch.
        }
        var names = new java.util.HashSet<String>();
        for (var block : blocks.blocks) if (block!=null && named(block)) names.add(block.id());
        previousNames.put(key,names);
        sections.put(key,blocks);
        return blocks;
    }

    private void write(Key key, Section section) throws IOException {
        if(!dirty.contains(key)){previousNames.remove(key);return;}
        var blocks=section.snapshot();
        updateIndex(key,blocks);
        if (!dirty.remove(key)) return;
        var temp = Files.createTempFile(directory, "section-", ".tmp");
        try {
            try (var out = new DataOutputStream(new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(temp))))) {
                out.writeInt(MAGIC);
                out.writeShort(blocks.size());
                var palette = new HashMap<Voxel,Integer>();
                for (var entry : blocks.entrySet()) {
                    out.writeShort(entry.getKey());
                    var code = palette.get(entry.getValue());
                    out.writeShort(code == null ? palette.size() : code);
                    if (code == null) {
                        writeBlock(out,entry.getValue());
                        palette.put(entry.getValue(),palette.size());
                    }
                }
            }
            Files.move(temp,location(key),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void writeBlock(DataOutputStream out, Voxel block) throws IOException {
        out.writeUTF(block.id());
        out.writeUTF(block.surface().name());
        out.writeDouble(block.height());
    }

    private static Voxel readBlock(DataInputStream in) throws IOException {
        String id = in.readUTF();
        Scene.Surface surface = Scene.Surface.valueOf(in.readUTF());
        double height = in.readDouble();
        if (!Double.isFinite(height) || id.isBlank()) throw new IOException("Invalid observed block");
        return new Voxel(id,surface,height);
    }

    @Override public void close() {
        try {
            while (worker.isAlive() && !inbox.offer(FINISH,100,TimeUnit.MILLISECONDS)) { /* drain on shutdown */ }
            worker.join();
            check();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted saving observed world",stopped);
        }
    }
}
