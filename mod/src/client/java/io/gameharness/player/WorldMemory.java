package io.gameharness.player;

import io.gameharness.player.Scene.Voxel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.function.Predicate;

/**
 * Owned by the player thread. A cold read returns unknown immediately,
 * scheduling a page-in. Loaded observations become visible at update
 * boundaries. The supplied directory belongs to one adventure branch.
 */
public final class WorldMemory implements AutoCloseable {
    static final int SIZE = 4096;
    record Key(String dimension, int x, int y, int z) {
        static Key of(String dimension, Cell p) {
            return new Key(dimension, p.x() >> 4, p.y() >> 4, p.z() >> 4);
        }
        Cell position(int i) {
            return new Cell((x << 4) + (i & 15), (y << 4) + (i >> 8), (z << 4) + ((i >> 4) & 15));
        }
    }

    static int index(Cell p) { return (p.y() & 15) << 8 | (p.z() & 15) << 4 | (p.x() & 15); }

    static boolean contact(Voxel block) {
        return block.id().equals("contact_support") || block.id().equals("contact_air");
    }

    static Voxel reconcile(Voxel old, Voxel incoming) {
        if (old != null && contact(incoming) && ((incoming.clear() && old.clear())
                || incoming.support() && old.support() && Math.abs(old.height() - incoming.height()) < .001))
            return old;
        return incoming;
    }

    private static final class Page {
        final Voxel[] blocks = new Voxel[SIZE];
        final BitSet known = new BitSet(SIZE);
        final BitSet observed=new BitSet();
        final BitSet contradicted = new BitSet();
        final int[] ticks = new int[SIZE];
        final long token;
        boolean loaded, requested;
        Page(long token) { this.token = token; }
    }

    private record Scope(String dimension, int life, int visit) {}
    private record Sighting(int tick, Scene.Contact contact) {}
    private final LinkedHashMap<String,Sighting> sightings = new LinkedHashMap<>();
    private record Match(Cell at, double distance) {}
    private static final Comparator<Match> CLOSEST = Comparator.comparingDouble(Match::distance)
        .thenComparingInt(m -> m.at.x()).thenComparingInt(m -> m.at.y()).thenComparingInt(m -> m.at.z());
    private final Map<Key,Page> pages = new LinkedHashMap<>(128, .75f, true);
    private final int capacity;
    private final WorldArchive archive;
    private record Lookup(WorldArchive.Query query, int tick, Cell at, boolean pending) {}
    private final LinkedHashMap<String,Lookup> recalled = new LinkedHashMap<>(16,.75f,true);
    private int tick;
    private Scope scope;
    private long serial, revision;
    private int discovered;
    private boolean closed;

    public WorldMemory() { this(null); }
    public WorldMemory(Path privateDirectory) { this(privateDirectory, 1024); }

    WorldMemory(Path directory, int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Invalid section capacity");
        this.capacity = capacity;
        archive = directory == null ? null : new WorldArchive(directory);
    }

    /** Revisions describe changes to the available map, never camera motion or a fresh timestamp. */
    public long revision() { return revision; }

    /** First visual discoveries in hot memory on this tick. Archive loads are excluded. */
    public int newCells() { return discovered; }

