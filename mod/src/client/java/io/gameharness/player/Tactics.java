package io.gameharness.player;

import static io.gameharness.player.CombatLane.Purpose.*;
import static io.gameharness.player.Frame.Action.*;
import static io.gameharness.player.Frame.Mode.*;

import io.gameharness.player.Scene.Contact;
import io.gameharness.player.Scene.Voxel;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** One encounter at a time. Every frame is an interruptible proposal.
 * A remembered position can justify finishing a step behind cover, never
 * an attack. Only the motor can confirm actual reach and issue input. */
public final class Tactics {
    private static final String[] MEALS = {"cooked_beef","cooked_porkchop","cooked_mutton",
        "cooked_chicken","bread","baked_potato","golden_carrot","apple"};
    private String reason = "clear";
    private int life, visit, tick = -1, effect = -1;
    private String dimension;
    private int tracked = -1, since;
    private CombatLane.Purpose purpose;
    private double best;
    private Point lastSource;
    private int lastSeen, lastShot = -100;
    private Cell held, avoid;
    private Point previous;
    private int heldAt, avoidUntil;
    private String food;
    private int eating, initialFood;
    private boolean covered;
    private Contact exposedTo;
    private int seenAt;
    private double retreatGoal;

    /** A shooter leaving the view is not proof of cover. Price a fresh
     * firing lane while routing, without creating a live contact or
     * granting a turn or strike toward remembered coordinates. */
    double exposure(Scene s,Cell at) {
        if(exposedTo==null || s.tick()-seenAt>120 || s.visit()!=visit || s.life()!=life)return 0;
        var source=exposedTo.position();
        double distance=at.center().horizontal(source);
        double loss=s.position().horizontal(source)-distance;
        return distance>=retreatGoal+3 ? 0 : Math.max(0,loss)*5+Math.max(0,retreatGoal-distance)*.5;
    }


    public Tactics() {}

    public String reason() { return reason; }
    public int lastEffectTick() { return effect; }

    public void reset() {
        tick = effect = tracked = -1;
        purpose = null;
        held = avoid = null;
        previous = null;
        lastSource = null;
        exposedTo=null;
        food = null;
        lastShot = -100;
        covered = false;
        reason = "clear";
    }

    private void sample(Scene s) {
        if (life != s.life() || visit != s.visit() || !Objects.equals(dimension,s.dimension())
                || s.tick() < tick || s.tick() > tick + 1) reset();
        life = s.life();
        visit = s.visit();
        dimension = s.dimension();
        tick = s.tick();
        if (s.menu() || s.health() <= 0) reset();
        if (avoidUntil <= tick) avoid = null;
    }

    private static boolean projectile(Contact c) {
        return switch (c.kind()) {
            case "arrow","spectral_arrow","small_fireball","fireball","trident","wither_skull",
                "dragon_fireball","shulker_bullet" -> true;
            default -> false;
        };
    }

    private static boolean shooter(Contact c) {
        return switch (c.kind()) {
            case "blaze","ghast","skeleton","stray","bogged","pillager","illusioner","witch" -> true;
            default -> false;
        };
    }

    private static Point torso(Contact c) {
        return c.position().plus(0, switch (c.kind()) {
            case "spider","cave_spider","silverfish","chicken","rabbit","endermite" -> .35;
            case "pig","sheep","cow","wolf","magma_cube","slime" -> .61;
            case "ghast","ender_dragon" -> 1.65;
            default -> 1.04;
        },0);
    }

    private static boolean allowed(Policy p, Contact c) {
        return p.permits("attack") && p.permits("attack:"+c.kind());
    }

    private static boolean bystander(Scene s, Contact target) {
        for (var c : s.contacts()) {
            if (c.id() == target.id() || c.hostile() || c.drop() != null || projectile(c)) continue;
            if (c.position().horizontal(target.position()) < 2.25
                    && Math.abs(c.position().y()-target.position().y()) <= 2.4) return true;
        }
        return false;
    }

