package io.gameharness.player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An object can leave the view as we close the last few steps. A last
 * sighting can still justify an approach. It never authorizes an attack,
 * confirms a gain, or permits passing through changed terrain.
 */
final class Intentions {
    private record Lead(Scene.Contact object,int tick,int stock) {}
    private final Map<Integer,Lead> goods=new LinkedHashMap<>();
    private final Map<Integer,Integer> absent=new HashMap<>();
    private final LinkedHashMap<String,Trial> trials=new LinkedHashMap<>();
    private static final class Trial {
        int age, rejectedUntil, atSite, attempts;
        double best=Double.POSITIVE_INFINITY;
    }

    void reset() {goods.clear();absent.clear();trials.clear();}

    void observe(Scene s) {
        if(s.menu())return;
        absent.values().removeIf(until->until<=s.tick());
        goods.entrySet().removeIf(entry->{
            var lead=entry.getValue();
            if(s.tick()-lead.tick()>70)return true;
            String name=lead.object().drop();
            if(s.count(name)<=lead.stock())return false;
            // Keep a different visible stack available. Do not chase an
            // old projection of the one that has just entered the pack.
            if(s.position().horizontal(lead.object().position())<2.2)
                absent.put(entry.getKey(),s.tick()+18);
            trials.remove(id(lead.object()));
            return true;
        });
        for(var c:s.contacts()) if(c.drop()!=null && !absent.containsKey(c.id())) {
            goods.put(c.id(),new Lead(c,s.tick(),s.count(c.drop())));
            if(goods.size()>128)goods.remove(goods.keySet().iterator().next());
        }
    }

    private static String id(Scene.Contact c) { return "recover-"+c.drop()+"-mob"+c.id(); }
    int age(int id,int now) {
        var lead=goods.get(id);
        return lead==null ? Integer.MAX_VALUE : now-lead.tick();
    }
    Scene.Contact drop(int id) {var l=goods.get(id);return l==null?null:l.object();}
    List<Scene.Contact> drops() {
        var result=new ArrayList<Scene.Contact>();
        goods.values().forEach(l->result.add(l.object()));return result;
    }

    boolean available(String id,int tick) {
        Trial t=trials.get(id);
        return t==null || tick>=t.rejectedUntil;
    }

    // Remember best physical approach across reselection. Alternating
    // between attractive targets must not reset either failure clock.
    boolean advance(String id,int tick,double distance) {
        var t=trials.computeIfAbsent(id,k->new Trial());
        if(trials.size()>256)trials.remove(trials.keySet().iterator().next());
        if(distance<t.best-.13) { t.best=distance;t.age=0; }
        if(distance<.85)t.atSite++;
        if(++t.age<=36 && t.atSite<=14)return true;
        t.rejectedUntil=tick+Math.min(600,100*(++t.attempts));t.atSite=t.age=0;t.best=Double.POSITIVE_INFINITY;
        return false;
    }
}
