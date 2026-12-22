package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.Deque;
import java.util.function.Predicate;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;

/** Work that can fit inside a confirmed cook. Never dequeues a
 * successor, pays for it, or infers collection from the clock. */
final class FurnaceWindow {
    private boolean stagedTable, stagedEye;
    private Task surveyed;
    private BlockPos origin;
    private FastWork.Option view;
    private int started, arrived, aligned, nextCheck;

    static Task journey(Deque<Task> orders, Inventory pack) {
        var it = orders.iterator();
        if (!it.hasNext()) return null;
        var next = it.next();
        if (next.kind() == TaskKind.CRAFT && it.hasNext()) next = it.next();
        return switch (next.kind()) {
            case EXPLORE, EXPLORE_CAVE, NAVIGATE -> next;
            case EYE -> {
                var budget = EyeSearch.Search.authorize(next);
                yield budget != null && budget.funded(pack.count(Items.ENDER_EYE)) ? next : null;
            }
            default -> null;
        };
    }

    private static boolean backpackOnly(Inventory pack, Item item) {
        for (int i = 0; i < Math.min(36, pack.size()); i++) {
            if (pack.getStack(i).isOf(item)) return i >= 9;
        }
        return false;
    }

    Item stage(Deque<Task> orders, Inventory pack, int remaining, boolean tableNearby) {
        if (remaining < 100 || orders.isEmpty()) return null;
        var head = orders.getFirst();
        var recipe = head.kind() == TaskKind.CRAFT ? TaskRunner.parseRecipe(head.target()) : null;
        if (!stagedTable && recipe != null && recipe.needsTable && !tableNearby
                && (recipe.output == null || pack.count(recipe.output) < head.count())
                && backpackOnly(pack, Items.CRAFTING_TABLE)) {
            stagedTable = true;
            return Items.CRAFTING_TABLE;
        }
        // The second swap can evict the table that the next job needs.
        // Only stage both when there is a second hotbar vacancy.
        if (recipe != null && recipe.needsTable && !tableNearby) {
            boolean room = false;
            for (int i = 0; i < Math.min(9, pack.size()); i++) room |= pack.getStack(i).isEmpty();
            if (!room) return null;
        }
        var travel = journey(orders, pack);
        if (!stagedEye && travel != null && EyeSearch.searching(travel)
                && backpackOnly(pack, Items.ENDER_EYE)) {
            stagedEye = true;
            return Items.ENDER_EYE;
        }
        return null;
    }

    record Held(WorkstationRecovery furnace, Task craft) {
        boolean due(Task active, Task queued) {
            // Never interrupt a survival action admitted during the handoff.
            return active == null && queued != craft;
        }
    }

    static Held hold(Deque<Task> queue, WorkstationRecovery furnace, Predicate<Task> funded, boolean idleBatch) {
        if (furnace.item != Items.FURNACE || !furnace.fresh()) return null;
        var it = queue.iterator();
        if (!it.hasNext()) return null;
        var craft = it.next();
        if (craft.kind() != TaskKind.CRAFT || craft.pos() != null || craft.count() != 1
                || TaskRunner.parseRecipe(craft.target()) == null) return null;
        if (it.hasNext()) {
            var next = it.next();
            if (next.kind() != TaskKind.SMELT || next.pos() != null && !next.pos().equals(furnace.site)
                    || !funded.test(next)) return null;
        } else if (!idleBatch) return null;
        return new Held(furnace, craft);
    }

    enum Action { WAIT, STEP, LOOK, BACK, RELEASE }
    record Move(Action action, BlockPos target) {}

    boolean out() { return origin != null; }

    boolean mayLook(Task travel, int tick, int remaining) {
        if (travel == null || surveyed != null || tick < nextCheck || remaining < 180 || out()) return false;
        nextCheck = tick + 40;
        return true;
    }

    void start(Task travel, FastWork.Option plan, BlockPos feet, int tick) {
        surveyed = travel;
        view = plan;
        origin = feet.toImmutable();
        started = tick;
        arrived = -1;
        aligned = 0;
    }

    void stop() {
        view = null;
        origin = null;
    }

    Move advance(Task travel, FastSites sites, BlockPos feet, int tick, int remaining, boolean looking) {
        if (!out()) return new Move(Action.WAIT, null);
        boolean stationary = origin.equals(feet);
        if (tick - started > 145 || !stationary && !sites.reaches(origin)) {
            stop();
            return new Move(Action.RELEASE, null);
        }
        if (view != null && (travel != surveyed || tick - started >= 70 || remaining < 90
                || (view.inspection() ? !stationary || sites.revealed(view) : !sites.visibleGap(view)))) view = null;
        if (view != null) {
            if (!feet.equals(view.stand())) return new Move(Action.STEP, sites.step(view.stand()));
            if (arrived < 0) arrived = tick;
            aligned = looking ? aligned + 1 : 0;
            if (aligned < 4 && tick - arrived < 22) return new Move(Action.LOOK, view.focus());
            view = null;
        }
        if (!feet.equals(origin)) return new Move(Action.BACK, sites.step(origin));
        stop();
        return new Move(Action.RELEASE, null);
    }

    BlockPos focus() { return view == null ? null : view.focus(); }
}
