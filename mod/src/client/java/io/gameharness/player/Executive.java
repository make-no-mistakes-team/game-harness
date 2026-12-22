package io.gameharness.player;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static io.gameharness.player.Frame.Action.*;
import static io.gameharness.player.Frame.Mode.*;

/**
 * The one owner of playable intentions. Only measured changes can refresh
 * the progress clock. The next frame is never contingent on a model call.
 */
public final class Executive implements AutoCloseable {
    public record Decision(Frame frame,String method,String reason,String effect,String hold,
                           String recipe,Cell target,List<Deliberation.Option> choices,List<String> rejected) {}
    private record Failure(int until,String cause) {}
    private final WorldMemory memory;
    private final Deliberation planner;
    private final RouteSearch search;
    private final Barter barter=new Barter();
    private final HeatGuard heatGuard=new HeatGuard();
    private final Tactics defense = new Tactics();
    private final Map<Cell,Integer> avoid = new HashMap<>();
    private final LinkedHashMap<Cell,Integer> viewed = new LinkedHashMap<>();
    private final Map<String,Failure> failures = new HashMap<>();
    private final Set<String> constraints;
    private Policy policy;
    private Scene previous;
    private Map<String,Integer> outsideMenu;
    private Decision last;
    private final ArrayList<String> rejected = new ArrayList<>();
    private List<Deliberation.Option> candidates=List.of();
    private String current="", advice="";
    private int adviseUntil, committedAt, evaluated=-100, lastProgress;
    private String effect="";
    private Cell expected, focus;
    private double bestDistance;
    private int stepStart, nextScan, contactStart;
    private Cell contacting;
    private final Progress movement=new Progress();
    Progress.Result movement() {return movement.result();}
    private int divertUntil;
    private Cell pressedAt;
    private double pressedHeight;
    private int pressedSince;
    // Collision against climbable terrain can suspend the body just
    // above the floor indefinitely. Compare actual height, not keys.
    private boolean suspended(Scene s) {
        if(s.grounded() || !s.collision() || s.wet()) {pressedAt=null;return false;}
        if(!s.feet().equals(pressedAt) || Math.abs(s.position().y()-pressedHeight)>.045) {
            pressedAt=s.feet();pressedHeight=s.position().y();pressedSince=s.tick();
        }
        return s.tick()-pressedSince>=8;
    }
    private Cell lead, embark;
    private int sailingAt;
    private final SurfaceCrossing crossing=new SurfaceCrossing();
    private final Descent descent=new Descent();
    private Descent.Lip lip;
    private int lipAt;
    private final Approaches approaches=new Approaches();
    private boolean relocating;
    SurveyCourse.Status survey() {return planner.survey.status();}
    private Point look;
    private final HashSet<Cell> walked = new HashSet<>();
    private Navigation.Route leg;
    private int legIndex;
    private Cell destination;
    private String blocked="";
    private int visit,life;
    private String dimension;
    private int revision;

    public Executive(WorldMemory memory,String label,Set<String> limits) {
        this.memory=memory;
        constraints=Set.copyOf(limits);
        planner=new Deliberation(memory);
        search=new RouteSearch();
        policy=initial(label);
    }

    private Policy initial(String label) {
        var want = switch(label) {
            case "wooden_pickaxe","stone_pickaxe","iron_pickaxe","diamond","diamond_pickaxe" -> Policy.Want.STOCK;
            default -> Policy.Want.EXPLORE;
        };
        return new Policy(0,List.of(new Policy.Goal(want,label,1,null,60)),constraints,Map.of(),Map.of());
    }

    Cell question() {
        if(crossing.active())return crossing.question();
        if(last==null || last.frame().action()!=NONE || last.frame().gaze()==null)return null;
        return switch(last.frame().mode()) {
            case TRAVEL -> focus!=null ? focus : last.frame().gaze().cell();
            case INSPECT -> last.frame().gaze().cell();
            default -> null;
        };
    }

    public String currentSubject() {
        for(var c:candidates)if(c.id().equals(current))return c.subject();
        return null;
    }
    Smelting heat() { return planner.heat; }
    public Policy policy() {return policy;}
    public int revision() {return revision;}
    public int stalled(int tick) {return Math.max(0,tick-lastProgress);}
    public List<Deliberation.Landmark> landmarks(Scene s) {return planner.landmarks(s);}
    public boolean accept(Policy proposal) {
        if (proposal==null || proposal.revision()<=revision || proposal.goals().isEmpty() || proposal.goals().size()>8)
            return false;
        for(var g:proposal.goals()) if(g==null || g.want()==null || g.count()<1 || g.count()>4096
            || g.priority()<1 || g.priority()>100 || g.subject()==null || !g.subject().matches("[a-z][a-z0-9_]{0,63}")
            || (g.want()==Policy.Want.REACH)!=(g.at()!=null)
            || g.at()!=null && memory.lastSeen(g.at())<0) return false;
        if(proposal.reserve().values().stream().anyMatch(n->n<0||n>4096)
            || proposal.preference().values().stream().anyMatch(n->!Double.isFinite(n)||Math.abs(n)>1))return false;
        var banned=new HashSet<>(constraints);
        banned.addAll(proposal.forbidden());
        var next=new Policy(proposal.revision(),proposal.goals(),banned,proposal.reserve(),proposal.preference());
        if (!policy.goals().equals(next.goals()) || !policy.forbidden().equals(next.forbidden())
                || !policy.reserve().equals(next.reserve())) {
            // Recompute candidates on any revision. A still-useful
            // physical method does not lose ownership to a new label.
            evaluated=-100;
            if (!policy.forbidden().equals(next.forbidden()) || !policy.reserve().equals(next.reserve())) {
                current="";clearRoute();
            }
        }
        revision=proposal.revision();policy=next;
        advice="";
        return true;
    }

