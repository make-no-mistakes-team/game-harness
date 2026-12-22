package io.gameharness.player;

import java.util.Objects;

/**
 * An in-reach exchange is an opportunity, never a reason to interrupt
 * emergency control. Quarantine an issued payment until a real debit is
 * observed. Obtaining the pearl remains a separate inventory objective.
 */
public final class Barter {
    private static final String GOLD = "gold_ingot";
    private static final String PEARL = "ender_pearl";
    private String reason = "no exchange", dimension;
    private int life, visit, tick, candidate = -1, start, before, issuedAt, trader = -1;
    private boolean disputed;

    public Barter() {}
    public void reset() {
        reason = "no exchange";
        trader = candidate = -1;
        disputed = false;
        dimension = null;
    }
    public String reason() { return reason; }

    private Frame decline(String why) {
        candidate = -1;
        reason = why;
        return null;
    }

    public Frame consider(Scene s, Policy p) {
        if (life != s.life() || visit != s.visit() || !Objects.equals(dimension,s.dimension())
                || tick > s.tick()) reset();
        life = s.life();
        visit = s.visit();
        dimension = s.dimension();
        tick = s.tick();
        if (!"minecraft:the_nether".equals(dimension) || s.menu()) return decline("no live Nether trade");
        if (disputed) {
            if (s.count(GOLD) != before - 1) return decline("exchange unconfirmed");
            disputed = false;
        }
        // Never stack two offers on the same interaction, including a
        // repeated or renamed policy. Let the player do other work.
        if (trader >= 0 && tick-issuedAt < 160) return decline("recent exchange");
        if (!p.permits("trade") || !p.permits("barter") || p.bias("trade") < 0
                || p.spare(s,GOLD) < 1 || p.goals().stream().noneMatch(g ->
                    g.want()==Policy.Want.STOCK && PEARL.equals(g.subject()) && s.count(PEARL)<g.count()))
            return decline("no eligible pearl shortfall");
        if (!s.grounded() || s.wet() || s.burning() || s.hurt() || s.health()<15 || s.using())
            return decline("unsafe footing or hands occupied");
        Scene.Contact best = null;
        double range = 2.85;
        for (var c : s.contacts()) {
            double gap = c.position().distance(s.position());
            if ((c.attacking() || c.hostile()) && gap < 24 || PEARL.equals(c.drop()) && gap < 6)
                return decline("danger or nearby pearl");
            if (!c.kind().equals("piglin") || c.hostile() || c.attacking() || c.drop()!=null
                    || c.id()==trader || gap > range) continue;
            if (best == null || c.id()==candidate || best.id()!=candidate && gap < best.position().distance(s.position()))
                best = c;
        }
        if (best == null) return decline("no adult trader in reach");
        if (candidate != best.id()) {
            candidate = best.id();
            start = tick;
        }
        // An unavailable or obstructed face must not become an infinite
        // high-priority gaze loop. Give up this encounter if it fails.
        if (tick-start > 12) {
            trader = candidate;
            issuedAt = tick;
            return decline("piglin out of contact");
        }
        boolean offer = s.hitEntity()==candidate;
        reason = offer ? "offer one spare ingot" : "check contact with trader";
        if (offer) {
            before = s.count(GOLD);
            disputed = true;
            issuedAt = tick;
            trader = candidate;
        }
        return new Frame(null,false,false,false,best.position().plus(0,1.08,0),Frame.Mode.INTERACT,
            offer ? Frame.Action.USE : Frame.Action.NONE,GOLD,null,best.id());
    }
}
