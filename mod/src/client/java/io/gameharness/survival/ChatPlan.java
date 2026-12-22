package io.gameharness.survival;

import java.util.List;
import java.util.UUID;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import static io.gameharness.survival.TaskRunner.Task;
import static io.gameharness.survival.TaskRunner.TaskKind;

/** A stack entry owns a program. Only the matching foreground receipt can advance it. */
final class ChatPlan {
    final UUID speaker;
    ChatHunt hunt = new ChatHunt();
    final PursuitColumn column = new PursuitColumn();
    private final List<ChatStep> steps;
    private final int[] defeats;
    private int index, failures, preparations;
    private int craftTotal = -1;
    private String pending;
    private boolean preparing;
    private String error;
    int tossed;
    Vec3d lastSeen;
    int seenTick, speakerEntity;
    private int forgottenAt = -1;
    private boolean direct;
    boolean routeNotice;
    SpeakerTrail trail;
    record Sighting(Vec3d pos, int entityId, String dimension, int tick, boolean direct) {
        Sighting(Vec3d pos, int entityId, String dimension, int tick) { this(pos, entityId, dimension, tick, true); }
        boolean usable(String here, int now) { return dimension.equals(here) && now >= tick && now - tick <= 2400; }
    }
    boolean bodyVisible(int tick) { return lastSeen != null && seenTick == tick && direct; }
    boolean recentLabel(int tick) { return lastSeen != null && !direct && tick >= seenTick && tick - seenTick <= 4; }

    ChatPlan(UUID speaker, List<ChatStep> steps) {
        this.speaker = java.util.Objects.requireNonNull(speaker);
        this.steps = List.copyOf(steps);
        if (steps.isEmpty() || steps.size() > 12) throw new IllegalArgumentException("Invalid plan length");
        defeats = new int[steps.size()];
    }

    boolean done() { return index == steps.size(); }
    boolean following(UUID id) {
        return !done() && !failed() && speaker.equals(id) && step().kind().equals("follow");
    }
    boolean onlyFollow() { return steps.size() == 1 && following(speaker); }
    boolean sameHunt(ChatPlan next) {
        return !done() && !failed() && steps.size() == 1 && next.steps.size() == 1
            && speaker.equals(next.speaker) && step().kind().equals("hunt_entity")
            && next.step().kind().equals("hunt_entity") && step().target().equals(next.step().target())
            && step().count() == next.step().count() && java.util.Objects.equals(step().pos(), next.step().pos());
    }

    boolean failed() { return error != null; }
    ChatStep step() { return steps.get(Math.min(index, steps.size() - 1)); }
    String description() {
        return step().description() + (steps.size() > 1 ? " (" + (Math.min(index+1, steps.size())) + "/" + steps.size() + ")" : "");
    }

    /** Local defense may deal with a mixed group in a different order than requested. */
    boolean defeated(String kind) {
        if (failed()) return false;
        for (int i = index; i < steps.size() && steps.get(i).kind().equals("hunt_entity"); i++) {
            var target = steps.get(i);
            if (target.target().equals(kind) && defeats[i] < target.count()) {
                defeats[i]++;
                return true;
            }
        }
        return false;
    }

    int confirmedDefeats() { return done() ? 0 : defeats[index]; }

    String failureCode() { return error; }

    void observe(Sighting seen) {
        if (seen == null || seen.tick() <= forgottenAt) { lastSeen = null; return; }
        direct = seen.direct();
        lastSeen = seen.pos();
        speakerEntity = seen.entityId();
        seenTick = seen.tick();
    }

    void forget() { forgottenAt = seenTick; lastSeen = null; }

    static boolean matches(ItemStack stack, String target) {
        if (stack.isEmpty()) return false;
        return switch (target) {
            case "food" -> Motor.foodScore(stack, false) > 0;
            case "logs" -> stack.isIn(ItemTags.LOGS);
            case "planks" -> stack.isIn(ItemTags.PLANKS);
            default -> Registries.ITEM.getId(stack.getItem()).getPath().equals(target);
        };
    }