    public void recommend(String id,double confidence,int basis) {
        if (previous==null || basis>previous.tick() || previous.tick()-basis>24 || !Double.isFinite(confidence)
            || confidence<.5 || confidence>1 || candidates.stream().noneMatch(o->o.id().equals(id))) return;
        advice=id;
        adviseUntil=basis+24;
    }

    private void clearRoute() {
        leg=null;legIndex=0;expected=destination=focus=null;look=null;nextScan=0;relocating=false;contacting=null;lead=embark=null;lip=null;
    }

    private void resetScope(Scene s) {
        boolean changing=dimension!=null;
        pressedAt=null;approaches.clear();planner.cues.reset();planner.ground.reset();descent.reset();divertUntil=0;
        avoid.clear();viewed.clear();failures.clear();walked.clear();defense.reset();
        barter.reset();planner.heat.reset();planner.intentions.reset();
        current=advice="";clearRoute();last=null;previous=null;outsideMenu=null;evaluated=-100;
        heatGuard.reset();planner.kit.reset();planner.cave.reset();planner.rock.reset();
        planner.survey.reset();crossing.reset();
        life=s.life();visit=s.visit();dimension=s.dimension();lastProgress=s.tick();
        if (revision>0 && changing) {
            var durable=policy.goals().stream().filter(g->g.at()==null).toList();
            policy=new Policy(revision,durable,policy.forbidden(),policy.reserve(),policy.preference());
        }
    }

    private void settle(Scene s) {
        effect="";
        // A cursor or grid may hold paid ingredients. Compare complete
        // snapshots only. Closing a cancelled transfer yields no gain.
        if(!s.menu()) {
            if(outsideMenu!=null)for(var e:s.inventory().entrySet()) {
                if(e.getValue()>outsideMenu.getOrDefault(e.getKey(),0)) {
                    effect="gained "+e.getKey();break;
                }
            }
            outsideMenu=s.inventory();
        }
        if(previous==null || last==null)return;
        if(s.food()>previous.food())effect="ate";
        if(last.frame().action()==MINE && last.frame().block()!=null) {
            var v=memory.read(last.frame().block());
            if(v!=null && v.clear() && memory.lastSeen(last.frame().block())>=s.tick()-1) {
                effect="removed observed block";
                approaches.changed(last.frame().block());
            }
        }
        if(expected!=null && last.frame().move()!=null) {
            double remaining=s.position().horizontal(expected.base());
            if(remaining+.065<bestDistance) {
                bestDistance=remaining;stepStart=s.tick();
                if (effect.isEmpty() && !walked.contains(expected)) effect="advanced toward tread";
            }
        }
        if(s.grounded() && walked.add(s.feet()) && last.frame().move()!=null && effect.isEmpty())
            effect="reached fresh footing";
        if(focus!=null && memory.lastSeen(focus)==s.tick()) {
            if(effect.isEmpty())effect="observed passage";
            viewed.put(focus,s.tick());focus=null;look=null;nextScan=0;
        }
        if(!effect.isEmpty())lastProgress=s.tick();
    }

    private double danger(Scene s,Cell at) {
        if(avoid.containsKey(at) || heatGuard.unsafe(at))return Double.POSITIVE_INFINITY;
        double price=defense.exposure(s,at)+heatGuard.penalty(at);
        for(var c:s.contacts())if(c.hostile()) {
            double gap=c.position().distance(at.center());
            price+=Math.max(0,(c.attacking()?12:6)-gap)*.55;
        }
        return price;
    }

    void feedback(Frame request,Motion.Applied actual,int tick) {
        planner.kit.feedback(request,actual,tick);
    }

