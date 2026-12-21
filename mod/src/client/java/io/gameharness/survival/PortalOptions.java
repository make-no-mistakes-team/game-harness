package io.gameharness.survival;

import com.google.gson.JsonObject;
import io.gameharness.survival.PortalCaster.Quote;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

/** Snapshot produced by the actor. Publishing a brief must never run a survey or retire a site. */
record PortalOptions(int tick, Quote casting, Quote frame, LavaSearch.Opportunity lead, int supports,
                     PortalCaster.ShoreSite quotedCast) {
    PortalOptions(int tick, Quote casting, Quote frame, LavaSearch.Opportunity lead, int supports) {
        this(tick, casting, frame, lead, supports, null);
    }

    static final PortalOptions EMPTY = new PortalOptions(-1, null, null, null, 0);

    static PortalOptions observe(ClientPlayerEntity player, ClientWorld world, Perception sight,
                                 PortalCaster portal, LavaSearch lava, int tick, boolean underground) {
        if (world.getRegistryKey() != World.OVERWORLD) return EMPTY;
        var stock = PortalSurvey.Stock.carried(player);
        boolean near = !sight.observedLava().isEmpty();
        boolean consideringCast = near || stock.lava() > 0 || portal.hasWork(false);
        boolean consideringFrame = stock.obsidian() >= 10 || portal.hasWork(true);
        var cast = consideringCast ? portal.quote(player, world, false) : null;
        var frame = consideringFrame ? portal.estimate(player, world, true) : null;
        var lead = !portal.isActive() && (cast == null || !cast.validSite())
                && (near || sight.recentLavaSound(player.getBlockPos(), tick) != null)
            ? lava.opportunity(sight, player.getBlockPos(), tick, underground) : null;
        return new PortalOptions(tick, cast, frame == null ? null : frame.quote(), lead,
            stock.supports(), portal.quotedCast(frame));
    }

    /** A paid frame has a different remaining cost from a new one. */
    private static boolean ready(Quote q) {
        return q != null && q.ready();
    }

    /** A covered floor or a blocked rim may still warrant work. Its supply
     * can span more than one visible pool. Don't apply a cluster-size test
     * again after the survey has priced the actual routes. */
    static boolean startable(Quote q) {
        return ready(q) || q != null && q.canPrepare();
    }

    String choose(String permission) {
        boolean castOk = !"frame".equals(permission) && startable(casting);
        boolean frameOk = !"shore".equals(permission) && ready(frame);
        if (castOk && casting.inProgress() && casting.ready()) return "shore";
        if (frameOk) return "frame";
        return castOk ? "shore" : null;
    }

    void describe(JsonObject out) {
        out.addProperty("lavaPoolObserved", casting != null && casting.validSite());
        if (tick < 0) return;
        out.addProperty("assessedAt", tick);
        out.addProperty("carriedSupports", supports);
        if (casting != null) out.add("casting", price(casting));
        if (frame != null) out.add("frame", price(frame));
        if (lead != null) {
            JsonObject view = new JsonObject();
            view.addProperty("method", lead.method());
            view.addProperty("reason", lead.reason());
            view.addProperty("available", lead.available());
            if (lead.stand() != null) view.add("viewpoint", position(lead.stand()));
            view.addProperty("estimatedTicks", lead.estimatedTicks());
            view.addProperty("tried", lead.tried());
            view.addProperty("sources", lead.sources());
            view.addProperty("alternatives", lead.alternatives());
            out.add("lavaLead", view);
        }
    }

    private static JsonObject position(BlockPos at) {
        JsonObject pos = new JsonObject();
        pos.addProperty("x", at.getX());
        pos.addProperty("y", at.getY());
        pos.addProperty("z", at.getZ());
        return pos;
    }

    static JsonObject price(Quote q) {
        JsonObject obj = new JsonObject();
        obj.addProperty("method", q.method());
        obj.addProperty("ready", q.ready());
        obj.addProperty("canPrepare", q.canPrepare());
        obj.addProperty("validSite", q.validSite());
        obj.addProperty("inProgress", q.inProgress());
        obj.addProperty("reason", q.reason());
        obj.addProperty("supports", q.supports());
        obj.addProperty("needSupports", q.missingSupports());
        obj.addProperty("reachableLava", q.sources());
        obj.addProperty("needSources", q.missingSources());
        obj.addProperty("needObsidian", q.missingObsidian());
        if (q.anchor() != null) obj.add("anchor", position(q.anchor()));
        if (q.relocate()) obj.addProperty("relocate", true);
        if (q.alternative() != null) obj.add("alternative", price(q.alternative()));
        return obj;
    }
}