    /** Follow the motor's disposable-first slot order, stopping before any promised stack. */
    int availableForClimb(Inventory pack) {
        var slots = new java.util.ArrayList<Integer>();
        for (int i = 0; i < 9; i++)
            if (Motor.isScaffoldItem(pack.getStack(i).getItem())) slots.add(i);
        slots.sort(java.util.Comparator.comparingInt(i -> Motor.scaffoldDisposableRank(pack.getStack(i).getItem())));
        int available = 0;
        for (int slot : slots) {
            var stack = pack.getStack(slot);
            int spare = stack.getCount();
            for (int i = index; i < steps.size(); i++) {
                ChatStep step = steps.get(i);
                if ((step.kind().equals("give") || step.kind().equals("drop")) && matches(stack, step.target()))
                    spare -= step.count() - (i == index ? tossed : 0);
            }
            available += Math.max(0, spare);
            if (spare < stack.getCount()) break;
        }
        return available;
    }

    static int carried(ClientPlayerEntity player, String target) {
        int n = 0;
        for (int i = 0; i < 36; i++) {
            var stack = player.getInventory().getStack(i);
            if (matches(stack, target)) n += stack.getCount();
        }
        return n;
    }

    Task next(ClientPlayerEntity player, String id, boolean table, boolean furnace) {
        if (done() || failed()) return null;
        ChatStep step = step();
        int count = step.count();
        String item = step.target();
        if (step.taskKind() == TaskKind.CRAFT) {
            if (craftTotal < 0) craftTotal = count + craftStock(player, item);
            count = craftTotal;
        }
        Task task = new Task(id, step.taskKind(), item, count, step.pos(), true, "player");
        if (step.kind().equals("give") || step.kind().equals("place_block")) {
            int need = count - tossed;
            if (carried(player, item) < need) {
                Task supply = supply(player, id, item, need);
                if (supply == null) { error = "missing"; return null; }
                task = supply;
            }
        }
        if (step.kind().equals("drop") && carried(player, item) < count - tossed) {
            error = "missing";
            return null;
        }
        var actual = prepare(player, task, table, furnace);
        boolean prerequisite = actual != task || task.kind() != step.taskKind();
        if (prerequisite && ++preparations > 48) { error = "blocked"; return null; }
        expect(id, prerequisite);
        return actual;
    }

    private static int craftStock(ClientPlayerEntity player, String item) {
        var recipe = TaskRunner.parseRecipe(item);
        if (recipe == GuiHands.RecipeId.PLANKS) return GuiHands.countPlanks(player);
        if (recipe == GuiHands.RecipeId.BOAT) return SafeDescent.countBoats(player);
        return GuiHands.countItem(player, Registries.ITEM.get(Identifier.ofVanilla(item)));
    }

    private static Task sub(String id, TaskKind kind, String target, int count) {
        return new Task(id, kind, target, count, null, true, "player");
    }

    private static Task supply(ClientPlayerEntity player, String id, String target, int count) {
        return switch (target) {
            case "food" -> sub(id, TaskKind.GATHER_FOOD, "food", count);
            case "logs" -> sub(id, TaskKind.GATHER_WOOD, target, count);
            case "cobblestone" -> sub(id, TaskKind.MINE_STONE, "stone",
                GuiHands.countStone(player) + count - carried(player, target));
            case "raw_iron" -> sub(id, TaskKind.MINE_ORE, "iron", count);
            case "coal", "diamond" -> sub(id, TaskKind.MINE_ORE, target, count);
            case "iron_ingot" -> sub(id, TaskKind.SMELT, "raw_iron", count);
            default -> TaskRunner.parseRecipe(target) != null ||
                VanillaRecipeCatalog.get().findCraftableRecipe(target, GuiHands.inventoryCounts(player)) != null
                ? sub(id, TaskKind.CRAFT, target, count + craftStock(player, target) - carried(player, target)) : null;
        };
    }

