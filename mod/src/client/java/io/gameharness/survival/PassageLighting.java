package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** Recheck the actual torch cell after a click. A held item gives no light. */
final class PassageLighting {
    private BlockPos issued;
    private int issuedAt, nextAttempt, aimTicks;
    private int offeredAt = -1, available;
    private Pathfinder.Step reclaim;
    private BlockPos lastLight;
    private BlockState placedLight;
    private int cutsAtPlacement, collectingSince = -1, before;
    private BehaviorTracer tracer;

    void attachTracer(BehaviorTracer tracer) { this.tracer = tracer; }

    enum Pickup { NONE, BREAK, WAIT, COLLECTED }

    static boolean dark(int sky, int block) {
        // A wall torch usually gives 13 at our feet. At seven there is
        // still light for one more tread before relighting the work face.
        return sky <= 3 && block <= 6;
    }

    static boolean supplyWindow(Task work, int sky, int block) {
        return tunnel(work) && sky <= 3 && block <= 10
            || work != null && (work.kind() == TaskKind.NAVIGATE
                || work.kind() == TaskKind.EXPLORE && !"inspect".equals(work.target())) && dark(sky, block);
    }

    static boolean lightRoute(Task work, int sky, int block) {
        if (work != null && work.kind() == TaskKind.GATHER_BLOCK && work.target() != null
                && "torch".equals(VanillaRecipeCatalog.stripNamespace(work.target()))) return false;
        return supplyWindow(work, sky, block) || work != null && dark(sky, block)
            && (work.kind() == TaskKind.GATHER_WOOD || work.kind() == TaskKind.GATHER_FOOD);
    }

    static boolean miningFace(Task work) {
        return work != null && switch (work.kind()) {
            case MINE_ORE, MINE_STONE, GATHER_BLOCK -> true;
            default -> false;
        };
    }

    static boolean optionalFurnace(Task work) {
        return work != null && work.kind() == TaskKind.SMELT && "local".equals(work.source())
            && "charcoal".equals(work.target()) && work.pos() == null;
    }

    enum Site { LAND, CLEAR, BLOCKED }

    // Collecting a high table drop can finish at the apex of a jump.
    // Check clearance at the landing, never from that transient feet cell.
    static Site checkSite(boolean grounded, boolean wet, int activeTicks, BooleanSupplier leavesExit) {
        if (wet) return Site.BLOCKED;
        if (!grounded) return activeTicks < 16 ? Site.LAND : Site.BLOCKED;
        return leavesExit.getAsBoolean() ? Site.CLEAR : Site.BLOCKED;
    }

    /** A torch in the offhand cannot be staged by the main-inventory swap. */
    static int carried(Inventory pack) {
        int count = 0;
        for (int i = 0; i < Math.min(36, pack.size()); i++) {
            var stack = pack.getStack(i);
            if (stack.isOf(Items.TORCH)) count += stack.getCount();
        }
        return count;
    }

    static boolean canStage(PlayerInventory pack, PlayerScreenHandler screen) {
        return canStage(pack, screen, 0);
    }

    static boolean canStage(PlayerInventory pack, PlayerScreenHandler screen, int placements) {
        var swap = GuiHands.InventorySwap.find(screen, pack, stack -> stack.isOf(Items.TORCH), false,
            slot -> canFree(slot, placements));
        return swap != null && swap.source() != swap.target();
    }

    /** A second stack can have fewer blocks than the remaining climb. */
    static boolean canFree(Slot target, int placements) {
        var displaced = target.getStack();
        if (displaced.isDamageable() || displaced.isOf(Items.WATER_BUCKET)) return false;
        if (!Motor.isScaffoldItem(displaced.getItem())) return true;
        int left = 0;
        for (int i = 0; i < 9; i++) {
            var stack = target.inventory.getStack(i);
            if (i != target.getIndex() && Motor.isNonFlammableScaffoldItem(stack.getItem())) left += stack.getCount();
        }
        return left >= Math.max(1, placements);
    }

