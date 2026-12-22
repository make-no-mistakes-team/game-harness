package io.gameharness.player;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Opportunity production is separate from movement, and runs before
 * the current maneuver runs out. The same selection handles an empty
 * opening, an interruption and a change of stock. */
final class Deliberation {
    record Option(String id,String verb,String subject,Cell at,int entity,String reason,double score) {}
    record Landmark(Cell cell,String id,int age) {}
    private final List<Option> ready = new ArrayList<>();
    private final List<String> reasons = new ArrayList<>();
    private final Set<String> ids = new HashSet<>();
    private final WorldMemory memory;
    private Cell direction;
    private boolean seekTimber,seekMinerals;
    boolean seekingMinerals() {return seekMinerals;}
    boolean seekingTimber() {return seekTimber;}
    final SurveyCourse survey=new SurveyCourse();
    final GroundCheck ground=new GroundCheck();
    final CampKit kit=new CampKit();
    final CaveSurvey cave=new CaveSurvey();
    final Outcrops rock=new Outcrops();
    final SearchCues cues;
    final Worksites sites=new Worksites();
    final Intentions intentions=new Intentions();
    final Smelting heat = new Smelting();

    Deliberation(WorldMemory memory) { this.memory=memory;cues=new SearchCues(memory); }
    List<Option> ready() { return List.copyOf(ready); }
    List<String> rejected() { return List.copyOf(reasons); }
    Cell direction() { return direction; }
    static boolean wood(String id) { return Provision.matches("logs",id); }
    static boolean notable(String id) {
        return wood(id) || id.endsWith("_leaves") || id.endsWith("mangrove_roots") || id.endsWith("_ore") || id.endsWith("_portal") || id.endsWith("_frame")
            || id.equals("crafting_table") || id.equals("furnace") || id.equals("obsidian")
            || id.equals("spawner") || id.endsWith("_bricks") || id.equals("lava") || id.equals("chest");
    }
    List<Landmark> landmarks(Scene s) {
        var result = new ArrayList<Landmark>();
        var subjects = new HashSet<String>();
        for (var p : memory.nearest(s.feet(),v->notable(v.id()),144,256)) {
            var v = memory.read(p);
            if (v!=null && subjects.add(v.id())) {
                int seen = memory.lastSeen(p);
                result.add(new Landmark(p,v.id(),seen<0 ? -1 : s.tick()-seen));
            }
        }
        return result;
    }
    void add(String verb,String item,Cell at,int entity,String reason,double score) {
        var id=verb+"-"+item+"-"+(entity>=0?"mob"+entity:at==null?"inventory":at.x()+"_"+at.y()+"_"+at.z());
        if (ids.add(id)) ready.add(new Option(id,verb,item,at,entity,reason,score));
    }
    void evaluate(Scene s, Policy policy,java.util.function.ToDoubleFunction<Cell> danger) {
        sites.begin(s,memory::geometry,danger);
        ready.clear(); reasons.clear(); ids.clear(); direction=null;seekTimber=seekMinerals=false;
        if (s.food()<=16 && policy.permits("eat"))
            for (var item : List.of("cooked_beef","cooked_porkchop","bread","cooked_mutton","baked_potato","apple"))
                if (policy.spare(s,item)>0) {
                    add("eat",item,null,-1,"restore food",s.food()<=8?200:92);
                    break;
                }
        if (heat.activeProduct()!=null) {
            var site=heat.site();
            var present=site==null?null:memory.read(site);
            if(present!=null && memory.lastSeen(site)==s.tick() && !present.id().equals("furnace"))
                heat.invalidate(site);
            else prepare(s,policy,heat.next(s,policy,heat.activeProduct(),heat.activeCount(),site),102,0);
        }
        for (var goal: policy.goals().stream().sorted(Comparator.comparingInt(Policy.Goal::priority).reversed()).toList()) {
            String name=goal.subject();
            double value=goal.priority();
            switch (goal.want()) {
                case STOCK -> stock(s,policy,name,goal.count(),value,0);
                case REACH -> {
                    var p=goal.at();
                    if (p!=null && p.distance(s.feet())>goal.count() && policy.permits("travel")) {
                        if (direction==null) direction=p;
                        add("travel",name,p,-1,"approach observed destination",value);
                    }
                }
                case HUNT -> hunt(s,policy,name,value);
                case SEE, ENTER -> {
                    boolean portal=goal.want()==Policy.Want.ENTER;
                    String target=portal?(name.endsWith("end")?"end_portal":"nether_portal"):name;
                    if (portal && s.dimension().endsWith(name)) break;
                    for (var at:memory.nearest(s.feet(),v->v.id().equals(target),64,2)) {
                        if (direction==null) direction=at;
                        add(portal?"enter":"inspect",target,at,-1,"approach observed "+target,value);
                    }
                }
                case EXPLORE -> {
                    if(!survey.satisfied(name))add("explore",name,null,-1,"seek a new vantage",value);
                }
            }
        }
        // Preserve the return while the hands are free. Walking off in
        // search of ore which is already in the input slot loses the batch.
        if(heat.cooking(s) && policy.permits("smelt") && policy.permits("craft")) {
            var site=heat.site();
            ready.removeIf(o->!o.verb().equals("eat") &&
                (o.at()!=null && o.at().distance(site)>4 || switch(o.verb()) {
                    case "craft","recover","mine","place" -> false;
                    default -> true;
                }));
            direction=site;
            offerNearbyFuel(s,policy,site);
            add("attend",heat.activeProduct(),site,-1,
                "return for the cooking batch",1);
        }
        Cell exit=ground.returnTo(s);
        if(exit!=null && policy.permits("travel") && heat.activeProduct()==null
                && ready.stream().noneMatch(o->o.verb().equals("mine") || o.verb().equals("recover")
                    || o.verb().equals("craft") || o.verb().equals("place") || o.verb().equals("smelt"))) {
            if(sites.stances().contains(exit))
                add("withdraw","surface",exit,-1,"return up the paid steps after quarrying",112);
        }
        Cell table=kit.table();
        if(table!=null && policy.permits("mine") && policy.permits("travel") && heat.activeProduct()==null
                && s.count("crafting_table")==0 && table.center().distance(s.eye())<=4.2
                && ready.stream().noneMatch(o->o.verb().equals("craft") || o.verb().equals("place")
                    || o.verb().equals("smelt") || o.verb().equals("recover")))
            add("pack","crafting_table",table,-1,"bring the table to the next site",141);
        if(kit.pickup()!=null && policy.permits("travel")) {
            var drop=intentions.drops().stream().filter(c->"crafting_table".equals(c.drop())
                && c.position().horizontal(kit.pickup().base())<2.5).findFirst().orElse(null);
            if(drop!=null)add("recover",drop.drop(),drop.position().cell(),drop.id(),"retrieve our workbench",150);
            else add("retrieve","crafting_table",kit.pickup(),-1,"check the released table",140);
        }
        ready.sort(Comparator.comparingDouble(Option::score).reversed().thenComparing(Option::id));
    }