    public Decision tick(Scene s) {
        if(life!=s.life() || visit!=s.visit() || !s.dimension().equals(dimension))resetScope(s);
        memory.update(s);heatGuard.update(s);
        planner.intentions.observe(s);
        planner.survey.observe(s,policy);
        planner.ground.observe(s);
        planner.kit.observe(s,last==null?null:last.frame(),memory);
        planner.rock.observe(s);
        planner.cave.observe(s);
        approaches.moved(s.feet());
        search.observe(s);
        settle(s);
        var outcome=movement.observe(s,last==null ? null : last.frame(),effect);
        boolean stockChanged=previous==null || previous.menu() || !previous.inventory().equals(s.inventory());
        previous=s;
        rejected.clear();
        if(s.menu())return decision(Frame.release(),"menu","cursor owned by interface",null,"",null);
        var escape=heatGuard.escape(s,memory::geometry);
        if(escape!=null) {
            clearRoute();evaluated=-100;
            return decision(escape,"escape","withdraw from observed heat",null,"",null);
        }
        var urgent=defense.protect(s,policy,memory::geometry);
        if(urgent!=null) {
            clearRoute(); evaluated=-100;
            if(defense.lastEffectTick()==s.tick()) {effect="safety improved";lastProgress=s.tick();}
            return decision(urgent,"defend",defense.reason(),null,
                urgent.action()==BLOCK && s.contacts().stream().anyMatch(Scene.Contact::attacking)?"incoming attack":"",null);
        }
        Frame exchange=barter.consider(s,policy);
        if(exchange!=null)return decision(exchange,"trade",barter.reason(),null,"",null);
        if(crossing.active()) {
            var next=crossing.tick(s,memory::geometry,policy.permits("travel"));
            if(next!=null)return swimming(s,next);
            clearRoute();evaluated=-100;
        }
        if(s.wet())return decision(new Frame(null,false,true,false,null,DEFEND,NONE,null,null,-1),
            "surface","regain breathable footing",null,"",null);
        // The centre can cross the edge before the grounded flag
        // changes. Never evaluate an interaction from that transient air
        // cell, including the tick an item enters the inventory.
        boolean overLip=expected!=null && expected.y()<s.position().y()-.25
            && expected.horizontal(s.feet())==0 && !Navigation.safe(memory::geometry,s.feet());
        if(suspended(s)) {
            if(expected!=null && !expected.equals(s.feet()))avoid.put(expected,s.tick()+90);
            clearRoute();current="";evaluated=-100;
            return decision(Frame.release(),"land","release sustained climbing contact",null,"",null);
        }
        if(!s.grounded() || overLip) {
            evaluated=-100;
            if(expected!=null && last!=null && last.frame().move()!=null && policy.permits("travel")
                    && !heatGuard.unsafe(expected) && Navigation.safe(memory::geometry,expected)) {
                var f=last.frame();
                return decision(new Frame(f.move(),false,false,false,f.gaze(),f.mode(),NONE,null,null,-1),
                    "land","finish verified step",expected,"",null);
            }
            return decision(Frame.release(),"land","await supported contact before replanning",null,"",null);
        }
        if(last!=null && last.method().equals("land"))evaluated=-100;
        if(outcome.revise() && s.tick()>=divertUntil && last!=null && last.frame().move()!=null) {
            for(var item:candidates)if(item.id().equals(current) && item.verb().equals("inspect")) {
                if(planner.cave.active(item.at(),item.subject()))planner.cave.retire(item.at(),s.tick());
                if(planner.rock.active(item.at(),item.subject()))planner.rock.retire(item.at(),s.tick());
            }
            // Abort the failed physical course before dispatch, including
            // when the policy and candidate names have already changed.
            if(expected!=null && !expected.equals(s.feet()))avoid.put(expected,s.tick()+30);
            approaches.retire(s.feet());
            divertUntil=s.tick()+54;
            evaluated=-100;current=advice="";clearRoute();
        }
        if(s.tick()<divertUntil)rejected.add("seek a different exit after low net motion");
        if(s.tick()>=adviseUntil)advice="";
        if(lip!=null && s.feet().y()<lip.from().y()) {
            descent.landed(s.feet(),s.tick());
            lip=null;expected=null;evaluated=-100;
        }
        if(planner.heat.activeProduct()!=null && !planner.heat.cooking(s)
                && candidates.stream().anyMatch(o->o.verb().equals("attend")))evaluated=-100;
        if(s.tick()-evaluated>=5 || stockChanged || effect.startsWith("removed")) {
            failures.values().removeIf(f->f.until()<=s.tick());
            avoid.values().removeIf(end->end<=s.tick());
            planner.evaluate(s,policy,q->danger(s,q));evaluated=s.tick();candidates=planner.ready();
        }
        rejected.addAll(planner.rejected());
        // Keep the most valuable live first step, with a small switching
        // cost. Advice influences ranking but never bypasses revalidation.
        var ranked=new ArrayList<>(candidates);
        ranked.sort(java.util.Comparator.<Deliberation.Option>comparingDouble(o->
            o.score()+(o.id().equals(current)?(o.verb().equals("recover") || contacting!=null && o.verb().equals("mine") ?24:7):0)+(o.id().equals(advice)?12:0)).reversed());
        // Preserve the short move away from a failed viewpoint. An
        // actual pickup, reachable contact or higher-priority emergency
        // can still take over. A new ID for a distant lead cannot.
        if(relocating && leg!=null && ranked.stream().noneMatch(o->
                o.verb().equals("eat") || o.verb().equals("recover")
                || !o.verb().equals("approach") && o.at()!=null && o.at().center().distance(s.eye())<=4.2)) {
            var step=walk(s);
            if(step!=null)return step;
            relocating=false;
        }
        int probes=0;
        for(var item:ranked) {
            if(s.tick()<divertUntil && (item.verb().equals("approach") || item.verb().equals("travel")
                    || item.verb().equals("mine") && !item.at().equals(s.hit()) &&
                        (planner.sites.get(item.at())==null || !planner.sites.get(item.at()).stance().equals(s.feet()))))continue;
            if(!planner.intentions.available(item.id(),s.tick())) { rejected.add("no progress at "+item.id());continue; }
            var ban=failures.get(item.id());
            if(ban!=null){rejected.add(item.verb()+" "+ban.cause());continue;}
            if(++probes>3)break;
            if(!item.id().equals(current)) {
                current=item.id();committedAt=s.tick();clearRoute();
            }
            if(s.tick()-Math.max(committedAt,lastProgress)>budget(item)) {
                refuse(s,item,"no effect");continue;
            }
            Decision action=attempt(s,item);
            if(action!=null)return action;
            refuse(s,item,blocked);
        }
        if(!current.isEmpty()){current="";clearRoute();}
        return explore(s,s.tick()<divertUntil?null:planner.direction());
    }