    static int spare(int torches, Iterable<Task> queued) {
        for (Task next : queued) {
            if (next.target() == null || !"torch".equals(VanillaRecipeCatalog.stripNamespace(next.target()))) continue;
            switch (next.kind()) {
                case CRAFT, GATHER_BLOCK -> { return 0; }
                case PLACE_BLOCK, USE_ITEM -> torches -= Math.max(1, next.count());
                default -> { }
            }
        }
        return Math.max(0, torches);
    }

    /** Only the current handoff can spend stock. A combat, menu or plan
     * transition may run the same route without renewing that permission. */
    void offer(int tick, int torches) {
        offeredAt = tick;
        available = torches;
    }

    boolean canPlace(int tick, BlockPos feet) {
        return tick == offeredAt && available > 0 && ready(tick) && reclaim == null
            && (lastLight == null || lastLight.getManhattanDistance(feet) >= 4);
    }

    record Mount(BlockPos cell, Direction face, Pathfinder.Step reclaim) {
        BlockPos support() { return cell.offset(face.getOpposite()); }
    }

    static boolean support(BlockState state, BlockPos pos) {
        return Perception.isSolidSupport(state) && !Pathfinder.protectedBlock(state)
            && !(state.getBlock() instanceof FallingBlock) && !HeldMining.needsHarvest(state)
            && !SurvivalReflexes.isInteractiveBlockForUse(state) && state.isFullCube(EmptyBlockView.INSTANCE, pos);
    }

    /** Stay off the scaffold and the upcoming cuts. Prefer a shelf beside
     * a shaft, or a head-height wall beside a stair. Check the ray at use. */
    static Mount mount(BlockPos feet, Vec3d eye, float yaw, Pathfinder.Step step, Pathfinder.Step next,
                       Function<BlockPos, BlockState> seen) {
        boolean pillar = step != null && step.kind() == Pathfinder.MoveKind.PILLAR;
        if (step != null && (!step.from().equals(feet) || step.kind() == Pathfinder.MoveKind.DIG_DOWN
                || !pillar && !step.toPlace().isEmpty() || pillar && step.toBreak().isEmpty())) return null;
        if (!Perception.isSolidSupport(seen.apply(feet.down()))) return null;
        BlockPos head = feet.up();
        if (step != null && !step.toBreak().isEmpty()
                && seen.apply(head) != null && seen.apply(head).isAir()) {
            var travel = pillar ? next : step;
            boolean stacked = pillar && next != null && next.toPlace().contains(head);
            Mount best = null;
            double score = Double.NEGATIVE_INFINITY;
            double radians = Math.toRadians(yaw);
            for (Direction side : Direction.Type.HORIZONTAL) {
                int dx = side.getOffsetX(), dz = side.getOffsetZ();
                if (travel != null && ((travel.to().getX() - feet.getX()) * dx
                        + (travel.to().getZ() - feet.getZ()) * dz) != 0) continue;
                var wall = head.offset(side);
                var state = seen.apply(wall);
                if (state == null || step.toBreak().contains(wall) || next != null && next.toBreak().contains(wall))
                    continue;
                double facing = dz * Math.cos(radians) - dx * Math.sin(radians);
                Mount candidate;
                if (state.isAir() && support(seen.apply(wall.down()), wall.down())) {
                    if (next != null && (next.toBreak().contains(wall.down()) || next.toPlace().contains(wall))) continue;
                    candidate = new Mount(wall, Direction.UP, null);
                    if (pillar) facing += 3;
                } else {
                    // Keep the torch outline out of the player's eye and the pick's path.
                    double offset = (eye.x - feet.getX() - .5) * dx + (eye.z - feet.getZ() - .5) * dz;
                    if (offset > .1 || !support(state, wall) || stacked && (next.kind() != Pathfinder.MoveKind.PILLAR
                            || next.toBreak().isEmpty())) continue;
                    candidate = new Mount(head, side.getOpposite(), stacked ? next : null);
                }
                if (facing > score) {
                    best = candidate;
                    score = facing;
                }
            }
            if (best != null) return best;
        }
        return !pillar && support(seen.apply(feet.down()), feet.down()) ? new Mount(feet, Direction.UP, null) : null;
    }

    static boolean undergroundRoute(Task task) {
        return ResourceExpedition.directed(task) && task.target().startsWith("seek:underground:");
    }