    public void update(Scene scene) {
        if (closed) throw new IllegalStateException("World memory closed");
        var next = new Scope(Objects.requireNonNull(scene.dimension()), scene.life(), scene.visit());
        if (!next.equals(scope)) {
            // Remember terrain across a respawn, never trigger a skill
            // that requires a live sighting on another life or visit.
            pages.values().forEach(p -> { java.util.Arrays.fill(p.ticks,0);p.observed.clear(); });
            recalled.clear();
            sightings.clear();
            scope = next;
            revision++;
        }
        tick = scene.tick();
        discovered = 0;
        for (var contact : scene.contacts()) {
            var last = sightings.get(contact.kind());
            if (last == null || last.tick != tick
                    || last.contact.position().distance(scene.position()) > contact.position().distance(scene.position())) {
                sightings.putLast(contact.kind(),new Sighting(tick,contact));
                if (sightings.size() > 512) sightings.pollFirstEntry();
            }
        }
        if (archive != null) {
            archive.check();
            for (int n=0; n<8; n++) {
                var match = archive.result();
                if (match == null) break;
                var query = match.query();
                var lookup = recalled.get(query.id());
                if (lookup != null && lookup.query == query) {
                    recalled.put(query.id(),new Lookup(query,tick,match.at(),false));
                    if (match.at() != null) page(Key.of(scope.dimension(),match.at()));
                }
            }
            for (int n = 0; n < 8; n++) {
                var ready = archive.poll();
                if (ready == null) break;
                Page p = pages.get(ready.key());
                if (p == null || p.token != ready.token()) continue;
                p.loaded = true;
                for (var entry : ready.blocks().entrySet()) {
                    int i = entry.getKey();
                    Voxel current = p.blocks[i], old = entry.getValue();
                    if (current == null || !p.contradicted.get(i) && contact(current)
                            && reconcile(old,current) == old && !contact(old)) {
                        p.blocks[i] = old;
                        p.known.set(i);
                        revision++;
                    }
                }
            }
        }
        for (var seen : scene.observations()) {
            var p = page(Key.of(scope.dimension(), seen.cell()));
            int i = index(seen.cell());
            p.observed.set(i);
            var old = p.blocks[i];
            var block = reconcile(old,seen.block());
            boolean named = !contact(seen.block());
            if (!block.equals(old)) {
                if (old != null && !p.loaded) p.contradicted.set(i);
                if (named && (old == null || contact(old))) discovered++;
                p.known.set(i);
                p.blocks[i] = block;
                p.ticks[i] = 0;
                revision++;
            }
            if (named) p.ticks[i] = scene.tick() + 1;
        }
        if (archive != null) {
            archive.record(scene);
            if (capacity >= 64) prefetch(scene.feet());
        }
    }

    /** Warm the player's surroundings without requiring an exploratory
     * route query to touch each cell first. Missing pages remain unknown. */
    public void prefetch(Cell center) {
        if (archive == null || scope == null || closed) return;
        var k = Key.of(scope.dimension(),center);
        page(k);
        if (capacity < 64) return;
        for (int dy=-1; dy<=1; dy++) for (int dx=-1; dx<=1; dx++) for (int dz=-1; dz<=1; dz++)
            page(new Key(k.dimension(), k.x + dx, k.y + dy, k.z + dz));
    }

    private Page page(Key key) {
        if (closed) throw new IllegalStateException("World memory closed");
        Page page = pages.get(key);
        if (page == null) {
            if (pages.size() == capacity) {
                var eldest = pages.entrySet().iterator();
                var removed = eldest.next().getValue();
                eldest.remove();
                if (!removed.known.isEmpty()) revision++;
            }
            page = new Page(++serial);
            pages.put(key,page);
        }
        if (archive != null && !page.loaded && !page.requested)
            page.requested = archive.request(key, page.token);
        return page;
    }

    /** A search cue, never a current target or permission to attack.
     * Resolve ties on the most recent tick by distance when observed. */
    public Optional<Scene.Contact> recent(String kind, int since) {
        var seen = sightings.get(kind);
        return seen == null || seen.tick < since ? Optional.empty() : Optional.of(seen.contact);
    }

    public int contactTick(String kind) {
        var seen = sightings.get(kind);
        return seen == null ? -1 : seen.tick;
    }

    /** Archived cells are leads, never current collision evidence. Body
     * contacts can establish support without naming a historical resource. */
    Voxel geometry(Cell p) {
        if(scope==null)return null;
        var section=page(Key.of(scope.dimension(),p));
        int i=index(p);
        if(!section.observed.get(i))return null;
        var block=section.blocks[i];
        if(block==null || section.ticks[i]!=0 || contact(block))return block;
        return new Voxel(block.clear()?"contact_air":"contact_support",block.surface(),block.height());
    }