    private int budget(Deliberation.Option item) {
        return switch(item.verb()){case "mine","pack" -> 110; case "attend" -> 1650; case "craft","smelt" -> 120;case "eat" -> 48; case "inspect" -> 64; default -> 36;};
    }

    private void refuse(Scene s,Deliberation.Option item,String reason) {
        if(item.verb().equals("approach"))planner.sites.defer(lead!=null ? lead:item.at(),s.tick());
        rejected.add(item.verb()+" "+reason);
        failures.put(item.id(),new Failure(s.tick()+40,reason));
        current="";clearRoute();
    }

    private Decision attempt(Scene s,Deliberation.Option item) {
        Cell p=item.at();
        blocked="opportunity changed";
        if(item.verb().equals("attend")) {
            if(!planner.heat.cooking(s)){evaluated=-100;return null;}
            if(p.center().distance(s.eye())>4.1)return approach(s,p,2);
            return decision(Frame.release(),"attend",item.reason(),p,"furnace processing committed input",null);
        }
        if(item.verb().equals("withdraw"))return approach(s,p,0);
        if(item.verb().equals("workspace"))return approach(s,p,0);
        if(item.verb().equals("retrieve")) {
            if(s.count("crafting_table")>0 || !p.equals(planner.kit.pickup()) || !policy.permits("travel"))return null;
            if(p.equals(s.feet()))return decision(Frame.look(p.center()),"retrieve",item.reason(),p,"",null);
            return approach(s,p,0);
        }
        if(item.verb().equals("uncover")) {
            if(!policy.permits("mine") || !policy.permits("place") || !policy.permits("build")
                    || !safeToCut(p,s) || !CampKit.positions(memory::geometry,s.feet(),true).contains(p))return null;
            var frame=new Frame(null,false,false,false,p.base().plus(0,.06,0),INTERACT,MINE,null,p,-1);
            return decision(frame,"clear",item.reason(),p,"",null);
        }
        if(item.verb().equals("pack")) {
            var station=memory.geometry(p);
            if(!p.equals(planner.kit.table()) || !policy.permits("mine") || !s.grounded()
                    || station==null || !station.id().equals("crafting_table") || !safeToCut(p,s))return null;
            var f=new Frame(null,false,false,false,p.center(),INTERACT,MINE,Deliberation.pick(s,station.id()),p,-1);
            return decision(f,"pack",item.reason(),p,"",null);
        }
        if(item.verb().equals("inspect") && planner.cave.active(p,item.subject())) {
            if(!s.feet().equals(p)) {
                var advance=approach(s,p,0);
                if(advance!=null)return advance;
            } else {
                if(nextScan==0)nextScan=s.tick()+14;
                Point q=planner.cave.question(s,memory::geometry);
                if(q!=null && s.tick()<nextScan)return decision(Frame.look(q),"inspect",item.reason(),p,"",null);
            }
            planner.cave.retire(p,s.tick());evaluated=-100;
            blocked="checked passage or lost its approach";return null;
        }
        boolean outcrop=planner.rock.active(p,item.subject()) && item.verb().equals("inspect");
        boolean exploring=item.verb().equals("explore");
        if(exploring && planner.seekingTimber())p=planner.direction();
        if(p!=null && policy.permits("travel") && (item.verb().equals("approach")
                || item.verb().equals("recover") || item.verb().equals("mine") || item.verb().equals("travel") || outcrop)) {
            var lower=descend(s,item);
            if(lower!=null)return lower;
        }
        if(embark!=null && p!=null && policy.permits("travel")) {
            if(s.tick()-sailingAt<110 && !s.feet().equals(embark)) {
                var step=approach(s,embark,0);
                if(step!=null)return step;
            }
            boolean reached=s.feet().equals(embark);
            embark=null;
            if(reached && crossing.begin(s,memory::geometry,p,true)) {
                var enter=crossing.tick(s,memory::geometry,true);
                if(enter!=null){clearRoute();return swimming(s,enter);}
            }
        }
        if(p!=null && policy.permits("travel") && (item.verb().equals("approach")
                || item.verb().equals("inspect") && planner.cues.active(p,item.subject())
                || item.verb().equals("travel") || exploring || outcrop)
                && (!outcrop || SurfaceCrossing.hasBank(memory::geometry,s.feet(),p))
                && crossing.begin(s,memory::geometry,p)) {
            var step=crossing.tick(s,memory::geometry,true);
            if(step!=null){clearRoute();return swimming(s,step);}
        }
        if(outcrop) {
            boolean below=s.feet().y()-p.y()>=4;
            if(s.eye().distance(p.center())>(below?4:7) && p.horizontal(s.feet())>(below?2:3)) {
                var advance=approach(s,p,below?2:4);
                if(advance!=null)return advance;
                var detour=explore(s,p);
                if(!detour.method().equals("blocked"))return detour;
            } else {
                if(nextScan==0)nextScan=s.tick()+21;
                if(s.tick()<nextScan)
                    return decision(Frame.look(p.center()),"inspect",item.reason(),p,"",null);
            }
            planner.rock.retire(p,s.tick());evaluated=-100;
            blocked="checked the exposed face";return null;
        }
        if(item.id().equals("inspect-stone-soil")) {
            var work=planner.ground;
            var move=work.act(s,policy,memory::geometry,p);
            if(move==null) {evaluated=-100;blocked="shallow bank exhausted or unsafe";return null;}
            if(move.action()==MINE && !safeToCut(move.block(),s))return null;
            if(move.move()!=null && !work.target().equals(expected)){
                expected=work.target();bestDistance=s.position().horizontal(expected.base());stepStart=s.tick();
            }
            return decision(move,"prospect",work.reason(),work.target(),"",null);
        }
        if(item.verb().equals("inspect") && planner.cues.active(p,item.subject())) {
            if(memory.read(p)==null) {planner.cues.retire(p);return null;}
            if(p.horizontal(s.feet())>3) {
                var advance=approach(s,p,2.1);
                if(advance!=null)return advance;
                var survey=explore(s,p);
                if(!survey.method().equals("blocked"))return survey;
            } else {
                if(nextScan==0)nextScan=s.tick()+18;
                if(s.tick()<nextScan)
                    return decision(Frame.look(p.base().plus(0,-.8,0)),"inspect",item.reason(),p,"",null);
            }
            planner.cues.retire(p);evaluated=-100;
            blocked="checked canopy from here";
            return null;
        }
        if(item.verb().equals("approach")) {
            if(lead==null)lead=p;
            var known=memory.read(lead);
            if(known==null || !Deliberation.source(item.subject(),known.id()))return null;
            return approach(s,lead,1.6);
        }
        if(item.verb().equals("explore")) {
            var action=explore(s,planner.seekingTimber()?planner.direction():null);
            if(!action.method().equals("blocked"))return action;
            blocked=action.reason();return null;
        }
        if(item.verb().equals("eat"))
            return decision(new Frame(null,false,false,false,null,INTERACT,EAT,item.subject(),null,-1),
                "eat",item.reason(),null,"",null);
        if(item.verb().equals("craft") && p==null)
            return decision(Frame.release(),"craft",item.reason(),null,"",item.subject());
        if(item.entity()>=0) {
            Scene.Contact contact=null;
            for(var c:s.contacts())if(c.id()==item.entity()){contact=c;break;}
            if(item.verb().equals("recover"))contact=planner.intentions.drop(item.entity());
            if(contact==null)return null;
            if(item.verb().equals("hunt")) {
                if(!contact.kind().equals(item.subject()))return null;
                var action=defense.pursue(s,policy,memory::geometry,contact);
                if(action!=null)return decision(action,"hunt",defense.reason(),contact.position().cell(),"",null);
            } else if(!item.subject().equals(contact.drop()))return null;
            p=contact.position().cell();
            if(item.verb().equals("recover")&&!planner.intentions.advance(item.id(),s.tick(),s.position().distance(contact.position()))) {
                blocked="drop not recovered";return null;
            }
            if(item.verb().equals("recover")) {
                var drop=DropAccess.below(contact.position(),memory::geometry);
                if(drop!=null) {
                    p=drop.feet();
                    if(drop.shelf()!=null && p.y()-s.feet().y()>=2 &&
                            planner.intentions.age(contact.id(),s.tick())<22 && policy.permits("mine")) {
                        var freed=freeDrop(s,drop.shelf());
                        if(freed!=null)return freed;
                    }
                }
                if(p.equals(s.feet()) && policy.permits("travel"))
                    return decision(new Frame(contact.position(),false,false,false,null,TRAVEL,NONE,null,null,-1),
                        "recover",item.reason(),p,"",null);
                if(drop==null && contact.position().y()>s.eye().y() && s.eye().distance(contact.position())<5 &&
                        planner.intentions.age(contact.id(),s.tick())<12)
                    return decision(Frame.look(contact.position()),"inspect","check where the drop settles",p,"",null);
            }
        }
        if(p==null)return null;
        double gap=p.center().distance(s.eye());
        switch(item.verb()) {
            case "mine","place","craft","smelt" -> {
                boolean mine=item.verb().equals("mine"), place=item.verb().equals("place");
                var block=memory.read(p);
                if(block==null || mine&&!item.subject().equals(block.id()) ||
                        !mine&&!place&&!(item.verb().equals("craft")?"crafting_table":"furnace").equals(block.id()))return null;
                Point selected=null;
                boolean brace=mine && last!=null && last.frame().sneak() && Navigation.exposed(memory::geometry,s.feet());
                if(mine && !p.equals(s.hit())) {
                    var quote=planner.sites.get(p);
                    if(quote==null) {evaluated=-100;return null;}
                    if(!quote.stance().equals(s.feet())) {
                        contacting=null;
                        return approach(s,quote.stance(),0);
                    }
                    if(s.grounded()) {
                        var live=Worksites.price(memory::geometry,s.feet(),s.eye(),p,0);
                        if(live==null) {
                            planner.sites.reject(s.feet(),p);
                            evaluated=-100;blocked="access changed";return null;
                        }
                        selected=live.aim();
                        Cell face=live.screen()==null ? p : live.screen();
                        if(!face.equals(contacting)) {contacting=face;contactStart=s.tick();}
                        if(s.tick()-contactStart>30 && !face.equals(s.hit())) {
                            planner.sites.reject(s.feet(),p);
                            evaluated=-100;blocked="no clear ray from stance";return null;
                        }
                        if(live.screen()!=null) {
                            var screen=memory.geometry(face);
                            if(!policy.permits("mine") || !safeToCut(face,s) || !Worksites.canClearFor(block,screen))
                                return null;
                            var implement=Deliberation.source("stone",screen.id()) ? Deliberation.pick(s,screen.id()):null;
                            return decision(new Frame(null,false,false,brace,face.center(),INTERACT,MINE,implement,face,-1),
                                "clear","open sight to "+item.subject(),face,"",null);
                        }
                    }
                }
                if(s.grounded() && (mine ? selected!=null || p.equals(s.hit()) : gap<=4.2)) {
                    if(mine && (p.equals(s.feet().down()) || !safeToCut(p,s))) {blocked="unsafe face";return null;}
                    String tool=mine?Deliberation.pick(s,block.id()):place?item.subject():null;
                    if(place&&(!planner.kit.available(p.up(),s.tick()) || !policy.permits("build")||policy.spare(s,item.subject())<1||!CampKit.positions(memory::geometry,s.feet()).contains(p.up())))return null;
                    Point aim=selected!=null ? selected : p.center().plus(0,place?.499:0,0);
                    if(!mine && !p.equals(s.hit()) && s.tick()-committedAt>18 && s.hit()!=null && gap>2.65) {
                        var closer=approach(s,p,1.8);
                        if(closer!=null)return closer;
                    }
                    if(!mine && !p.equals(s.hit())&&s.tick()-committedAt>35) {blocked="occluded face";return null;}
                    var frame=new Frame(null,false,false,brace,aim,INTERACT,mine?MINE:USE,tool,p,-1);
                    return decision(frame,item.verb(),item.reason(),p,"",null);
                }
            }
            case "inspect" -> {
                if(gap<5) {
                    if(memory.lastSeen(p)>=s.tick()-1) {blocked="already visible";return null;}
                    return decision(Frame.look(p.center()),"inspect",item.reason(),p,"",null);
                }
            }
        }
        double radius=switch(item.verb()) {case "hunt","mine","inspect","craft" -> 2.7;
            case "recover","enter" -> .8;default -> 1.2;};
        return approach(s,p,radius);
    }