    static int descent(Task work, int feetY) {
        if (work == null) return 0;
        int target = switch (work.kind()) {
            case DIG_DOWN -> work.pos() == null ? work.count() : work.pos().getY();
            case EXPLORE_CAVE -> work.count() == 0 ? feetY : work.count();
            default -> feetY;
        };
        return Math.max(0, feetY - target);
    }

    static boolean rockAhead(Pathfinder.Plan plan, BlockPos feet, Function<BlockPos, BlockState> seen) {
        return plan != null && plan.steps().stream().anyMatch(step -> step.from().getSquaredDistance(feet) <= 4
            && step.toBreak().stream().anyMatch(cut -> WaypointTools.rock(seen.apply(cut))));
    }

    record Stop(TaskKind kind, String target, int count, BlockPos site) {}

    /** One optional local lead per departure. Neither a failed tree nor
     * a short vein is permission to look for more material farther away. */
    static final class Departure {
        private Task trip;
        private BlockPos from;
        private int started;

        void reset() { trip = null; from = null; }

        boolean eligible(Task work, boolean model, BlockPos feet, int tick) {
            return !model && work != null && "local".equals(work.source()) && descent(work, feet.getY()) > 32
                && (from == null || tick - started >= 1200 && feet.getSquaredDistance(from) > 16 * 16);
        }

        Task begin(Task job, BlockPos feet, int tick) {
            trip = job;
            from = feet.toImmutable();
            started = tick;
            return job;
        }

        boolean active(Task job) { return trip != null && trip == job; }

        boolean due(BlockPos feet, int tick) {
            return tick - started >= 400 || feet.getSquaredDistance(from) > 10 * 10;
        }
    }

    /** Reprice at each boundary. No credit for the contents of a closed
     * furnace, a future pickup, or tools and offhand stacks as fuel. */
    static final class Supply {
        private static final FurnaceBatch COLD = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        private int logs, planks, sticks, coal, minedCoal, stone, ironIngots, goldIngots;
        private int logStacks, plankStacks;
        private boolean furnace, table;
        private int picks;

        Supply(Inventory pack, ToIntFunction<ItemStack> burn) {
            for (int i = 0; i < Math.min(36, pack.size()); i++) {
                var stack = pack.getStack(i);
                if (stack.isEmpty()) continue;
                int count = stack.getCount();
                if (stack.isOf(Items.FURNACE)) furnace = true;
                else if (stack.isOf(Items.CRAFTING_TABLE)) table = true;
                else if (stack.isOf(Items.IRON_INGOT)) ironIngots += count;
                else if (stack.isOf(Items.GOLD_INGOT)) goldIngots += count;
                else if (stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE)
                        || stack.isOf(Items.BLACKSTONE)) stone += count;
                else if (TaskRunner.pickaxeTier(stack.getItem()) >= 2 && stack.getMaxDamage() - stack.getDamage() > 8) picks++;
                else if (stack.isOf(Items.STICK)) sticks += count;
                else if (stack.isOf(Items.COAL) || stack.isOf(Items.CHARCOAL)) {
                    coal += count;
                    if (stack.isOf(Items.COAL)) minedCoal += count;
                } else if (stack.isIn(ItemTags.LOGS) && burn.applyAsInt(stack) >= FurnaceBatch.PLANK_TICKS) {
                    logs += count;
                    logStacks++;
                } else if (stack.isIn(ItemTags.PLANKS) && burn.applyAsInt(stack) >= FurnaceBatch.PLANK_TICKS) {
                    planks += count;
                    plankStacks++;
                }
            }
        }

