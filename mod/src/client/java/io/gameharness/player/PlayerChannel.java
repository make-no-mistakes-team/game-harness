package io.gameharness.player;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Transport and persistence stay off the event thread. Only the
 * replaceable host projection is coalesced. Trace evidence has no cap. */
final class PlayerChannel implements AutoCloseable {
    private static final Gson JSON=new Gson();
    record Endpoint(int port,String key,Set<String> limits) {}
    record Request(Policy policy,boolean complete,String id,double confidence,int revision,int life,int visit,
                   int tick,String dimension) {
        boolean matches(Scene s) {
            return s.life()==life && s.visit()==visit && s.tick()>=tick &&
                (tick==0 && visit==1 && life==1 || s.dimension().equals(dimension));
        }
    }
    private final Path dir,stop;
    private final String runGoal;
    private final Socket socket=new Socket();
    private final ArrayBlockingQueue<RunnableIO> work=new ArrayBlockingQueue<>(256);
    private final AtomicReference<Request> change=new AtomicReference<>(),suggestion=new AtomicReference<>();
    private final Thread writer,reader;
    private volatile boolean closed,failed,stopRequested;
    private long started;
    private int lastRevision=-1;
    private final Map<Cell,String> local=new LinkedHashMap<>();
    private int localVisit=-1;
    final Set<String> limits;
    interface RunnableIO { void run(BufferedWriter trace,BufferedWriter out) throws IOException; }