    private Decision swimming(Scene s,Frame step) {
        if(step.move()!=null && !step.move().cell().equals(expected)) {
            expected=step.move().cell();
            bestDistance=s.position().horizontal(expected.base());
        }
        return decision(step,"swim",crossing.reason(),crossing.question(),"",null);
    }

    private Decision descend(Scene s,Deliberation.Option item) {
        Cell goal=item.at();
        if(!s.grounded())return null;
        if(lip==null) {
            if(s.feet().y()-goal.y()<2 || s.feet().horizontal(goal)>12 || goal.equals(s.hit()))return null;
            var option=descent.find(s,memory::geometry,planner.sites.stances(),goal,q->danger(s,q));
            if(option==null)return null;
            lip=option.lip();lipAt=s.tick();
        }
        if(!s.feet().equals(lip.from()) && s.feet().y()<=goal.y()+1) {lip=null;return null;}
        if(s.tick()-lipAt>65 || danger(s,lip.from())>0) {lip=null;return null;}
        if(!s.feet().equals(lip.from())) {
            var trip=approach(s,lip.from(),0);
            if(trip==null)lip=null;
            return trip;
        }
        var step=descent.step(s,memory::geometry,lip);
        if(step==null){lip=null;return null;}
        if(step.move()==null)return decision(step,"inspect","check landing below the lip",lip.column(),"",null);
        Cell landing=step.move().cell();
        if(danger(s,landing)>0){lip=null;return null;}
        if(!landing.equals(expected)) {
            expected=landing;
            bestDistance=s.position().horizontal(expected.base());
            stepStart=s.tick();
        }
        return decision(step,"descend","step onto lower supported ground",landing,"",null);
    }