    public Voxel read(Cell p) {
        if (scope == null) return null;
        return page(Key.of(scope.dimension(),p)).blocks[index(p)];
    }

    public int lastSeen(Cell p) {
        if (scope == null) return -1;
        return page(Key.of(scope.dimension(),p)).ticks[index(p)] - 1;
    }

    /** True when a missing observation might still be on disk. */
    public boolean loading(Cell p) {
        return archive != null && scope != null && !page(Key.of(scope.dimension(),p)).loaded;
    }

    private interface Visitor { void accept(Cell p, Voxel block, double distance); }
    private void scan(Cell center, int radius, Visitor visitor) {
        if (scope == null || radius < 0) return;
        double maxSq = (double)radius * radius;
        // A predicate may check the adjacent stance with read(), which
        // changes LRU order. Traverse a stable list of section handles.
        for (var entry : List.copyOf(pages.entrySet())) {
            var key = entry.getKey();
            if (!key.dimension().equals(scope.dimension())
                    || outside(center.x(), key.x, radius) || outside(center.y(), key.y, radius)
                    || outside(center.z(), key.z, radius)) continue;
            var page = entry.getValue();
            for (int i = page.known.nextSetBit(0); i >= 0; i = page.known.nextSetBit(i+1)) {
                var p = key.position(i);
                double x = (double)p.x() - center.x(), y = (double)p.y() - center.y(), z = (double)p.z() - center.z();
                double sq = x*x + y*y + z*z;
                if (sq <= maxSq) visitor.accept(p, page.blocks[i], sq);
            }
        }
    }

    private static boolean outside(int center, int section, int radius) {
        long offset = (long)center - (section << 4);
        return offset < -radius || offset > radius + 15L;
    }

    public Collection<Cell> nearby(Cell center, int radius) {
        var cells = new ArrayList<Cell>();
        scan(center,radius,(p,b,d) -> cells.add(p));
        return cells;
    }

    public List<Cell> nearest(Cell from, Predicate<Voxel> filter, int radius, int limit) {
        if (limit <= 0) return List.of();
        var result = new PriorityQueue<>(CLOSEST.reversed());
        scan(from,radius,(p,b,d) -> {
            if (contact(b) || !filter.test(b)) return;
            var match = new Match(p,d);
            if (result.size() == limit) {
                if (CLOSEST.compare(match,result.element()) >= 0) return;
                result.remove();
            }
            result.add(match);
        });
        return result.stream().sorted(CLOSEST).map(Match::at).toList();
    }

    /** Exact registry path, e.g. iron_ore. The asynchronous index returns
     * only a remembered lead. Wait for update() to revalidate the cold page.
     * Empty can mean pending or unavailable. Never block local decisions.
     * Consult nearest() first for recently discovered nearby material. */
    public Optional<Cell> distant(Cell from, String id) {
        if (scope == null || id == null || id.length() > 120 || !id.matches("[a-z0-9_.-]+")) return Optional.empty();
        if (archive == null) return nearest(from,b -> b.id().equals(id),Integer.MAX_VALUE,1).stream().findFirst();
        var known = recalled.get(id);
        if (known != null) {
            if (known.pending) return Optional.empty();
            if (tick - known.tick < 100 && known.query.from().distance(from) <= 16) {
                if (known.at == null) return Optional.empty();
                Voxel block = read(known.at);
                if (block != null && id.equals(block.id()) && !contact(block)) return Optional.of(known.at);
                if (loading(known.at)) return Optional.empty();
            }
        }
        var query = new WorldArchive.Query(scope.dimension(),from,id);
        if (archive.search(query)) {
            recalled.put(id,new Lookup(query,tick,null,true));
            if (recalled.size() > 32) recalled.pollFirstEntry();
        }
        return Optional.empty();
    }

    @Override public void close() {
        if (!closed) {
            closed = true;
            if (archive != null) archive.close();
        }
    }
}