    /** Resolve recipes from current materials, including changes while another request was on top. */
    private static Task prepare(ClientPlayerEntity player, Task task, boolean table, boolean furnace) {
        String id = task.id();
        int tier = TaskRunner.bestPickaxeTier(player);
        int rock = GuiHands.countStone(player);
        for (int depth = 0; depth < 10; depth++) {
            int required = switch (task.kind()) {
                case MINE_STONE -> 1;
                case MINE_ORE -> switch (task.target()) { case "diamond" -> 3; case "iron" -> 2; default -> 1; };
                default -> 0;
            };
            if (required > tier) {
                task = sub(id, TaskKind.CRAFT, tier == 0 && rock < 3 ? "wooden_pickaxe" :
                    tier < 2 ? "stone_pickaxe" : "iron_pickaxe", 1);
                continue;
            }
            if (task.kind() == TaskKind.SMELT && (task.target().equals("raw_iron") || task.target().equals("iron_ingot"))) {
                int need = task.count() - GuiHands.countItem(player, Items.IRON_INGOT);
                if (need <= 0) return task;
                if (GuiHands.countItem(player, Items.RAW_IRON) < need)
                    task = sub(id, TaskKind.MINE_ORE, "iron", need);
                else if (!furnace) task = sub(id, TaskKind.CRAFT, "furnace", 1);
                else if (GuiHands.countFuelUnits(player) < need) task = sub(id, TaskKind.MINE_ORE, "coal", Math.ceilDiv(need, 8));
                else return task;
                continue;
            }
            if (task.kind() != TaskKind.CRAFT) return task;
            var recipe = TaskRunner.parseRecipe(task.target());
            if (recipe == null) return task;
            int batches = Math.ceilDiv(task.count() - craftStock(player, task.target()), recipe.batch);
            if (batches <= 0) return task;
            int iron = TaskPolicy.ingredientCount(recipe.rows, 'i') * batches;
            int stone = TaskPolicy.ingredientCount(recipe.rows, 'r') * batches;
            int diamonds = TaskPolicy.ingredientCount(recipe.rows, 'd') * batches;
            int sticks = TaskPolicy.ingredientCount(recipe.rows, 's') * batches;
            int wood = TaskPolicy.ingredientCount(recipe.rows, 'p') * batches +
                (recipe.needsTable && !table ? 4 : 0) + 2 * Math.ceilDiv(Math.max(0, sticks - GuiHands.countItem(player, Items.STICK)), 4);
            int logs = TaskPolicy.ingredientCount(recipe.rows, 'l') * batches + Math.ceilDiv(Math.max(0, wood - GuiHands.countPlanks(player)), 4);
            if (GuiHands.countLogs(player) < logs) return sub(id, TaskKind.GATHER_WOOD, "logs", logs);
            if (rock < stone) task = sub(id, TaskKind.MINE_STONE, "stone", stone);
            else if (GuiHands.countItem(player, Items.IRON_INGOT) < iron) task = sub(id, TaskKind.SMELT, "raw_iron", iron);
            else if (GuiHands.countItem(player, Items.DIAMOND) < diamonds) task = sub(id, TaskKind.MINE_ORE, "diamond", diamonds);
            else return task;
        }
        return task;
    }

    void expect(String id, boolean prerequisite) { pending = id; preparing = prerequisite; }

    void receipt(String id, String outcome, String detail) {
        if (!id.equals(pending)) return;
        pending = null;
        if ("replaced".equals(outcome)) return;
        if (!"completed".equals(outcome)) {
            if ("partial".equals(outcome) && ++failures < 3) return;
            error = detail;
            return;
        }
        if (!preparing) {
            index++;
            hunt = new ChatHunt();
            tossed = failures = preparations = 0;
            craftTotal = -1;
        }
    }
}
