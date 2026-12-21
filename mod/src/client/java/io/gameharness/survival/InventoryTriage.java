package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ArmorItem;
import net.minecraft.item.AxeItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.PickaxeItem;
import net.minecraft.item.ShovelItem;
import net.minecraft.item.SwordItem;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.slot.Slot;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** Keep a working inventory, not a quarry's entire output. Only known clutter can be discarded. */
final class InventoryTriage {
    record SlotInfo(
        int invIndex,
        String itemPath,
        int count,
        boolean protectedItem,
        boolean isFood,
        boolean isScaffold
    ) {}

    private record RankedCandidate(int invIndex, String itemPath, boolean bulk, int priority, int count) {}

    record Discard(int index, ItemStack expected) {
        Discard beforePreview(PlayerInventory pack, Stock stock) {
            // Opening a throw lane can add rock to the selected stack.
            // Reprice it once, before aiming. The actual click still needs
            // an exact stack match and a second check of reserved supplies.
            var live = pack.getStack(index);
            if (!ItemStack.areItemsAndComponentsEqual(expected, live) || live.getCount() < expected.getCount()
                    || !stillDisposable(pack, stock, index)) return null;
            return new Discard(index, live.copy());
        }
        GuiHands.GuiAction action(Slot slot) {
            return new GuiHands.GuiAction(slot, GuiHands.ClickKind.THROW_STACK, expected, ItemStack.EMPTY);
        }
    }

    /** Entity ids can change as drops merge: remember the stack type and throw site instead. */
    static final class DiscardMemory {
        private record Thrown(Item item, int amount, int remaining, BlockPos origin, int age) {}
        private final ArrayDeque<Thrown> throwsByAge = new ArrayDeque<>();

        // A whole throw batch can come back in one walk over the pile. Track
        // changes in carried totals even after the player changes slots.
        private static final class Balance {
            final Thrown latest;
            int observed, keep;

            Balance(Thrown latest) {
                this.latest = latest;
                observed = latest.remaining();
            }
        }

        private final Map<Item, Balance> balances = new HashMap<>();

        void record(ItemStack stack, int remaining, BlockPos origin, int age) {
            if (throwsByAge.size() >= 72) forgetFirst();
            var thrown = new Thrown(stack.getItem(), stack.getCount(), remaining, origin.toImmutable(), age);
            throwsByAge.addLast(thrown);
            var balance = new Balance(thrown);
            var prior = balances.put(thrown.item(), balance);
            if (prior != null) balance.keep = Math.min(remaining, prior.keep);
        }

        private void forgetFirst() {
            var first = throwsByAge.removeFirst();
            if (balances.get(first.item()).latest == first) balances.remove(first.item());
        }

        void observe(PlayerInventory pack, BlockPos feet, int age) {
            expire(age);
            for (var entry : balances.entrySet()) {
                var balance = entry.getValue();
                int count = pack.count(entry.getKey());
                int gain = count - balance.observed;
                if (gain > 0) {
                    int nearby = thrownNearby(entry.getKey(), feet);
                    if (nearby > 0) {
                        // A few recovered blocks must not shelter a fresh load
                        // already carried into this area. Bound both the gain
                        // and the total by what we saw leave the pack here.
                        int base = balance.latest.remaining();
                        int restored = Math.min(base + nearby, Math.max(base, balance.keep) + gain);
                        balance.keep = Math.max(balance.keep, restored);
                    }
                }
                balance.keep = Math.min(balance.keep, count);
                balance.observed = count;
            }
        }

        // Only optional cleanup honors the balance seen after a local gain.
        // Spending lowers it, and fresh loads elsewhere can fund new throws.
        List<Integer> automatic(PlayerInventory pack, List<Integer> drops, int free) {
            if (free < WORKSPACE_SLOTS) {
                // Relieve real space pressure without emptying the whole pack
                // down a passage the player may have to walk back through.
                return drops.subList(0, Math.min(drops.size(), TARGET_SLOTS - free));
            }
            if (balances.isEmpty() || drops.isEmpty()) return drops;
            Map<Item, Integer> available = new HashMap<>();
            List<Integer> fresh = new ArrayList<>();
            for (int index : drops) {
                var stack = pack.getStack(index);
                Item item = stack.getItem();
                var balance = balances.get(item);
                if (balance != null && balance.keep > 0) {
                    int left = available.computeIfAbsent(item, i -> pack.count(i) - balance.keep);
                    if (left < stack.getCount()) continue;
                    available.put(item, left - stack.getCount());
                }
                fresh.add(index);
            }
            return fresh;
        }