    private static String weapon(Scene s, Policy p, boolean single) {
        String best = null;
        int tier = -1;
        for (var item : s.inventory().keySet()) {
            boolean axe = item.endsWith("_axe");
            if (!axe && (single || !item.endsWith("_sword")) || p.spare(s,item) < 1) continue;
            int value = switch (item.substring(0,item.indexOf('_'))) {
                case "netherite" -> 6;
                case "diamond" -> 5;
                case "iron" -> 4;
                case "stone" -> 3;
                case "golden" -> 2;
                default -> 1;
            } * 2 + (axe ? 0 : 1);
            if (value > tier) { best = item; tier = value; }
        }
        return best;
    }

    private static boolean hasShield(Scene s, Policy p) {
        return p.permits("block") && p.spare(s,"shield") > 0;
    }

    private static boolean charged(Contact c) {
        return c.kind().equals("creeper") && c.attacking();
    }

    /** Lethal contact outranks a preferred quarry. Healthy players can
     * traverse past distant contacts. A volley can end before its last shot. */
    public Frame protect(Scene s, Policy policy, Function<Cell,Voxel> read) {
        sample(s);
        reason = "clear";
        if (s.menu() || s.health() <= 0 || s.wet()) return null;
        var threats = new ArrayList<Contact>();
        Contact shot = null, danger = null;
        double priority = Double.NEGATIVE_INFINITY;
        for (var c : s.contacts()) {
            double gap = c.position().distance(s.position());
            if (projectile(c)) {
                if (c.attacking() && gap < 18 && (shot == null || gap < shot.position().distance(s.position())))
                    shot = c;
                continue;
            }
            if (!c.hostile()) continue;
            if (gap > (shooter(c) ? 24 : 5)) continue;
            threats.add(c);
            if (gap > 3.6 && !charged(c) && !(shooter(c) && c.attacking())
                    && !(s.hurt() && gap < 8)) continue;
            double score = (charged(c) ? 80 : gap <= 3 ? 40 : c.attacking() ? 20 : 10) - gap;
            if (score > priority) { danger = c; priority = score; }
        }
        if (shot != null) lastShot = tick;
        boolean vulnerable=!hasShield(s,policy) && (weapon(s,policy,false)==null || s.health()<12);
        if (!vulnerable || tick-seenAt>120)exposedTo=null;
        if(vulnerable) {
            Contact nearest=null;
            for(var c:threats) {
                double d=c.position().distance(s.position());
                if(shooter(c) && (d<15 || c.attacking() || s.hurt() || shot!=null)
                        && (nearest==null || d<nearest.position().distance(s.position())))nearest=c;
            }
            if(nearest!=null) {
                if(exposedTo==null || exposedTo.id()!=nearest.id())
                    retreatGoal=Math.min(26,Math.max(17,nearest.position().horizontal(s.position())+7));
                exposedTo=nearest;seenAt=tick;
                lastSource=nearest.position().plus(0,1.55,0);lastSeen=tick;covered=false;
            }
            if(exposedTo!=null && shot==null && (danger==null || shooter(danger) && danger.position().distance(s.position())>3.18)
                    && s.position().horizontal(exposedTo.position())<retreatGoal
                    && !CombatLane.screened(read,lastSource,s.position())) {
                // Commit to separating across sightings and cooldowns. Look
                // along the escape when unarmed, never track an absent mob.
                var next=stride(s,read,exposedTo,threats.isEmpty()?List.of(exposedTo):threats,EVADE);
                if(next!=null) {
                    var course=next.base();
                    var gaze=course.plus(3*(course.x()-s.position().x()),1.2,3*(course.z()-s.position().z()));
                    boolean rise=Navigation.height(read,next)-s.position().y()>.61;
                    reason="move out of the firing lane";
                    return new Frame(course,s.food()>7 && !rise,s.grounded() && rise,false,
                        gaze,TRAVEL,NONE,null,null,-1);
                }
            }
        }
        if (shot == null && danger == null) {
            var fromCover = recover(s,policy,read,threats);
            if (fromCover != null) return fromCover;
            // Do not turn toward a remembered enemy or invent a shot.
            return null;
        }
        food = null;
        if (danger == null) danger = shot;
        return respond(s,policy,read,danger,shot,threats,true);
    }

