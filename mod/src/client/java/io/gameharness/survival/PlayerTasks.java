package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.function.ToIntFunction;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Items;
import net.minecraft.world.World;

/** Player requests interrupt the previous objective. Only the active request earns new pickups. */
final class PlayerTasks {
    enum Job {
        LOGS("logs", "брёвна"), STONE("cobblestone", "булыжник"),
        WOODEN_PICKAXE("a wooden pickaxe", "деревянная кирка"), STONE_PICKAXE("a stone pickaxe", "каменная кирка"),
        IRON_PICKAXE("an iron pickaxe", "железная кирка"), DIAMOND("a diamond", "алмаз"),
        DIAMOND_PICKAXE("a diamond pickaxe", "алмазная кирка"), NETHER_PORTAL("entering the Nether", "вход в Незер");

        final String en, ru;
        Job(String en, String ru) { this.en = en; this.ru = ru; }
        String id() { return name().toLowerCase(Locale.ROOT); }
        String label(boolean russian) { return russian ? ru : en; }
        boolean counted() { return this == LOGS || this == STONE; }
        static Job named(String id) {
            for (Job job : values()) if (job.id().equals(id)) return job;
            return null;
        }
        static boolean sessionGoal(String id) {
            Job job = named(id);
            return job != null && !job.counted();
        }

        static String sessionLabel(String id, boolean russian) {
            Job job = named(id);
            if (job != null && !job.counted()) return job.label(russian);
            return russian ? "цель из GameHarness" : "the GameHarness objective";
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

    record Request(Job job, int count, boolean stopAfter, boolean russian) {
        Request {
            if (job == null || count < 1 || count > (job.counted() ? 64 : 1))
                throw new IllegalArgumentException("Invalid player task");
        }
        String label(boolean ru) {
            return job.counted() ? job.label(ru) + " × " + count : job.label(ru);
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

    void mined(Job resource) {
        Work work = active();
        if (work != null && work.request.job() == resource && work.blocksLeft > 0) work.blocksLeft--;
    }

    boolean add(Request request, ToIntFunction<Job> inventory) {
        if (stack.size() >= 8) return false;
        Work active = active();
        if (active != null) active.observe(inventory.applyAsInt(active.request.job()));
        stack.push(new Work(request, inventory.applyAsInt(request.job())));
        revision++;
        return true;
    }

    Request complete(ToIntFunction<Job> inventory, boolean safeToSwitch) {
        Work work = active();
        if (work == null || !work.observe(inventory.applyAsInt(work.request.job())) || !safeToSwitch) return null;
        if (work.request.stopAfter()) stack.clear();
        else pop(inventory);
        revision++;
        return work.request;
    }

    private void pop(ToIntFunction<Job> inventory) {
        stack.pop();
        Work next = active();
        if (next != null) next.previous = inventory.applyAsInt(next.request.job());
    }

    void cancel(ToIntFunction<Job> inventory) {
        if (!stack.isEmpty()) { pop(inventory); revision++; }
    }
    void clear() {
        if (!stack.isEmpty()) { stack.clear(); revision++; }
    }
}