        boolean recentlyCleared(int age) {
            return !throwsByAge.isEmpty() && age - throwsByAge.getLast().age() < 240;
        }

        private void expire(int age) {
            while (!throwsByAge.isEmpty() && age - throwsByAge.getFirst().age() >= 6000) forgetFirst();
        }

        private int thrownNearby(Item item, BlockPos pos) {
            int amount = 0;
            for (Thrown thrown : throwsByAge) {
                if (thrown.item() == item && pos.getSquaredDistance(thrown.origin()) <= 64) amount += thrown.amount();
            }
            return amount;
        }

        boolean near(Item item, BlockPos pos, int age) {
            expire(age);
            return thrownNearby(item, pos) > 0;
        }

        // Walking over a throw can refill any slot without a pickup order. Don't start
        // another session for that stock, even if it has merged or changed slots.
        boolean protects(PlayerInventory inventory, Item item, BlockPos pos, int age) {
            expire(age);
            // A batch has several intermediate counts. Only its final balance can
            // distinguish a rebound from a fresh load mined farther down the tunnel.
            for (var it = throwsByAge.descendingIterator(); it.hasNext();) {
                Thrown thrown = it.next();
                if (thrown.item() != item) continue;
                if (age - thrown.age() < 240 || pos.getSquaredDistance(thrown.origin()) <= 16 * 16) return true;
                int count = inventory.count(item);
                return count > thrown.remaining() && count <= thrown.remaining() + thrown.amount();
            }
            return false;
        }

        void clear() {
            throwsByAge.clear();
            balances.clear();
        }
    }

    private static final Set<String> ALWAYS_KEEP = Set.of(
        "crafting_table", "furnace", "torch", "coal", "charcoal",
        "raw_iron", "iron_ingot", "diamond", "obsidian",
        "bucket", "flint_and_steel", "flint", "shield", "stick", "bow",
        "arrow", "feather", "string", "leather", "shears", "chest", "trapped_chest", "barrel"
    );

    private static final Set<String> TIER1_JUNK = Set.of(
        "wheat_seeds", "beetroot_seeds", "melon_seeds", "pumpkin_seeds",
        "dandelion", "poppy", "blue_orchid", "allium", "azure_bluet",
        "red_tulip", "orange_tulip", "white_tulip", "pink_tulip",
        "oxeye_daisy", "cornflower", "lily_of_the_valley", "pink_petals",
        "sunflower", "lilac", "rose_bush", "peony", "short_grass", "tall_grass",
        "fern", "large_fern", "dead_bush", "vine", "lily_pad", "kelp", "seagrass",
        "rotten_flesh", "spider_eye", "poisonous_potato", "bone",
        "ink_sac", "glow_ink_sac", "slime_ball", "snowball", "egg",
        "gunpowder", "amethyst_shard", "moss_block", "moss_carpet",
        "azalea", "flowering_azalea", "hanging_roots", "spore_blossom",
        "big_dripleaf", "small_dripleaf", "clay_ball", "sugar_cane",
        "raw_copper", "copper_ingot", "redstone", "lapis_lazuli",
        "glow_lichen", "sculk", "sculk_vein"
    );

    private static final Set<String> TIER2_REDUNDANT_ROCK = Set.of(
        "diorite", "granite", "andesite", "tuff", "calcite",
        "dripstone_block", "pointed_dripstone", "smooth_basalt", "basalt",
        "mud", "sand", "red_sand", "sandstone", "red_sandstone",
        "terracotta", "coarse_dirt", "rooted_dirt", "podzol", "mycelium",
        "deepslate", "stone"
    );

    static final int STONE_RESERVE = 14;
    static final int WORKSPACE_SLOTS = 4;
    static final int TARGET_SLOTS = 6;
    private static final int RUBBLE_LIMIT = 4 * 64;
    private static final Set<String> CRAFTING_STONE = Set.of("cobblestone", "cobbled_deepslate", "blackstone");