        Stop nearby(int levels, int torches, Supplier<BlockPos> deposit, Supplier<BlockPos> trunk) {
            // Four treads per torch. Estimate up to eight batches, including
            // two pick repairs and a log's worth of wood for the return.
            int batches = Math.clamp(Math.ceilDiv(levels - 4 * torches, 16), 0, 8);
            int shortage = Math.max(0, batches - coal);
            int sticksNeeded = Math.max(0, batches + 4 - sticks);
            int wood = 4 + 2 * Math.ceilDiv(sticksNeeded, 4);
            int cooks = furnace ? shortage : 0;
            int logsNeeded = cooks + Math.ceilDiv(Math.max(0, wood + Math.ceilDiv(2 * cooks, 3) - planks), 4);
            if (logs >= logsNeeded && (shortage == 0 || furnace)) return null;
            if (shortage > 0 && picks > 0 && 4 * logs + planks >= wood) {
                var ore = deposit.get();
                if (ore != null) return new Stop(TaskKind.MINE_ORE, "coal", minedCoal + shortage, ore);
            }
            if (logs >= logsNeeded) return null;
            var log = trunk.get();
            return log == null ? null : new Stop(TaskKind.GATHER_BLOCK, "logs", Math.min(logs + 6, logsNeeded), log);
        }

        int charcoal(Task work, int feetY, Iterable<Task> queued) {
            return charcoal(work, feetY, queued, 0);
        }

        int charcoal(Task work, int feetY, Iterable<Task> queued, int tunnelLeft) {
            if (coal != 0) return 0;
            int levels = descent(work, feetY);
            if (!furnace && (levels < 16 || !canSpareFurnace(queued))) return 0;
            // A plain bearing started underground can become a real tunnel.
            // Only budget a short run of light, never the entire expedition.
            if (tunnelLeft >= 12 && ResourceExpedition.directed(work) && table && picks > 0) {
                for (int n = Math.min(tunnelLeft >= 48 ? 2 : 1, logs); n > 0; n--) {
                    if (funded(n, n, TaskPolicy.RETURN_PLANKS, queued)) return n;
                }
                return 0;
            }
            // Four torches cover about sixteen stair treads. Two planks in
            // one stack can cook three logs. Never count unrelated residual
            // heat, or consume an input needed to craft the fuel itself.
            if (table && picks > 0 && (levels > 0 || undergroundRoute(work))) {
                int wanted = levels > 32 ? 3 : levels > 16 ? 2 : 1;
                for (int n = Math.min(wanted, logs); n > 0; n--) {
                    int reserve = picks > 1 ? 2 : 3;
                    if (funded(n, n, reserve, queued)) return n;
                }
            }
            int max = TaskPolicy.lightingBatch(work, logs, planks, sticks);
            for (int n = max; n > 0; n--) {
                if (funded(n, n, TaskPolicy.RETURN_PLANKS, queued)) return n;
            }
            return 0;
        }

        // The usual smelt prerequisite can make a furnace from this pack.
        // Do not start a quarry, spend the next pick or consume a requested
        // stack of building material for an optional lighting stop.
        private boolean canSpareFurnace(Iterable<Task> queued) {
            if (!table || picks == 0) return false;
            int spare = stone - 8 - 3;
            for (var order : queued) {
                if (order.kind() == TaskKind.MINE_STONE || order.kind() == TaskKind.GATHER_BLOCK
                        || order.kind() == TaskKind.PLACE_BLOCK) return false;
                if (order.kind() != TaskKind.CRAFT) continue;
                var recipe = TaskRunner.parseRecipe(order.target());
                if (recipe == null) return false;
                spare -= TaskPolicy.ingredientCount(recipe.rows, 'r') * Math.ceilDiv(Math.max(1, order.count()), recipe.batch);
            }
            return spare >= 0;
        }

        int torches(int carried, Iterable<Task> queued) {
            int max = batches(carried, coal, sticks, planks, logs);
            for (int n = max; n > 0; n--) {
                if (funded(n, 0, 0, queued)) return n;
            }
            return 0;
        }