    private void offerNearbyFuel(Scene s,Policy policy,Cell site) {
        if(s.feet().distance(site)<=5 && policy.permits("mine") && s.count("coal")==0 &&
                pick(s,"coal")!=null) {
            for(var p:memory.nearest(s.feet(),v->source("coal",v.id()),4,6)) {
                if(p.distance(site)<=4 && sites.quote(p,false)!=null) {
                    add("mine",memory.read(p).id(),p,-1,"collect fuel beside the running furnace",30);
                    break;
                }
            }
        }
    }

    private void hunt(Scene s,Policy p,String mob,double value) {
        if (!p.permits("attack") || !p.permits("hunt")) { reasons.add("hunting forbidden");return; }
        for(var c:s.contacts()) if (c.kind().equals(mob) && c.drop()==null)
            add("hunt",mob,c.position().cell(),c.id(),"visible quarry",value+8*p.bias("hunt")-s.position().distance(c.position())*.4);
    }

    static boolean source(String need,String id) {
        return switch(need) {
            case "logs","wood" -> wood(id);
            case "stone","cobblestone" -> Set.of("stone","deepslate","cobblestone","cobbled_deepslate","blackstone").contains(id);
            case "flint" -> id.equals("gravel");
            case "raw_iron" -> id.endsWith("iron_ore");
            case "raw_gold" -> id.equals("gold_ore") || id.equals("deepslate_gold_ore");
            case "diamond" -> id.endsWith("diamond_ore");
            case "coal" -> id.endsWith("coal_ore");
            default -> id.equals(need) && (wood(id) || id.endsWith("_ore") ||
                Set.of("dirt","sand","gravel","obsidian","netherrack").contains(id));
        };
    }