    static final class Stock {
        private final Set<String> keep = new HashSet<>();
        private boolean keepAll;
        private int stone = STONE_RESERVE;
        private int saferMeals = 1;

        Stock(String goal) {
            if (goal != null) keep.add(VanillaRecipeCatalog.stripNamespace(goal));
        }

        void keepAll() { keepAll = true; }

        void recovery(float health, int hunger) {
            // A single safer serving can leave an injured player below the
            // regeneration threshold. Keep one backup stack until resupplied.
            saferMeals = FoodRecovery.needed(health, hunger) ? 2 : 1;
        }

        void reserveSmelt(String target) {
            keep.add(target);
            // A request can name an input or a desired output. The furnace
            // can select another compatible stack between successive loads.
            var recipes = VanillaRecipeCatalog.get();
            keep.addAll(recipes.smeltInputsFor(target));
            String output = recipes.smeltOutputFor(target);
            if (output != null) keep.add(output);
        }

        void reserve(TaskRunner.Task task) {
            if (task == null) return;
            String target = FoodRecovery.target(task);
            if (task.kind() == TaskRunner.TaskKind.SMELT) reserveSmelt(target);
            if (task.kind() == TaskRunner.TaskKind.USE_ITEM || task.kind() == TaskRunner.TaskKind.COLLECT_DROPS) {
                keep.add(target);
                return;
            }
            if (task.kind() == TaskRunner.TaskKind.MINE_STONE || task.kind() == TaskRunner.TaskKind.GATHER_BLOCK
                    && (target.equals("stone") || target.equals("cobblestone"))) {
                stone = Math.max(stone, task.count());
            } else if (task.kind() == TaskRunner.TaskKind.GATHER_BLOCK || task.kind() == TaskRunner.TaskKind.PLACE_BLOCK
                    || task.kind() == TaskRunner.TaskKind.MINE_ORE || task.kind() == TaskRunner.TaskKind.SMELT) {
                keep.add(switch (target) {
                    case "copper", "copper_ore" -> "raw_copper";
                    case "lapis", "lapis_ore" -> "lapis_lazuli";
                    case "redstone_ore" -> "redstone";
                    default -> target;
                });
            }
        }
    }

    private InventoryTriage() {}

    // Prefer a side pocket over throwing straight back down a corridor we may retrace.
    private static final int[] THROW_OFFSETS = {120, -120, 105, -105, 135, -135, 150, -150, 165, -165, 180, 90, -90};

    static float throwYaw(Vec3d feet, float travelYaw, Predicate<BlockPos> clearColumn) {
        for (int offset : THROW_OFFSETS) {
            float yaw = MathHelper.wrapDegrees(travelYaw + offset);
            if (clearThrowLane(feet, yaw, clearColumn)) return yaw;
        }
        return Float.NaN;
    }

    // With working room to spare, keep the pile to one side of the
    // outbound and return path. Check bends as well as the current heading.
    private static final int[] SIDE_OFFSETS = {90, -90, 105, -105};

    static float sideYaw(Vec3d feet, float heading, Predicate<BlockPos> clear, Pathfinder.Plan path) {
        if (!Float.isFinite(heading)) return Float.NaN;
        for (int offset : SIDE_OFFSETS) {
            float yaw = MathHelper.wrapDegrees(heading + offset);
            if (clearThrowLane(feet, yaw, clear) && awayFromPath(feet, yaw, path)) return yaw;
        }
        return Float.NaN;
    }

    static boolean awayFromPath(Vec3d feet, float yaw, Pathfinder.Plan path) {
        if (path == null) return true;
        double angle = Math.toRadians(yaw);
        double dx = -Math.sin(angle), dz = Math.cos(angle);
        // From the end of the checked head-level lane through a short roll.
        // Vanilla pickups expand the player's box along both horizontal axes.
        double start = 2 / Math.max(Math.abs(dx), Math.abs(dz));
        for (var step : path.steps()) {
            var p = step.to();
            if (Math.abs(p.getY() - feet.y) > 2) continue;
            double x = p.getX() + .5 - feet.x, z = p.getZ() + .5 - feet.z;
            double along = Math.clamp(x * dx + z * dz, start, 5);
            if (Math.abs(x - dx * along) < 1.7 && Math.abs(z - dz * along) < 1.7) return false;
        }
        return true;
    }