    private Decision freeDrop(Scene s,Cell shelf) {
        if(!s.grounded() || s.hurt() || s.burning() || !safeToCut(shelf,s))return null;
        Cell below=DropAccess.underneath(shelf,memory::geometry);
        if(below==null || below.y()>s.feet().y()+1 || below.y()<s.feet().y()-1)return null;
        var reach=Worksites.price(memory::geometry,s.feet(),s.eye(),shelf,0);
        if(reach==null || reach.screen()!=null)return null;
        var frame=new Frame(null,false,false,false,reach.aim(),INTERACT,MINE,null,shelf,-1);
        return decision(frame,"recover","release an observed drop onto supported ground",shelf,"",null);
    }

    private boolean safeToCut(Cell at,Scene s) {
        if(heatGuard.unsafe(at) || planner.ground.reserved(at))return false;
        if(at.y()==s.feet().y()-1 && Math.abs(at.x()+.5-s.position().x())<.81
            && Math.abs(at.z()+.5-s.position().z())<.81)return false;
        for(var d:SIDES) {
            var v=memory.read(at.plus(d[0],d[1],d[2]));
            if(v!=null && (v.surface()==Scene.Surface.DANGER || v.surface()==Scene.Surface.WATER))return false;
        }
        return true;
    }
    private static final int[][] SIDES={{0,1,0},{1,0,0},{-1,0,0},{0,0,1},{0,0,-1}};

