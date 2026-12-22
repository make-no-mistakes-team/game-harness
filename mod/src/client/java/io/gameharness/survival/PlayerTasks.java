package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.UUID;
import java.util.function.ToIntFunction;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Items;
import net.minecraft.world.World;

/** Player requests interrupt the previous objective. Only the active request earns new pickups. */
final class PlayerTasks {
    enum Job {
        LOGS, STONE, WOODEN_PICKAXE, STONE_PICKAXE, IRON_PICKAXE, DIAMOND, DIAMOND_PICKAXE, NETHER_PORTAL;

        String id() { return name().toLowerCase(Locale.ROOT); }
        boolean counted() { return this == LOGS || this == STONE; }
        static Job named(String id) {
            for (Job job : values()) if (job.id().equals(id)) return job;
            return null;
        }
        static boolean sessionGoal(String id) {
            Job job = named(id);
            return job != null && !job.counted();
        }

        int measure(ClientPlayerEntity player) {
            return switch (this) {
                case LOGS -> GuiHands.countLogs(player);
                case STONE -> GuiHands.countStone(player);
                case WOODEN_PICKAXE -> GuiHands.countItem(player, Items.WOODEN_PICKAXE);
                case STONE_PICKAXE -> GuiHands.countItem(player, Items.STONE_PICKAXE);
                case IRON_PICKAXE -> GuiHands.countItem(player, Items.IRON_PICKAXE);
                case DIAMOND -> GuiHands.countItem(player, Items.DIAMOND);
                case DIAMOND_PICKAXE -> GuiHands.countItem(player, Items.DIAMOND_PICKAXE);
                case NETHER_PORTAL -> World.NETHER.equals(player.getWorld().getRegistryKey()) ? 1 : 0;
            };
        }
    }

    enum After { RESUME, MAIN, STOP }

    record Request(Job job, int count, After after, UUID speaker, ChatPlan plan, String onComplete) {
        Request {
            if (after == null || speaker == null || plan != null && !plan.speaker.equals(speaker)
                    || (job == null) == (plan == null) || count < 1 || count > (job != null && job.counted() ? 64 : 1))
                throw new IllegalArgumentException("Invalid player task");
        }
        boolean stopAfter() { return after == After.STOP; }
        int measure(ToIntFunction<Job> inventory) { return job == null ? 0 : inventory.applyAsInt(job); }
        String objective() { return job == null ? "player_request" : job.id(); }
        String description() { return plan == null ? job.id() + " x" + count : plan.description(); }
        boolean ownedBy(UUID id) { return speaker.equals(id); }
    }

    /** Allow a full gathering interval after real progress. Dropping and reclaiming the
     * same items or walking in circles must not keep an order alive indefinitely. */
    static final class CollectionProgress {
        private TaskRunner.Task task;
        private int highest, lastGain;

        int lastGain(TaskRunner.Task current, int stock, int elapsed) {
            if (task != current) {
                task = current;
                highest = stock;
                lastGain = 0;
            } else if (stock > highest) {
                highest = stock;
                lastGain = elapsed;
            }
            return lastGain;
        }
    }

    static final class Work {
        final Request request;
        private int pickupsLeft;
        private int blocksLeft;
        private int previous;

        Work(Request request, int initial) {
            this.request = request;
            pickupsLeft = blocksLeft = request.count();
            previous = initial;
        }
        int inventoryTarget() { return previous + Math.max(pickupsLeft, blocksLeft); }
        boolean observe(int amount) {
            if (request.plan() != null) return request.plan().done();
            if (!request.job().counted()) return amount > 0;
            pickupsLeft -= Math.min(pickupsLeft, Math.max(0, amount - previous));
            previous = amount;
            return pickupsLeft == 0 && blocksLeft == 0;
        }
    }

    private final ArrayDeque<Work> stack = new ArrayDeque<>();
    private int revision;
    int revision() { return revision; }
    Work active() { return stack.peek(); }

    /** A restated milestone still owns its reply and continuation, but needs no separate executor. */
    Work overrideFor(String baseGoal) {
        Work work = active();
        if (work == null) return null;
        Job job = work.request.job();
        return job != null && !job.counted() && job.id().equals(baseGoal) ? null : work;
    }

    void mined(Job resource) {
        Work work = active();
        if (work != null && work.request.job() == resource && work.blocksLeft > 0) work.blocksLeft--;
    }

    boolean replaceCurrent(Request request, ToIntFunction<Job> inventory) {
        if (active() == null || !active().request.ownedBy(request.speaker())) return false;
        Work replacement = new Work(request, request.measure(inventory));
        stack.pop();
        stack.push(replacement);
        revision++;
        return true;
    }

    boolean add(Request request, ToIntFunction<Job> inventory) {
        Work active = active();
        // Repeating a standing follow request must not bury the main goal under duplicate orders.
        if (active != null && request.plan() != null && request.plan().onlyFollow()
                && active.request.plan() != null && active.request.plan().following(request.plan().speaker)) return true;
        // A follow-up direction refines the same hunt. Do not silently schedule a second kill.
        if (active != null && request.plan() != null && active.request.plan() != null
                && active.request.after() == request.after() && active.request.plan().sameHunt(request.plan())) return true;
        if (stack.size() >= 8) return false;
        if (active != null) active.observe(active.request.measure(inventory));
        stack.push(new Work(request, request.measure(inventory)));
        revision++;
        return true;
    }

    Request complete(ToIntFunction<Job> inventory, boolean safeToSwitch) {
        Work work = active();
        if (work == null || !work.observe(work.request.measure(inventory)) || !safeToSwitch) return null;
        if (work.request.after() != After.RESUME) stack.clear();
        else pop(inventory);
        revision++;
        return work.request;
    }

    private void pop(ToIntFunction<Job> inventory) {
        stack.pop();
        Work next = active();
        if (next != null) next.previous = next.request.measure(inventory);
    }

    void cancel(ToIntFunction<Job> inventory) {
        if (!stack.isEmpty()) { pop(inventory); revision++; }
    }
    void forgetHunts() {
        for (var entry : stack) {
            var plan = entry.request.plan();
            if (plan != null) plan.hunt = new ChatHunt();
        }
    }

    void clear() {
        if (!stack.isEmpty()) { stack.clear(); revision++; }
    }
}