    /** A standing throw clears a waist-high ledge. Check the head-level corridor
     * past pickup range, including the item's width and lateral spread. */
    static boolean clearThrowLane(Vec3d feet, float yaw, Predicate<BlockPos> clearColumn) {
        double radians = Math.toRadians(yaw);
        double dx = -Math.sin(radians), dz = Math.cos(radians);
        BlockPos.Mutable pos = new BlockPos.Mutable();
        int y = MathHelper.floor(feet.y) + 1;
        double reach = 2.0 / Math.max(Math.abs(dx), Math.abs(dz));
        for (double d = 0.25; d <= reach; d += 0.25) {
            double x = feet.x + dx * d, z = feet.z + dz * d;
            for (int i = MathHelper.floor(x - 0.2); i <= MathHelper.floor(x + 0.2); i++) {
                for (int k = MathHelper.floor(z - 0.2); k <= MathHelper.floor(z + 0.2); k++) {
                    if (!clearColumn.test(pos.set(i, y, k))) return false;
                }
            }
        }
        return true;
    }

    /** Two cells at eye level, checked near-to-far. Never tunnel into the tread
     * or plan a second cut on the assumption the first one will expose rock. */
    record Pocket(BlockPos first, BlockPos second, float yaw) {
        Pocket(Vec3d feet, float travelYaw, int side) {
            this(feet, Direction.fromHorizontalDegrees(travelYaw + (side == 0 ? 90 : -90)));
        }

        private Pocket(Vec3d feet, Direction direction) {
            this(feet, BlockPos.ofFloored(feet).up().offset(direction), direction);
        }

        private Pocket(Vec3d feet, BlockPos first, Direction direction) {
            this(first, first.offset(direction), (float) Math.toDegrees(Math.atan2(
                feet.x - first.getX() - direction.getOffsetX() - 0.5,
                first.getZ() + direction.getOffsetZ() + 0.5 - feet.z)));
        }

        BlockPos obstruction(Predicate<BlockPos> clear) {
            return !clear.test(first) ? first : !clear.test(second) ? second : null;
        }
    }