    private Decision approach(Scene s,Cell p,double radius) {
        if(!policy.permits("travel")) {blocked="travel prohibited";return null;}
        // An observed path may end long before its destination. Finishing
        // a prefix is a chance to extend the same journey in the same tick.
        if (leg!=null && p.equals(destination)) {
            var step=walk(s);
            if(step!=null || leg!=null || !blocked.equals("reached approach"))return step;
        }
        search.request(s,p,radius,Set.copyOf(avoid.keySet()));
        var route=search.ready(s,p,radius);
        if(route==null || route.steps().stream().limit(5).anyMatch(heatGuard::unsafe))route=Navigation.plan(memory::geometry,s.feet(),p,radius,60,q->danger(s,q));
        if(route.steps().isEmpty() && !route.reached()) {
            // A background result may predate the most recent view.
            route=Navigation.plan(memory::geometry,s.feet(),p,radius,110,q->danger(s,q));
        }
        if(route.steps().isEmpty() && !route.reached() && embark==null && s.feet().horizontal(p)>8) {
            var launch=!current.startsWith("inspect-") || SurfaceCrossing.hasBank(memory::geometry,s.feet(),p)
                ? SurfaceCrossing.launch(s,memory::geometry,p,planner.sites.stances()) : null;
            if(launch!=null && s.feet().equals(launch) && crossing.begin(s,memory::geometry,p,true)) {
                var enter=crossing.tick(s,memory::geometry,true);
                if(enter!=null){clearRoute();return swimming(s,enter);}
            } else if(launch!=null && !launch.equals(s.feet())) {
                embark=launch;sailingAt=s.tick();
                return approach(s,launch,0);
            }
        }
        if(route.steps().isEmpty()) {
            blocked=route.blocker().isEmpty()?"need contact stance":route.blocker();
            if(!route.reached() && s.grounded() && p.horizontal(s.feet())>=2 &&
                    (blocked.startsWith("unknown") || blocked.equals("corner clearance") || blocked.equals("no reversible landing"))) {
                if(approaches.inspect(s.feet(),s.tick())) {
                    // Frame the next stretch of ground in that direction.
                    // New support opens the route immediately, even while looking.
                    double d=p.horizontal(s.feet());
                    var missing=Navigation.missingLanding(memory::geometry,s.feet(),p);
                    var view=missing!=null ? missing.center()
                        : s.eye().plus((p.x()-s.feet().x())*3/d,-1.85,(p.z()-s.feet().z())*3/d);
                    return decision(Frame.look(view),"inspect","extend approach to "+current,missing!=null?missing:p,"",null);
                }
            }
            return null;
        }
        setLeg(route,p);
        return walk(s);
    }

    private void setLeg(Navigation.Route route,Cell at) {
        leg=route;legIndex=0;destination=at;expected=null;
    }

    private Decision walk(Scene s) {
        if(leg==null || !policy.permits("travel"))return null;
        var steps=leg.steps();
        while(legIndex<steps.size() && steps.get(legIndex).equals(s.feet())
            && s.position().horizontal(s.feet().base())<.46) legIndex++;
        if(legIndex>=steps.size()) {leg=null;expected=null;blocked="reached approach";return null;}
        Cell step=steps.get(legIndex);
        boolean centering=step.equals(s.feet());
        if(heatGuard.unsafe(step) || (!centering&&!Navigation.passable(memory::geometry,s.feet(),step)) || avoid.containsKey(step)
                || !Navigation.safe(memory::geometry,step)) {
            blocked="support or clearance changed";leg=null;expected=null;return null;
        }
        if(!step.equals(expected)) {
            expected=step;stepStart=s.tick();bestDistance=s.position().horizontal(step.base());
        } else if(s.tick()-stepStart>(s.collision()?9:22)) {
            avoid.put(step,s.tick()+80);blocked="no measured movement";leg=null;expected=null;return null;
        }
        var gaze=steps.get(Math.min(steps.size()-1,legIndex+4));
        boolean edge=Navigation.exposed(memory::geometry,step);
        double elevation=Navigation.height(memory::geometry,step)-s.position().y();
        boolean rise=elevation>.60;
        boolean dropping=elevation<-.3;
        var aim=gaze.base().plus(0,1.1,0);
        if(focus!=null && steps.size()-legIndex<4 && focus.horizontal(s.feet())>=2) {
            // Keep the actual course when an opportunistic question lies
            // to the side. Peripheral samples may settle it before arrival.
            var eye=s.position();
            double a=aim.x()-eye.x(), b=aim.z()-eye.z();
            double x=focus.x()+.5-eye.x(),z=focus.z()+.5-eye.z();
            if(a*x+b*z>.65*Math.hypot(a,b)*Math.hypot(x,z))aim=aim.plus(x*.4,0,z*.4);
        }
        else if(destination!=null && focus==null && destination.horizontal(s.feet())>=2) {
            // Keep the destination in sight while sidestepping around
            // obstacles. Follow the route around a long, genuine bend.
            double dist=destination.horizontal(s.feet());
            double weight=Math.min(.70,3.8/dist);
            aim=aim.plus((destination.x()-gaze.x())*weight,0,(destination.z()-gaze.z())*weight);
        }
        if(gaze.equals(s.feet()) && focus==null && destination!=null)
            aim=destination.base().plus(0,1.1,0);
        Frame move=new Frame(step.base(),!edge&&!dropping&&s.food()>7&&legIndex+1<steps.size(),rise,edge&&!rise&&!dropping,aim,
            TRAVEL,NONE,null,null,-1);
        String why=current.isEmpty() || current.startsWith("explore-") ? "reach a new viewpoint"
            : current.startsWith("approach-") ? "find access to "+current.substring(9) : "approach "+current;
        return decision(move,"travel",why,step,"",null);
    }