    public Frame pursue(Scene s, Policy policy, Function<Cell,Voxel> read, Contact target) {
        sample(s);
        if (target == null || !policy.permits("hunt") || s.menu() || s.health() <= 0 || !allowed(policy,target)
                || target.drop() != null || projectile(target) || !s.contacts().contains(target)) {
            reason = "quarry unavailable or permission withdrawn";
            return null;
        }
        // The executive selects this precise live quarry. No remembered
        // neighbor may inherit the authorization on the next observation.
        var threats = new ArrayList<Contact>();
        for (var c : s.contacts()) if (c.hostile() && c.position().distance(s.position()) <= 18)
            threats.add(c);
        return respond(s,policy,read,target,null,threats,false);
    }

    private Frame respond(Scene s, Policy p, Function<Cell,Voxel> read, Contact target, Contact shot,
                          List<Contact> threats, boolean defensive) {
        double range = s.eye().distance(torso(target));
        boolean single = bystander(s,target);
        String blade = weapon(s,p,single);
        boolean shield = hasShield(s,p);
        boolean dangerous = charged(target) || s.health() <= 7 || s.burning() && s.health() <= 12;
        boolean canStrike = shot == null && !dangerous && allowed(p,target)
            && !projectile(target) && (!single || blade != null) && range <= 3.18;
        boolean cover = dangerous || shot != null && !shield || !canStrike &&
            (!allowed(p,target) || threats.size() > 1 || single && blade == null);
        boolean underneath = CombatLane.lowRoof(read,s.feet());
        boolean challenge = !target.hostile() && target.kind().equals("enderman");
        if (challenge && (s.health()<14 || single && blade == null || !threats.isEmpty())) {
            reason = "unsafe to challenge";
            return null;
        }
        boolean enderman = target.kind().equals("enderman");
        var aim = shot != null ? shot.position() : torso(target);
        if (shooter(target)) {
            lastSource = target.position().plus(0,1.55,0);
            lastSeen = tick;
            covered = false;
        }
        if (challenge && !underneath && range > 3.18) {
            reason = "seek a supported low fighting position";
            Cell low = stride(s,read,target,threats,SHELTER);
            if (low == null) return null;
            return frame(s,read,low,torso(target),NONE,blade,target.id());
        }
        if (canStrike) {
            reason = "close contact with " + target.kind();
            Cell back = range < 1.6 && !underneath ? stride(s,read,target,threats,EVADE) : null;
            return frame(s,read,back,aim,s.hitEntity()==target.id() ? ATTACK : NONE,blade,target.id());
        }
        if (challenge) {
            if (range > 10 || !s.grounded()) return null;
            reason = "challenge from low cover";
            return frame(s,read,null,target.position().plus(0,2.52,0),NONE,blade,target.id());
        }
        boolean flight = shot != null || shooter(target) && target.attacking();
        boolean guard = shield && (flight || cover || tick-lastShot <= 4);
        Cell move;
        if (cover || flight && !shield) {
            move = stride(s,read,target,threats,EVADE);
            reason = move != null ? "break exposure" : "no verified escape step";
        } else if (projectile(target) || enderman && underneath) {
            move = null;
            reason = guard ? "block incoming shot" : "hold low cover";
        } else {
            if (!defensive && range > 9) {
                reason = "route to contact";
                return null;
            }
            move = stride(s,read,target,threats,CLOSE);
            reason = move == null ? "need another approach" : guard ? "advance under guard" : "close between attacks";
        }
        // An archer may remain in an attack pose behind impassable
        // terrain. Yield the approach for navigation between projectiles.
        // Never relinquish an actual incoming shot.
        if (move == null && shot == null && guard && !cover && tick-Math.max(since,effect)>40
                && tick-lastShot>12) {
            move = CombatLane.choose(s,read,target,threats,SCREEN,avoid);
            if (move == null) {
                reason = "need route around obstacle";
                return null;
            }
            reason = "take a screened flank";
        }
        if (move == null && !guard && (!defensive || range > 4)) return null;
        return frame(s,read,move,aim,guard ? BLOCK : NONE,guard ? "shield" : blade,
            guard || cover || shot != null || purpose==EVADE ? -1 : target.id());
    }