    static String pick(Scene s,String id) {
        if (wood(id) || id.equals("crafting_table")) {
            for(String tier:List.of("netherite","diamond","iron","stone","wooden"))
                if(s.count(tier+"_axe")>0)return tier+"_axe";
            return null;
        }
        if (Set.of("gravel","sand","dirt").contains(id))return null;
        for(String tier:List.of("netherite","diamond","iron","stone","wooden")) {
            if(s.count(tier+"_pickaxe")>0)return tier+"_pickaxe";
            if(tier.equals("diamond") && id.equals("obsidian") ||
               tier.equals("iron") && (id.endsWith("diamond_ore") || id.endsWith("gold_ore")) ||
               tier.equals("stone") && id.endsWith("iron_ore"))break;
        }
        return null;
    }

    private void prepare(Scene s,Policy p,Provision.Need request,double value,int depth) {
        switch(request.action()) {
            case "use" -> add("smelt",request.subject(),heat.site(),-1,request.reason(),value+8);
            case "stock" -> stock(s,p,request.subject(),request.count(),value,depth+1);
            case "place" -> place(s,p,request,value);
            default -> reasons.add(request.reason());
        }
    }

    private void place(Scene s,Policy p,Provision.Need need,double value) {
        if(!p.permits("build") || !p.permits("place")) {reasons.add("placement forbidden");return;}
        for(var feet:sites.stances()) {
            if(!feet.equals(s.feet()) && !p.permits("travel"))break;
            var options=CampKit.positions(memory::geometry,feet);
            options.removeIf(spot->ground.obstructs(spot) || !kit.available(spot,s.tick()));
            if(options.isEmpty())continue;
            if(!feet.equals(s.feet()))
                add("workspace",need.subject(),feet,-1,"move to a site with a free exit",value+7);
            else for(var spot:options)add("place",need.subject(),spot.down(),-1,"prepare workspace",value+8);
            return;
        }
        if(p.permits("mine")) {
            for(var spot:CampKit.positions(memory::geometry,s.feet(),true)) {
                if(ground.obstructs(spot))continue;
                add("uncover","snow",spot,-1,"clear the surface for a workbench",value+5);
                return;
            }
        }
        reasons.add("need a clear workspace and exit");
    }
    private void stock(Scene s,Policy p,String item,int count,double value,int depth) {
        if (depth>4 || Provision.stock(s,item)>=count) return;
        for(var drop:intentions.drops()) if(Provision.matches(item,drop.drop()))
            add("recover",drop.drop(),drop.position().cell(),drop.id(),"collect requested stock",value+30-s.position().distance(drop.position()));
        var table = memory.nearest(s.feet(),v->v.id().equals("crafting_table"),12,1);
        if(heat.activeProduct()!=null && Provisioning.units(item,heat.activeProduct())>0) {
            int handles=Provisioning.units(item,"stick");
            if(handles>p.spare(s,"stick") && Provision.stock(s,"planks")>=2)
                stock(s,p,"stick",s.count("stick")+handles-p.spare(s,"stick"),value,depth+1);
            else if(Provision.requiresTable(item) && table.isEmpty() && p.spare(s,"crafting_table")>0)
                place(s,p,new Provision.Need("table","crafting_table",1,"prepare the final craft"),value);
            return;
        }
        if(depth==0 && heat.activeProduct()==null && Provisioning.units(item,"iron_ingot")>0) {
            var furnace=memory.nearest(s.feet(),v->v.id().equals("furnace"),14,1);
            var trip=Provisioning.metal(s,p,item,count,!table.isEmpty(),!furnace.isEmpty());
            if(trip!=null) {
                // Pick up affordable local materials while the opportunity
                // is here. Missing backup stock never blocks a productive
                // mine, craft or already funded batch.
                if(trip.boards()>0 && (Provision.stock(s,"logs")>0 ||
                        !memory.nearest(s.feet(),v->wood(v.id()),8,1).isEmpty())) {
                    stock(s,p,"planks",Provision.stock(s,"planks")+trip.boards(),value+3,depth+1);
                }
                if(trip.stone()>0 && pick(s,"stone")!=null &&
                        !memory.nearest(s.feet(),v->source("stone",v.id()),12,1).isEmpty())
                    stock(s,p,"stone",Provision.stock(s,"stone")+trip.stone(),value+1,depth+1);
                if(trip.ore()>0 && pick(s,"iron_ore")!=null)
                    stock(s,p,"raw_iron",s.count("raw_iron")+trip.ore(),value+8,depth+1);
            }
        }
        var need=Provision.forStock(s,p,item,count,!table.isEmpty());
        String subject=need.subject();
        switch (need.action()) {
            case "craft" -> {
                if (Provision.requiresTable(subject) && table.isEmpty()) {reasons.add("table missing");return;}
                add("craft",subject,Provision.requiresTable(subject)? table.getFirst():null,-1,need.reason(),value+10);
                return;
            }
            case "table" -> { place(s,p,need,value);return; }
            case "smelt" -> {
                if(heat.activeProduct()==null) {
                    var hearth=memory.nearest(s.feet(),v->v.id().equals("furnace"),16,1);
                    var batch=heat.next(s,p,subject,need.count(),hearth.isEmpty()?null:hearth.getFirst());
                    if(batch.action().equals("stock") && batch.subject().equals("coal")
                            && memory.nearest(s.feet(),v->source("coal",v.id()),20,1).isEmpty()) {
                        int fuel=(2*(need.count()-s.count(subject))+2)/3;
                        stock(s,p,"planks",Provision.stock(s,"planks")+fuel,value,depth+1);
                    }
                    prepare(s,p,batch,value,depth);
                }
                return;
            }
            case "stock" -> {}
            default -> {reasons.add(need.action()+" "+subject+" "+need.reason());return;}
        }
        if(!subject.equals(item))for(var drop:intentions.drops())if(Provision.matches(subject,drop.drop()))
            add("recover",drop.drop(),drop.position().cell(),drop.id(),"recover recipe ingredient",value+22-s.position().distance(drop.position()));
        String quarry=switch(subject) {
            case "blaze_rod" -> "blaze";
            case "ender_pearl" -> "enderman";
            case "string" -> "spider";
            case "feather" -> "chicken";
            default -> "";
        };
        if(!quarry.isEmpty()){hunt(s,p,quarry,value);return;}
        if(!p.permits("mine")) {reasons.add("mining forbidden");return;}
        String tool=switch(subject) {
            case "stone","cobblestone","coal" -> "wooden_pickaxe";
            case "raw_iron" -> "stone_pickaxe";
            case "diamond","raw_gold" -> "iron_pickaxe";
            case "obsidian" -> "diamond_pickaxe";
            default -> null;
        };
        if(tool!=null && pick(s,switch(subject) {
            case "raw_iron" -> "iron_ore";case "diamond" -> "diamond_ore";case "raw_gold"->"gold_ore";default ->subject;
        })==null) {stock(s,p,tool,1,value,depth+1);return;}
        var targets=memory.nearest(s.feet(),v->source(subject,v.id()),112,32);
        if(targets.isEmpty()) {
            if(subject.equals("stone") || subject.equals("cobblestone") || subject.equals("raw_iron")
                    || subject.equals("raw_gold") || subject.equals("coal") || subject.equals("diamond"))
                seekMinerals=true;
            reasons.add("no observed "+subject);
            if(subject.equals("logs") || subject.equals("wood"))seekTimber=true;
        }
        Cell lead=null;
        boolean accessible=false;
        for (Cell site:targets) {
            if(site.equals(s.feet().down()) || ground.reserved(site))continue;
            var state=memory.read(site);
            if(state==null)continue;
            var approach=memory.lastSeen(site)<0 ? null : sites.quote(site,p.permits("travel"));
            boolean contact=site.equals(s.hit());
            if(!contact && approach==null) {
                if(lead==null && sites.investigate(site))lead=site;
                continue;
            }
            accessible=true;
            double cost=contact ? 0 : approach.cost();
            // The nearest cut is often over a hollow or a flowing stream.
            // Prefer a drop inside pickup reach on our current terrace.
            var floor=memory.geometry(site.down());
            if(floor!=null && (floor.clear() || floor.surface()==Scene.Surface.WATER))cost+=4;
            if(site.y()<s.feet().y()-1)cost+=4;
            if(!contact && approach.stance().horizontal(site)>2.25)cost+=4;
            if(direction==null)direction=site;
            add("mine",state.id(),site,-1,"obtain "+subject+" for "+item,
                value+8*p.bias("mine")+(contact?5:0)-cost);
        }
        if(lead!=null && direction==null)direction=lead;
        if(lead==null && !accessible && p.permits("travel") && switch(subject) {
                case "raw_iron","raw_gold","coal","diamond","stone","cobblestone" -> true;
                default -> false;
            }) {
            Cell passage=cave.choose(s,memory::geometry,sites.stances(),subject);
            var outcrop=passage==null ? rock.choose(s,memory,subject):null;
            if(passage!=null) {
                direction=passage;
                add("inspect",subject,passage,-1,"follow a supported passage into exposed rock",value-2);
            } else if(outcrop!=null) {
                if(direction==null)direction=outcrop;
                add("inspect",subject,outcrop,-1,"inspect the exposed rock around an opening",value-9);
            }
        }
        if(!accessible && (lead==null || lead.horizontal(s.feet())>28) &&
                (subject.equals("stone") || subject.equals("cobblestone"))) {
            var edge=ground.offer(s,p,memory::geometry);
            if(edge!=null && ids.add("inspect-stone-soil"))ready.add(new Option(
                "inspect-stone-soil","inspect","stone",edge,-1,"sample a shallow bank for rock",value-3));
        }
        if(!accessible && p.permits("travel") && (lead==null || s.feet().horizontal(lead)>8)) {
            Cell clue=cues.woodland(s,subject);
            if(clue!=null) {
                if(direction==null || direction.horizontal(s.feet())>clue.horizontal(s.feet()))direction=clue;
                add("inspect",subject,clue,-1,"check beneath observed foliage",
                    value-3-Math.min(11,clue.distance(s.feet())*.10));
            }
        }
        // A group of sightings without any usable stance is one search
        // problem. Do not offer those blocks as actionable mining jobs.
        if(lead!=null && p.permits("travel")) {
            var id="approach-"+subject;
            if(ids.add(id))ready.add(new Option(id,"approach",subject,lead,-1,
                "find access to "+subject,value-30));
        }
    }
}
