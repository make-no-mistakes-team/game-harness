package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.block.BlockState;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.item.BoatItem;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A tactical reply selects one exact local opportunity. It cannot append,
 * replace or finish a strategic order, or supply coordinates or game inputs. */
final class FastWork {
    static final int AGE = 35;
    private static final int LIMIT = 4;
    record Option(TaskKind kind, String target, BlockPos site, BlockPos stand, FastSites.View survey, BlockPos anchor,
                  BlockState witness, Item output, int entity, String reason, int maxTicks) {
        boolean view() { return kind == TaskKind.EXPLORE; }
        boolean inspection() {
            return view() && "footing".equals(target) && survey != null
                && stand.equals(site) && stand.equals(survey.origin()) && maxTicks <= 24;
        }
        boolean routeView() { return view() && ("route_view".equals(target) || "bank_view".equals(target) || "dry_flank".equals(target)); }
        boolean stationary() { return inspection() || routeView() && stand.equals(survey.origin()); }
        BlockPos focus() { return survey.focus(); }
        boolean pickup() { return kind == TaskKind.COLLECT_DROPS; }
        int rank() { return pickup() ? 0 : !view() ? 1 : stationary() ? 3 : 2; }
        boolean berry() { return kind == TaskKind.GATHER_FOOD; }
        Task task(String id) { return new Task(id, kind, target, 1, site, true, "fast"); }
    }

    private record Offer(String id, Option option, int first, int last) {
        JsonObject json() {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", id);
            entry.addProperty("kind", option.kind.name().toLowerCase(Locale.ROOT));
            entry.addProperty("target", option.target);
            entry.addProperty("count", 1);
            JsonArray pos = new JsonArray(3);
            pos.add(option.site.getX());
            pos.add(option.site.getY());
            pos.add(option.site.getZ());
            entry.add("pos", pos);
            entry.addProperty("reason", option.reason);
            entry.addProperty("maxTicks", option.maxTicks);
            return entry;
        }
    }

    static final class Attempt {
        final Option option;
        final Task task;
        final int start, before;
        int arrived = -1, committed = -1, advanced, lastSwing = -1, looking;
        long aim = -1;
        double closest = Double.POSITIVE_INFINITY;

        Attempt(Offer offer, int tick, ToIntFunction<Item> count) {
            option = offer.option;
            task = option.task(offer.id);
            start = advanced = tick;
            before = option.output == null ? 0 : count.applyAsInt(option.output);
        }

        boolean gained(ToIntFunction<Item> count) {
            return option.output != null && count.applyAsInt(option.output) > before;
        }

        boolean stalled(int tick, double remaining) {
            if (remaining < closest - .25) {
                closest = remaining;
                advanced = tick;
            }
            return tick - advanced > 22;
        }

        TaskReceipt receipt(String result, String evidence, int tick) {
            return new TaskReceipt(task.id(), task.kind().name().toLowerCase(Locale.ROOT),
                task.target(), result, evidence, tick);
        }
    }

    private record Used(Option option, int tick) {}
    private final ArrayDeque<Used> used = new ArrayDeque<>();
    private List<Offer> offers = List.of();
    private Offer selected;
    private int choosingSince = -1;
    private int expires;
    private long serial;
    private int attempts;
    private Task recent;

    // One short safety adjustment per retreat. Losing a tick to a plan,
    // shot or reflex retires it. Reaching the tile alone never proves cover.
    static final class AfterFlight {
        private int flight = -1, last, start, shooter;
        private BlockPos pad;

        void reset() { flight = -1; pad = null; }

        static CombatPlanner.ThreatInfo closing(List<CombatPlanner.ThreatInfo> threats) {
            if (threats.size() != 1) return null;
            var mob = threats.getFirst();
            return mob.kind().isRanged() && !mob.occluded() && !mob.rangedDrawing()
                && !mob.firingLine() && mob.dist() <= 32 ? mob : null;
        }

        BlockPos next(FastSites sites, Vec3d pos, int ended, int tick, CombatPlanner.ThreatInfo mob) {
            if (ended < 0 || tick - ended < 100 || tick - ended >= 300 || mob == null) return null;
            if (ended != flight) {
                pad = sites.shelter(pos, mob);
                if (pad == null) return null;
                flight = ended;
                start = tick;
                shooter = mob.entityId();
            } else if (pad == null || tick != last + 1 || tick - start >= 34 || mob.entityId() != shooter
                    || sites.screened(pos, mob) || !sites.shelteredRoute(pos, pad, mob)) {
                pad = null;
                return null;
            }
            last = tick;
            return sites.step(pad);
        }
    }