    private Decision explore(Scene s,Cell toward) {
        if(toward==null && planner.direction()==null && (planner.seekingTimber() || planner.seekingMinerals())) {
            var panorama=planner.survey.horizon(s);
            if(panorama!=null)return decision(Frame.look(panorama),"inspect","look for distant sources",null,"",null);
        }
        if(leg!=null) {
            var move=walk(s);
            if(move!=null)return move;
        }
        if (focus!=null && memory.lastSeen(focus)>=0 && memory.lastSeen(focus)==s.tick())look=null;
        if(look!=null && s.tick()<nextScan)
            return decision(Frame.look(look),"inspect","check unseen ground",focus,"",null);
        if(focus!=null) {viewed.put(focus,s.tick());focus=null;}
        if(viewed.size()>512)viewed.remove(viewed.keySet().iterator().next());
        if(policy.permits("travel") && s.grounded()) {
            Cell bearing=toward!=null?toward:planner.survey.toward(s);
            if(toward==null && planner.seekingMinerals())bearing=planner.survey.inland(s,bearing,memory);
            boolean leave=approaches.tried(s.feet());
            // Travel through charted terrain is valuable even if there
            // are no new observations to make on the first few steps.
            // Do not wait for a hole to appear in the local map.
            var onward=Navigation.plan(memory::geometry,s.feet(),bearing,0,128,
                q->danger(s,q)+planner.survey.revisiting(s.feet(),q));
            var prefix=onward.steps();
            if(prefix.size()>=3 && prefix.getLast().horizontal(bearing)+1.5<s.feet().horizontal(bearing)) {
                setLeg(onward,bearing);
                var stride=walk(s);
                if(stride!=null)return stride;
            }
            var v=Navigation.frontier(memory::geometry,s.feet(),bearing,90,
                q->danger(s,q)+planner.survey.revisiting(s.feet(),q),
                q->!viewed.containsKey(q),at->!leave || !approaches.tried(at) && at.distance(s.feet())>=2);
            if(leave && v.isEmpty())v=Navigation.frontier(memory::geometry,s.feet(),bearing,90,q->danger(s,q),
                q->!viewed.containsKey(q),at->!at.equals(s.feet()) && !approaches.tried(at));
            if(v.isEmpty() && !prefix.isEmpty()) {
                setLeg(onward,bearing);
                var stride=walk(s);
                if(stride!=null)return stride;
            }
            if(v.isPresent()) {
                var f=v.get();focus=f.focus();
                if(!f.route().steps().isEmpty()) {
                    setLeg(f.route(),f.stance());
                    relocating=leave;
                    var move=walk(s);
                    if(move!=null)return move;
                }
                look=focus.center();nextScan=s.tick()+14;
                return decision(Frame.look(look),"inspect","verify frontier clearance",focus,"",null);
            }
        }
        // If the local graph is incomplete, inspect a concrete, still
        // unknown nearby column. Each question is retired independently.
        double heading=Math.toRadians(s.yaw());
        for(int ring=0;ring<3;ring++)for(int k=0;k<12;k++) {
            double a=heading+Math.toRadians(k%2==0?15*k:-15*(k+1));
            int dist=ring==0?2:ring==1?4:8;
            Cell q=s.feet().plus((int)Math.round(-Math.sin(a)*dist),ring==2?1:-1,(int)Math.round(Math.cos(a)*dist));
            if(memory.geometry(q)!=null||viewed.containsKey(q)||!lineAvailable(s.eye(),q)) continue;
            focus=q;look=q.center();nextScan=s.tick()+14;
            return decision(Frame.look(look),"inspect","check an unknown approach",q,"",null);
        }
        rejected.add("no reachable unexamined frontier");
        return decision(Frame.release(),"blocked","no supported method or unresolved local view",null,"",null);
    }

    private boolean lineAvailable(Point eye, Cell q) {
        Point end=q.center();
        int n=(int)Math.ceil(eye.distance(end)*4);
        for(int i=1;i<n;i++) {
            double f=(double)i/n;
            var at=eye.plus((end.x()-eye.x())*f,(end.y()-eye.y())*f,(end.z()-eye.z())*f).cell();
            var known=memory.read(at);
            if(known!=null && !known.clear() && !at.equals(q))return false;
        }
        return true;
    }

    private Decision decision(Frame f,String method,String reason,Cell target,String hold,String recipe) {
        return last=new Decision(f,method,reason,effect,hold,recipe,target,candidates,List.copyOf(rejected));
    }
    public void close() {search.close();}
}