    PlayerChannel(Path root,String goal) throws IOException {
        dir=root.resolve("player");runGoal=goal;stop=root.resolve("runner-stop-"+root.getFileName());
        var endpoint=JSON.fromJson(Files.readString(dir.resolve("endpoint.json")),Endpoint.class);
        limits=Set.copyOf(endpoint.limits());
        socket.connect(new InetSocketAddress("127.0.0.1",endpoint.port()),5000);
        socket.setTcpNoDelay(true);
        var out=new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(),StandardCharsets.UTF_8));
        out.write(endpoint.key());out.newLine();out.flush();
        writer=Thread.ofPlatform().daemon().name("player-evidence").start(()->write(out));
        reader=Thread.ofPlatform().daemon().name("player-revisions").start(this::receive);
    }
    private void receive() {
        try(var in=new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.UTF_8))) {
            for(String line;!closed && (line=in.readLine())!=null;) {
                if(line.length()>65536)throw new IOException();
                var msg=JSON.fromJson(line,Request.class);
                if(msg.policy()!=null)change.set(msg);else suggestion.set(msg);
            }
        } catch(Exception error) { if(!closed)failed=true; }
        if(!closed)failed=true;
    }
    boolean stopping() { return stopRequested||failed; }
    boolean failed() {return failed;}
    Request policy() {return change.getAndSet(null);}
    Request advice() {return suggestion.getAndSet(null);}
    long ms() {return started==0?0:(System.nanoTime()-started)/1_000_000L;}

    private void write(BufferedWriter out) {
        try(var trace=Files.newBufferedWriter(dir.resolve("ticks.jsonl"),StandardOpenOption.CREATE_NEW)) {
            while(!closed || !work.isEmpty()) {
                var job=work.poll(30,TimeUnit.MILLISECONDS);
                if(job!=null)job.run(trace,out);
                if(Files.exists(stop,LinkOption.NOFOLLOW_LINKS))stopRequested=true;
            }
            trace.write(JSON.toJson(Map.of("end",true,"ms",ms())));trace.newLine();
        } catch(Exception error) {failed=true;System.err.println("Player evidence writer failed: "+error.getClass().getSimpleName());}
    }
    private void offer(RunnableIO task) {
        if(!work.offer(task))failed=true;
    }
    void progress(int tick,int life,String phase,boolean alive,String dimension,Scene s,
                  String status,boolean won,boolean reported,boolean edge) {
        long elapsed=ms();
        offer((trace,out)->{
            var row=new JsonObject();
            row.addProperty("goal",runGoal);row.addProperty("tick",tick);row.addProperty("life",life);
            row.addProperty("wall_ms",elapsed);row.addProperty("alive",alive);row.addProperty("dimension",dimension);
            row.addProperty("life_phase",phase);row.addProperty("deaths",life-(alive?1:0));row.addProperty("respawns",life-1);
            row.addProperty("status",status);row.addProperty("won",alive&&won);
            row.addProperty("custom_complete",alive&&reported);
            if(s!=null) {
                row.addProperty("visit",s.visit());
                row.addProperty("x",s.position().x());row.addProperty("y",s.position().y());row.addProperty("z",s.position().z());
                row.addProperty("health",s.health());
                var items=new JsonObject();
                s.inventory().forEach((item,n)->items.addProperty("minecraft:"+item,n));
                row.add("inventory",items);
            }
            var json=JSON.toJson(row)+"\n";
            if(edge)Files.writeString(dir.getParent().resolve("lives.jsonl"),json,StandardOpenOption.CREATE,StandardOpenOption.APPEND);
            var tmp=dir.resolve("progress.new");
            Files.writeString(tmp,json);
            Files.move(tmp,dir.getParent().resolve("progress.json"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        });
    }

    boolean shouldProject(Scene scene,Executive executive,Executive.Decision action,boolean terminal) {
        return terminal || scene.tick()==1 || scene.tick()%5==0 || executive.revision()!=lastRevision
            || !action.effect().isEmpty() && scene.tick()%2==0;
    }
    void publish(Scene s,Executive exec,Executive.Decision action,Motion.Applied input,
                 List<Motion.Sample> frames,String auxiliary,boolean project) {
        if(started==0)started=System.nanoTime();
        long elapsed=ms();
        int revision=exec.revision();
        var motion=exec.movement();
        int stalled=exec.stalled(s.tick());
        var survey=exec.survey();
        lastRevision=revision;
        var goals=exec.policy().goals();
        var goal=goals.isEmpty()?runGoal:goals.getFirst().subject();
        var landmarks=project?exec.landmarks(s):List.of();
        offer((trace,out)->{
            var row=new JsonObject();
            row.addProperty("tick",s.tick());row.addProperty("life",s.life());row.addProperty("visit",s.visit());
            row.addProperty("dimension",s.dimension());row.addProperty("revision",revision);
            row.addProperty("ms",elapsed);row.addProperty("x",s.position().x());row.addProperty("y",s.position().y());
            row.addProperty("z",s.position().z());row.addProperty("yaw",s.yaw());row.addProperty("pitch",s.pitch());
            row.addProperty("health",s.health());row.addProperty("food",s.food());row.addProperty("goal",goal);
            row.add("survey",JSON.toJsonTree(survey));
            row.add("motion",JSON.toJsonTree(motion));row.addProperty("stalledTicks",stalled);
            row.addProperty("method",action.method());row.addProperty("reason",auxiliary.isEmpty()?action.reason():auxiliary);
            row.addProperty("effect",action.effect());row.addProperty("hold",action.hold());
            row.add("rejected",JSON.toJsonTree(action.rejected()));row.add("choices",JSON.toJsonTree(action.choices()));
            row.add("target",JSON.toJsonTree(action.target()));row.add("inputs",JSON.toJsonTree(input));
            if(project) {
                var state=row.deepCopy();
                state.add("landmarks",JSON.toJsonTree(landmarks));state.add("inventory",JSON.toJsonTree(s.inventory()));
                state.add("contacts",JSON.toJsonTree(s.contacts()));
                out.write(JSON.toJson(state));out.newLine();out.flush();
            }
            // Local review only. Never expand strategy context with a
            // render stream or let the request cadence sample the turn.
            if(!frames.isEmpty())row.add("viewFrames",JSON.toJsonTree(frames));
            row.add("intent",JSON.toJsonTree(action.frame()));
            row.add("contacts",JSON.toJsonTree(s.contacts()));
            if(s.hit()!=null)row.add("crosshair",JSON.toJsonTree(s.hit()));
            row.addProperty("grounded",s.grounded());row.addProperty("collision",s.collision());
            if(localVisit!=s.visit()){local.clear();localVisit=s.visit();}
            var seen=new com.google.gson.JsonArray();
            for(var fact:s.observations()) {
                String id=fact.block().id();
                if(id.startsWith("contact_")||id.equals(local.put(fact.cell(),id)))continue;
                var entry=JSON.toJsonTree(fact.cell()).getAsJsonObject();entry.addProperty("id",id);seen.add(entry);
            }
            while(local.size()>65536)local.remove(local.keySet().iterator().next());
            row.add("seen",seen);
            trace.write(JSON.toJson(row));trace.newLine();
            if(s.tick()%5==0)trace.flush();
        });
    }
    public void close() {
        closed=true;
        try {writer.join(1200);socket.close();reader.join(100);}catch(IOException e){failed=true;}
        catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
}
