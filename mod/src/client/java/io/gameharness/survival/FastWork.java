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
import net.minecraft.util.math.BlockPos;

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
        BlockPos focus() { return survey.focus(); }
        boolean pickup() { return kind == TaskKind.COLLECT_DROPS; }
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
    private int expires;
    private long serial;
    private int attempts;
    private Task recent;
    private boolean partial;
    private int ended;
    private Attempt active;

    Task task() { return active == null ? null : active.task; }
    Attempt current() { return active; }
    boolean pending() { return selected != null; }
    String pendingId() { return selected == null ? null : selected.id; }
    Option pendingOption() { return selected.option; }
    List<Option> offered() { return offers.stream().map(Offer::option).toList(); }
    boolean available() { return active == null && selected == null && attempts < 3; }
    Task intent(int tick) { return tick - ended <= 500 ? recent : null; }

    // The adviser cannot interpret a free-form objective. Only continue
    // an explicit, unmet, unpositioned request. A recipe is not a request
    // to cut a tree, and hunger alone does not grant a gathering trip.
    boolean permitsCustom(Option option, int tick) {
        if (option.inspection()) return true;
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
        invalidate();
        active = null;
        used.clear();
        recent = null;
        attempts = 0;
    }

    void remember(Task work, TaskReceipt receipt) {
        if (!"model".equals(work.source()) && !"field".equals(work.source())
                || "interrupted".equals(receipt.outcome()) || "replaced".equals(receipt.outcome())) return;
        recent = "completed".equals(receipt.outcome()) ? null : work;
        partial = "partial".equals(receipt.outcome());
        ended = receipt.tick();
        attempts = 0;
    }

    // A rename or an empty keep does not buy another probe. Keep the
    // short per-site history even after an independent job settles.
    boolean fresh(Option option, int tick) {
        for (var prior : used) {
            if (tick - prior.tick > 600) continue;
            Option old = prior.option;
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
        return entries;
    }

    boolean select(String id, int basis, int tick) {
        if (!available()) return false;
        for (var offer : offers) {
            if (offer.id.equals(id)) {
                offers = List.of();
                if (basis < 0 || basis > tick || tick - basis > AGE || basis < offer.first || basis > offer.last) return false;
                selected = offer;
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
        offers = List.of();
        selected = null;
    }

    boolean expired(int tick) { return pending() && tick > expires; }

    void supersede() {
        invalidate();
        recent = null;
    }

    void finish() { active = null; }
}