        private boolean funded(int batches, int charcoal, int reserve, Iterable<Task> queued) {
            int burn = 0;
            if (charcoal > 0) {
                var load = COLD.plan(charcoal, logs, planks + (logs > charcoal ? 4 : 0), FurnaceBatch.PLANK_TICKS);
                if (load == null || load.input() < charcoal) return false;
                // Different log or plank stacks may require separate loads.
                // Price a whole plank per cook when the stack is uncertain.
                burn = logStacks > 1 || plankStacks > 1 ? charcoal : load.fuel();
            }
            int wood = (logs - charcoal) * 4 + planks - burn;
            int handles = batches + 2; // Keep a replacement pick feasible.
            int fuel = coal + charcoal - batches;
            int iron = ironIngots;
            int gold = goldIngots;
            // If the fire leaves no planks, the fuel helper cuts another
            // log before cooking. Only promise a compatible stack once.
            int stack = planks == burn && logStacks == 1 && logs > charcoal ? 4
                : plankStacks == 1 ? Math.max(0, planks - burn) : 0;
            for (Task next : queued) {
                int count = Math.max(1, next.count());
                if (next.target() != null && (next.kind() == TaskKind.MINE_ORE || next.kind() == TaskKind.GATHER_BLOCK)) {
                    String item = VanillaRecipeCatalog.stripNamespace(next.target());
                    if ("torch".equals(item) || "coal".equals(item) && minedCoal - batches < count) return false;
                    if ("stick".equals(item)) handles += count;
                }
                if (next.kind() == TaskKind.CRAFT) {
                    var recipe = TaskRunner.parseRecipe(next.target());
                    // The dynamic catalog and boats choose specific species
                    // or ingredients. A wood total cannot authorize that spend.
                    if (recipe == null || recipe == GuiHands.RecipeId.TORCH || recipe == GuiHands.RecipeId.BOAT)
                        return false;
                    int times = Math.ceilDiv(count, recipe.batch);
                    handles += TaskPolicy.ingredientCount(recipe.rows, 's') * times;
                    int cost = recipe == GuiHands.RecipeId.PLANKS ? count : TaskPolicy.ingredientCount(recipe.rows, 'p') * times;
                    wood -= cost;
                    stack = Math.max(0, stack - cost);
                    if (recipe.needsTable && !table) reserve = Math.max(reserve, 4);
                    // Queued metal crafts auto-smelt missing ingots locally; protect their smelting fuel too.
                    int smeltNeed = 0;
                    int ironNeed = TaskPolicy.ingredientCount(recipe.rows, 'i') * times;
                    if (ironNeed > 0) {
                        smeltNeed += Math.max(0, ironNeed - iron);
                        iron = Math.max(0, iron - ironNeed);
                    }
                    int goldNeed = TaskPolicy.ingredientCount(recipe.rows, 'g') * times;
                    if (goldNeed > 0) {
                        smeltNeed += Math.max(0, goldNeed - gold);
                        gold = Math.max(0, gold - goldNeed);
                    }
                    if (smeltNeed > 0) {
                        int units = Math.min(fuel, Math.ceilDiv(smeltNeed, 8));
                        fuel -= units;
                        int missing = smeltNeed - units * 8;
                        if (missing > 0) {
                            var load = COLD.plan(missing, missing, stack, FurnaceBatch.PLANK_TICKS);
                            int smeltCost = load != null && load.input() == missing ? load.fuel() : missing;
                            stack = Math.max(0, stack - smeltCost);
                            wood -= smeltCost;
                        }
                    }
                }
                if (next.kind() != TaskKind.SMELT) continue;
                String item = FoodRecovery.target(next);
                if (item.equals("charcoal") || TrunkAccess.exact(item)) return false;
                if ("iron_ingot".equals(item) || "raw_iron".equals(item)) iron += count;
                else if ("gold_ingot".equals(item) || "raw_gold".equals(item)) gold += count;
                int units = Math.min(fuel, Math.ceilDiv(count, 8));
                fuel -= units;
                int missing = count - units * 8;
                if (missing <= 0) continue;
                // A fresh stack of four planks can supply six cooks. Never
                // pool half-cooks across separate loads or wood species.
                var load = COLD.plan(missing, missing, stack, FurnaceBatch.PLANK_TICKS);
                int cost = load != null && load.input() == missing && !TaskRunner.isMeatSmeltTarget(item)
                    ? load.fuel() : missing;
                stack = Math.max(0, stack - cost);
                wood -= cost;
                reserve = Math.max(reserve, TaskPolicy.RETURN_PLANKS);
            }
            int sticksNeeded = Math.max(0, handles - sticks);
            return wood >= reserve + 2 * Math.ceilDiv(sticksNeeded, 4);
        }
    }

    BlockPos pending() { return issued; }

    boolean observe(BlockState state, int tick) {
        if (issued == null) return false;
        if (state.isOf(Blocks.TORCH) || state.isOf(Blocks.WALL_TORCH)) {
            lastLight = issued;
            placedLight = state;
            issued = null;
            nextAttempt = tick + 12;
            return true;
        }
        if (tick - issuedAt >= 8) {
            issued = null;
            release();
        }
        return false;
    }

    boolean ready(int tick) { return issued == null && tick >= nextAttempt; }

    void attempt(BlockPos feet, int tick, boolean clicked) {
        attempt(new Mount(feet, Direction.UP, null), tick, clicked, 0);
    }

    void attempt(Mount mount, int tick, boolean clicked, int cuts) {
        if (clicked) {
            issued = mount.cell().toImmutable();
            issuedAt = tick;
            reclaim = mount.reclaim();
            cutsAtPlacement = cuts;
            aimTicks = 0;
        } else if (++aimTicks >= 14) {
            aimTicks = 0;
            nextAttempt = tick + 20;
        }
    }

    boolean working() { return reclaim != null; }

    boolean clearing(Pathfinder.Step step) { return reclaim != null && reclaim == step; }

    boolean owns(Pathfinder.Step step, BlockPos feet, BlockState live) {
        return clearing(step) && feet.equals(lastLight) && live == placedLight && live != null;
    }

    /** Called after the last solid cut, before leaving this footing. Vanilla
     * delays pickups ten ticks. Neither predicted air nor a swing is a gain. */
    Pickup pickup(Pathfinder.Step step, BlockPos feet, BlockState live, int carried, int tick, int cuts) {
        if (!clearing(step) || !feet.equals(lastLight) || cuts - cutsAtPlacement < 2
                || collectingSince >= 0 && tick - collectingSince >= 22) {
            release();
            return Pickup.NONE;
        }
        if (owns(step, feet, live)) {
            if (collectingSince < 0) collectingSince = tick;
            before = carried;
            return Pickup.BREAK;
        }
        if (!live.isAir() || collectingSince < 0) {
            release();
            return Pickup.NONE;
        }
        if (carried <= before) return Pickup.WAIT;
        if (tracer != null) tracer.event("torch_collected", "pos", feet.toShortString(), "carried", carried);
        release();
        return Pickup.COLLECTED;
    }

    void release() {
        reclaim = null;
        placedLight = null;
        collectingSince = -1;
    }

    void reset() {
        release();
        offeredAt = -1;
        lastLight = null;
        issued = null;
        aimTicks = nextAttempt = 0;
    }

    static boolean tunnel(Task work) {
        return work != null && switch (work.kind()) {
            case DIG_DOWN, EXPLORE_CAVE, MINE_ORE, MINE_STONE, GATHER_BLOCK -> true;
            default -> undergroundRoute(work);
        };
    }

    static int batches(int torches, int fuel, int sticks, int planks, int logs) {
        if (torches > 2 || fuel <= 0) return 0;
        int handles = sticks + (planks / 2 + logs * 2) * 4;
        return Math.max(0, Math.min(2, Math.min(handles - 2, fuel)));
    }

    static boolean needsSpare(Task task, int feetY, Inventory inventory, Iterable<Task> queued, int stone) {
        if (descent(task, feetY) < 6 && !undergroundRoute(task)) return false;
        int uses = 0;
        for (int i = 0; i < Math.min(36, inventory.size()); i++) {
            ItemStack tool = inventory.getStack(i);
            if (TaskRunner.pickaxeTier(tool.getItem()) < 2) continue;
            uses += tool.getMaxDamage() - tool.getDamage();
            if (uses > 8) return false;
        }
        if (uses == 0 && !undergroundRoute(task) || inventory.count(Items.CRAFTING_TABLE) == 0) return false;
        int reserve = 0;
        for (Task next : queued) {
            switch (next.kind()) {
                case MINE_STONE -> reserve = Math.max(reserve, next.count());
                case DIG_DOWN, EXPLORE_CAVE, MINE_ORE -> { }
                default -> { return false; }
            }
        }
        return stone - reserve >= 3;
    }
}