    final AfterFlight cover = new AfterFlight();

    // Keep the travel result independently of a subsequent short field
    // action. Neither this context nor a successful survey renews a budget.
    record Route(Task order, TaskReceipt receipt, BlockPos toward) {
        boolean canScout() {
            return order.kind() != TaskKind.EYE || EyeSearch.searching(order) && !"completed".equals(receipt.outcome());
        }
        boolean recover(Item item) {
            return item instanceof BoatItem || item == Items.ENDER_EYE && order.kind() == TaskKind.EYE;
        }
    }

    private Route route;
    Route route(int tick) {
        return route != null && tick - route.receipt.tick() <= 300 ? route : null;
    }

    private boolean partial;
    private int ended;
    private Attempt active;

    Task task() { return active == null ? null : active.task; }
    Attempt current() { return active; }
    boolean needsRanking(int tick) {
        return available() && choosingSince == tick && !rankingOptions().isEmpty();
    }

    private boolean advised;
    boolean advised() { return pending() && advised; }
    boolean pending() { return selected != null; }
    String pendingId() { return selected == null ? null : selected.id; }
    Option pendingOption() { return selected.option; }
    List<Option> offered() { return offers.stream().map(Offer::option).toList(); }
    boolean available() { return active == null && selected == null && attempts < 3; }
    private int reconsiderAt;

    boolean canContinue(int tick) {
        var trip = route(tick);
        return available() && attempts == 0 && tick >= reconsiderAt && offers.isEmpty() && trip != null
            && trip.order == recent && trip.canScout() && !"completed".equals(trip.receipt.outcome())
            && trip.order.kind() != TaskKind.EYE && !LocalObservation.EXITS.equals(trip.order.target());
    }

    // Continue the already requested approach only if there is one
    // useful first step. Never auto-select a look, pickup or resource.
    boolean continueRoute(FastSites sites, Vec3d look, int tick, Predicate<Option> approved) {
        if (!canContinue(tick)) return false;
        var option = sites.departures(route(tick), look, true,
            o -> !o.stationary() && fresh(o, tick) && approved.test(o)).onlyWalk();
        reconsiderAt = tick + 10;
        if (option == null || !permitsCustom(option, tick) || !sites.onwardLive(option)) return false;
        advised = false;
        selected = new Offer("fast-local-" + ++serial, option, tick, tick);
        expires = tick;
        return true;
    }
    Task intent(int tick) { return tick - ended <= 500 ? recent : null; }

    // The adviser cannot interpret a free-form objective. A travel
    // result permits observation and recovery, never a new purchase.
    // Gathering still needs an unmet, unpositioned request.
    boolean permitsCustom(Option option, int tick) {
        if (option.inspection()) return true;
        var trip = route(tick);
        if (option.routeView()) return trip != null && trip.canScout() && java.util.Objects.equals(option.anchor, trip.toward);
        if (option.pickup() && trip != null && trip.recover(option.output)) return true;
        Task job = intent(tick);
        if (!partial || job == null || job.pos() != null) return false;
        return switch (job.kind()) {
            case GATHER_WOOD -> "logs".equals(job.target()) && (option.kind() == job.kind() || option.pickup());
            case MINE_STONE -> "stone".equals(job.target()) && (option.kind() == job.kind() || option.pickup());
            case GATHER_FOOD -> "food".equals(job.target()) && (option.kind() == job.kind() || option.pickup());
            case EXPLORE -> option.view();
            default -> false;
        };
    }

    void reset() {
        cover.reset();
        invalidate();
        active = null;
        used.clear();
        recent = null;
        route = null;
        attempts = reconsiderAt = 0;
    }

    void remember(Task work, TaskReceipt receipt) {
        remember(work, receipt, null);
    }

    void remember(Task work, TaskReceipt receipt, EyeFlight.Leg leg) {
        if (!"model".equals(work.source()) && !"field".equals(work.source())
                || "interrupted".equals(receipt.outcome()) || "replaced".equals(receipt.outcome())) return;
        invalidate();
        boolean completed = "completed".equals(receipt.outcome());
        boolean aborted = switch (receipt.outcome()) {
            case "partial", "blocked", "timeout", "failed" -> true;
            default -> false;
        };
        boolean survey = work.kind() == TaskKind.EXPLORE || work.kind() == TaskKind.EXPLORE_CAVE
            || work.kind() == TaskKind.SEARCH_ROOMS;
        boolean eye = EyeSearch.searching(work) || work.kind() == TaskKind.EYE && "locate".equals(work.target());
        if ((survey || eye) && (aborted || completed) || aborted && work.kind() == TaskKind.NAVIGATE) {
            var toward = completed ? null : leg == null ? work.pos() : BlockPos.ofFloored(leg.x(), 0, leg.z());
            route = new Route(work, receipt, toward);
        } else if (!"field".equals(work.source())) route = null;
        recent = completed ? null : work;
        partial = "partial".equals(receipt.outcome());
        ended = receipt.tick();
        attempts = reconsiderAt = 0;
    }