    static int freeSlots(ClientPlayerEntity player) {
        if (player == null) return 36;
        int free = 0;
        var inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            if (inv.getStack(i).isEmpty()) free++;
        }
        return free;
    }

    static int usedSlots(ClientPlayerEntity player) {
        return 36 - freeSlots(player);
    }

    static boolean isCluttered(ClientPlayerEntity player) {
        if (player == null) return false;
        int free = 0, rubble = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (stack.isEmpty()) free++;
            else if (Motor.isNonFlammableScaffoldItem(stack.getItem())) rubble += stack.getCount();
        }
        return needsCleanup(free, rubble);
    }

    static boolean needsCleanup(int free, int rubble) {
        return free <= WORKSPACE_SLOTS || rubble >= RUBBLE_LIMIT;
    }

    static boolean bulkOnly(int free, int stacks) {
        return free > WORKSPACE_SLOTS || free == WORKSPACE_SLOTS && stacks > 1;
    }

    static boolean canTrim(int free, int stacks, Vec3d feet, float travelYaw, Predicate<BlockPos> clear) {
        return canTrim(free, stacks, feet, travelYaw, clear, null);
    }

    static boolean canTrim(int free, int stacks, Vec3d feet, float travelYaw, Predicate<BlockPos> clear,
                           Pathfinder.Plan path) {
        return !bulkOnly(free, stacks) || stacks >= 2 && !Float.isNaN(sideYaw(feet, travelYaw, clear, path));
    }

    /** A partial stack may accept a pickup without touching workspace. A
     * matching almost-full stack alone doesn't guarantee the whole drop fits. */
    static boolean canAccept(Inventory inventory, ItemStack drop, boolean preserveWorkspace) {
        int free = 0, remaining = drop.getCount();
        for (int i = 0; i < Math.min(PlayerInventory.MAIN_SIZE, inventory.size()); i++) {
            ItemStack slot = inventory.getStack(i);
            if (slot.isEmpty()) {
                if (!preserveWorkspace || ++free > WORKSPACE_SLOTS) return true;
            } else if (slot.getCount() < slot.getMaxCount() && ItemStack.areItemsAndComponentsEqual(slot, drop)) {
                remaining -= slot.getMaxCount() - slot.getCount();
                if (!preserveWorkspace || remaining <= 0) return true;
            }
        }
        return false;
    }

    /** True for low-value Tier-1 junk (rotten flesh, spider eyes, seeds, flowers, etc.) that should never be chased as drops. */
    static boolean isJunkItem(Item item) {
        if (item == null || item == Items.AIR) return false;
        String path = Registries.ITEM.getId(item).getPath();
        return TIER1_JUNK.contains(path);
    }

    static List<Integer> chooseSlotsToDiscard(ClientPlayerEntity player, Stock stock, int desiredFreeSlots,
                                              DiscardMemory memory) {
        return plan(snapshotSlots(player, memory), stock, hasIgnition(player), desiredFreeSlots);
    }

    // Recheck the player's current needs and orders at the click. Throw
    // memory applies to planning, not the remaining stacks in this same batch.
    static boolean stillDisposable(PlayerInventory pack, Stock stock, int index) {
        return selectDiscardIndices(snapshotSlots(pack, item -> false), stock,
            pack.count(Items.FLINT_AND_STEEL) > 0 || pack.count(Items.FLINT) > 0, 36).contains(index);
    }

    static List<Integer> plan(List<SlotInfo> slots, Stock stock, boolean hasIgnition, int desiredFreeSlots) {
        int rubble = 0;
        for (SlotInfo slot : slots) if (slot.isScaffold()) rubble += slot.count();
        int need = Math.max(0, desiredFreeSlots - (36 - slots.size()));
        return selectDiscardIndices(slots, stock, hasIgnition, need, rubble >= RUBBLE_LIMIT);
    }

    private static boolean hasIgnition(ClientPlayerEntity player) {
        return GuiHands.countItem(player, Items.FLINT_AND_STEEL) > 0 || GuiHands.countItem(player, Items.FLINT) > 0;
    }

    static List<String> summarizeDiscardCandidates(ClientPlayerEntity player, Stock stock, int limit, DiscardMemory memory) {
        if (player == null || limit <= 0) return List.of();
        List<Integer> indices = selectDiscardIndices(snapshotSlots(player, memory), stock, hasIgnition(player), limit);
        List<String> out = new ArrayList<>();
        for (int idx : indices) {
            ItemStack st = player.getInventory().getStack(idx);
            if (!st.isEmpty()) {
                out.add(Registries.ITEM.getId(st.getItem()).getPath() + "x" + st.getCount());
            }
        }
        return out;
    }

    private static List<SlotInfo> snapshotSlots(ClientPlayerEntity player, DiscardMemory memory) {
        var inv = player.getInventory();
        return snapshotSlots(inv, item -> memory.protects(inv, item, player.getBlockPos(), player.age));
    }

    static List<SlotInfo> snapshotSlots(PlayerInventory inv, Predicate<Item> recentlyThrown) {
        List<SlotInfo> slots = new ArrayList<>(36);
        boolean hasBow = inv.count(Items.BOW) > 0 || inv.count(Items.CROSSBOW) > 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getStack(i);
            if (st.isEmpty()) continue;
            Item item = st.getItem();
            String path = Registries.ITEM.getId(item).getPath();
            boolean isTool = item instanceof PickaxeItem || item instanceof SwordItem
                || item instanceof AxeItem || item instanceof ShovelItem
                || item instanceof ArmorItem || SafeDescent.isBoatStack(st);
            boolean isWood = st.isIn(ItemTags.LOGS) || st.isIn(ItemTags.PLANKS);
            boolean goodFood = Motor.foodScore(st, true) > 0 && item != Items.ROTTEN_FLESH;
            boolean prot = isTool || isWood || goodFood
                || (path.equals("arrow") && hasBow)
                || recentlyThrown.test(item);
            boolean isScaffold = Motor.isNonFlammableScaffoldPath(path);
            slots.add(new SlotInfo(i, path, st.getCount(), prot, goodFood, isScaffold));
        }
        return slots;
    }

    /**
     * Pure, unit-testable discard selector:
     * returns up to `maxToDrop` inventory slot indices ordered from lowest to highest usefulness,
     * preserving the two largest scaffold stacks, hotbar access and crafting stone.
     */
    static List<Integer> selectDiscardIndices(List<SlotInfo> slots, Stock stock, boolean hasFlintOrIgniter, int maxToDrop) {
        return selectDiscardIndices(slots, stock, hasFlintOrIgniter, maxToDrop, false);
    }

    private static List<Integer> selectDiscardIndices(List<SlotInfo> slots, Stock stock, boolean hasFlintOrIgniter,
                                                       int need, boolean trimRubble) {
        if (stock.keepAll || slots.isEmpty() || !trimRubble && need <= 0) return List.of();

        SlotInfo primary = null, secondary = null, hotbar = null, gravel = null, emergency = null;
        int stone = 0, saferMeals = 0;
        boolean hasBed = false;
        for (SlotInfo s : slots) {
            if (s.itemPath().endsWith("_bed")) hasBed = true;
            if (s.isFood() && !s.itemPath().equals("chicken") && !s.itemPath().equals("rotten_flesh"))
                saferMeals += s.count();
            if (s.itemPath().equals("rotten_flesh") && (emergency == null || s.count() > emergency.count()))
                emergency = s;
            if (CRAFTING_STONE.contains(s.itemPath())) stone += s.count();
            if (s.itemPath().equals("gravel") && (gravel == null || s.count() > gravel.count())) gravel = s;
            if (s.isScaffold()) {
                if (s.invIndex() < 9 && (hotbar == null || s.count() > hotbar.count())) hotbar = s;
                if (primary == null || s.count() > primary.count()) {
                    secondary = primary;
                    primary = s;
                } else if (secondary == null || s.count() > secondary.count()) {
                    secondary = s;
                }
            }
        }

        // Do not count the same reserve twice when selecting several stacks in a single session.
        List<RankedCandidate> ranked = new ArrayList<>();

        for (SlotInfo s : slots) {
            if (s.protectedItem() || s.isFood()) continue;
            if (s == emergency && saferMeals < stock.saferMeals) continue;
            if (stock.keep.contains(s.itemPath())) continue;
            if (s == primary || s == secondary || s == hotbar || !hasFlintOrIgniter && s == gravel) continue;

            String p = s.itemPath();
            if (ALWAYS_KEEP.contains(p) || p.endsWith("_bucket") || p.endsWith("_bed")) continue;
            // Keep each colour separate until a bed is ready: mixed wool cannot form a bed.
            if (!hasBed && p.endsWith("_wool")) continue;
            int prio = -1;

            if (TIER1_JUNK.contains(p) || p.endsWith("_sapling") || p.endsWith("_leaves")
                    || p.endsWith("_wool") || p.endsWith("_carpet")) {
                prio = 10; // drop pure junk first!
            } else if (p.equals("gravel")) {
                prio = hasFlintOrIgniter ? 18 : 22;
            } else if (TIER2_REDUNDANT_ROCK.contains(p) || p.endsWith("_terracotta")) {
                prio = 25;
            } else if (p.equals("dirt")) {
                prio = 35;
            } else if (p.equals("cobbled_deepslate") || p.equals("netherrack") || p.equals("blackstone")) {
                prio = 40; // surplus deepslate/netherrack
            } else if (p.equals("cobblestone")) {
                prio = 50;
            } // Unknown items may be rare loot or equipment. Only throw known clutter.

            if (prio >= 0) {
                // A bulk clear should consume its own slot deficit before touching incidental loot.
                ranked.add(new RankedCandidate(s.invIndex(), p, trimRubble && s.isScaffold(), prio, s.count()));
            }
        }

        // Prefer dropping lowest priority first, and smaller partial stacks before full stacks within same tier!
        ranked.sort(Comparator.comparing(RankedCandidate::bulk).reversed()
            .thenComparingInt(RankedCandidate::priority)
            .thenComparingInt(RankedCandidate::count));

        List<Integer> out = new ArrayList<>();
        for (RankedCandidate candidate : ranked) {
            if (out.size() >= need && !candidate.bulk()) break;
            if (CRAFTING_STONE.contains(candidate.itemPath())) {
                if (stone - candidate.count() < stock.stone) continue;
                stone -= candidate.count();
            }
            out.add(candidate.invIndex());
        }
        return out;
    }
}