    private Frame frame(Scene s, Function<Cell,Voxel> read, Cell to, Point aim, Frame.Action action,
                        String item, int id) {
        boolean rise = s.grounded() && to != null && Navigation.height(read,to) - s.position().y() > .61;
        boolean sprint = to != null && action == NONE && purpose == CLOSE && !rise && s.food() > 7;
        return new Frame(to == null ? null : to.base(),sprint,rise,false,aim,
            action == BLOCK || id < 0 && action == NONE && purpose == EVADE ? DEFEND : MELEE,
            action,item,null,id);
    }

    private Cell stride(Scene s, Function<Cell,Voxel> read, Contact target,
                        List<Contact> threats, CombatLane.Purpose requested) {
        double gap = s.position().horizontal(target.position());
        double metric = requested == CLOSE ? -gap : gap;
        if (target.id() != tracked || requested != purpose) {
            tracked = target.id();
            purpose = requested;
            best = metric;
            since = tick;
            held = null;
            previous = null;
        }
        if (s.grounded() && metric > best + .42 && previous != null && requested != SHELTER) {
            double prior = previous.horizontal(target.position());
            // Recompute both distances against the current sighting. An
            // enemy approaching a stationary player is not our progress.
            if (requested == CLOSE ? prior-gap > .42 : gap-prior > .42) {
                effect = tick;
                best = metric;
                previous = s.position();
            }
        }
        if (held != null) {
            if (s.feet().equals(held) && s.grounded()) held = null;
            else if (tick-heldAt > 18 || s.collision() && tick-heldAt >= 5) {
                avoid = held;
                avoidUntil = tick + 24;
                held = null;
            } else if (!s.grounded() && Navigation.safe(read,held)) return held;
            else if (Navigation.passable(read,s.feet(),held) && !Navigation.exposed(read,held)) return held;
            else held = null;
        }
        if (requested == CLOSE && tick-Math.max(since,effect) > 40) return null;
        var next = CombatLane.choose(s,read,target,threats,requested,avoid);
        if (next != null) {
            heldAt = tick;
            previous = s.position();
            held = next;
        }
        return next;
    }

    private Frame recover(Scene s, Policy p, Function<Cell,Voxel> read, List<Contact> threats) {
        if (lastSource == null || tick-lastSeen > 55 || !threats.isEmpty() || s.hurt()
                || !CombatLane.screened(read,lastSource,s.position())) {
            food = null;
            return null;
        }
        if (!covered) { effect = tick; covered = true; }
        if (food != null && (s.food() != initialFood || tick-eating > 40 || p.spare(s,food)<1)) {
            food = null;
            lastSource = null;
            return null;
        }
        if (food == null && s.health() < 15 && s.food() < 19 && p.permits("eat") && tick-lastSeen <= 12) {
            for (var meal : MEALS) if (p.spare(s,meal) > 0) {
                food = meal;
                initialFood = s.food();
                eating = tick;
                break;
            }
        }
        if (food == null || !p.permits("eat")) return null;
        reason = "recover behind cover";
        Cell next = held != null && !s.feet().equals(held) && purpose == EVADE
            && Navigation.passable(read,s.feet(),held) && CombatLane.screened(read,lastSource,held.base())
            ? held : null;
        return frame(s,read,next,null,EAT,food,-1);
    }
}