    // A rename or an empty keep does not buy another probe. Keep the
    // short per-site history even after an independent job settles.
    boolean fresh(Option option, int tick) {
        for (var prior : used) {
            Option old = prior.option;
            // A timeout can expire a missed pickup. It never makes a
            // previously checked sight line new without changed evidence.
            if (option.view() && old.view() && option.survey.equals(old.survey)) return false;
            if (tick - prior.tick > 600) continue;
            if (option.inspection() && old.inspection()) {
                // Opposite edges of a single landing can hide different exits.
                if (option.survey.side() == old.survey.side() && option.stand.getSquaredDistance(old.stand) <= 16)
                    return false;
            } else if (option.view() && old.view() && option.survey.repeats(old.survey)) return false;
            if (!option.view() && !old.view() && (old.site.equals(option.site)
                    || option.entity >= 0 && old.entity == option.entity)) return false;
        }
        return true;
    }

    JsonArray publish(List<Option> choices, int tick) {
        var entries = new JsonArray();
        var next = new ArrayList<Offer>();
        if (available()) for (Option option : choices) {
            if (!fresh(option, tick) || next.stream().anyMatch(o -> o.option.equals(option))) continue;
            Offer prior = offers.stream().filter(o -> o.option.equals(option) && tick - o.last <= AGE)
                .findFirst().orElse(null);
            Offer offer = prior == null ? new Offer("fast-" + ++serial, option, tick, tick)
                : new Offer(prior.id, option, prior.first, tick);
            entries.add(offer.json());
            next.add(offer);
            if (next.size() == LIMIT) break;
        }
        offers = next;
        if (next.isEmpty()) choosingSince = -1;
        else if (choosingSince < 0) choosingSince = tick;
        return entries;
    }

    // Only consult the adviser for an actual choice. Retain all other
    // options locally in case a better site becomes unsafe before use.
    JsonArray rankingOptions() {
        var peers = new JsonArray();
        int best = offers.stream().mapToInt(o -> o.option.rank()).min().orElse(Integer.MAX_VALUE);
        for (var o : offers) if (o.option.rank() == best) peers.add(o.json());
        return peers.size() > 1 ? peers : new JsonArray();
    }

    // Advice can break a tie for a short time. Replacing the list does
    // not restart the clock. A sole useful action needs no round trip.
    boolean selectLocal(int tick, boolean adviser, Predicate<Option> live) {
        if (!available() || offers.isEmpty()) return false;
        int best = Integer.MAX_VALUE;
        Offer chosen = null;
        int ties = 0;
        for (var o : offers) {
            if (tick < o.first || tick - o.last > AGE || !fresh(o.option, tick) || !live.test(o.option)) continue;
            int rank = o.option.rank();
            if (rank < best) {
                best = rank;
                chosen = o;
                ties = 1;
            } else if (rank == best) ties++;
        }
        if (chosen == null || adviser && ties > 1 && tick - choosingSince < 8) return false;
        if (!select(chosen.id, chosen.last, tick)) return false;
        advised = false;
        return true;
    }

    boolean select(String id, int basis, int tick) {
        if (!available()) return false;
        for (var offer : offers) {
            if (offer.id.equals(id)) {
                offers = List.of();
                choosingSince = -1;
                if (basis < 0 || basis > tick || tick - basis > AGE || basis < offer.first || basis > offer.last) return false;
                selected = offer;
                advised = true;
                expires = basis + AGE;
                return true;
            }
        }
        return false;
    }

    Attempt claim(int tick, Predicate<Option> live, ToIntFunction<Item> count) {
        Offer grant = selected;
        selected = null;
        if (grant == null || tick > expires || !live.test(grant.option)) return null;
        used.addLast(new Used(grant.option, tick));
        if (used.size() > 32) used.removeFirst();
        attempts++;
        active = new Attempt(grant, tick, count);
        return active;
    }

    void invalidate() {
        choosingSince = -1;
        offers = List.of();
        selected = null;
    }

    boolean expired(int tick) { return pending() && tick > expires; }

    void supersede() {
        invalidate();
        recent = null;
        route = null;
    }

    void finish() { active = null; }
}
