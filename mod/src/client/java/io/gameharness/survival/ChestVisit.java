package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.enums.ChestType;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** One accepted interaction, one exact handler and one immutable result.
 * The actor can read it after the menu or even the GUI job has gone away. */
final class ChestVisit {
    record Result(String outcome, String detail, boolean empty) {}

    final Task owner;
    final BlockPos site;
    final Block block;
    final BlockPos partner;
    private final int opened;
    private CampTransfer transfer;
    private Result result;

    ChestVisit(Task owner, BlockPos site, BlockState state, int tick) {
        this.owner = owner;
        this.site = site.toImmutable();
        this.block = state.getBlock();
        partner = partner(site, state);
        opened = tick;
    }

    boolean direct() { return owner.kind() == TaskKind.INTERACT_BLOCK; }
    boolean opening() { return transfer == null && result == null; }
    boolean expired(int tick) { return tick - opened > 40; }
    Result result() { return result; }

    static BlockPos partner(BlockPos at, BlockState state) {
        return state.getBlock() instanceof ChestBlock && state.get(ChestBlock.CHEST_TYPE) != ChestType.SINGLE
            ? at.offset(ChestBlock.getFacing(state)) : null;
    }

    boolean matches(BlockState current) {
        return current.isOf(block) && Objects.equals(partner, partner(site, current));
    }

    static boolean requested(String target) {
        return switch (VanillaRecipeCatalog.stripNamespace(target).toLowerCase(java.util.Locale.ROOT)) {
            case "container", "chest", "trapped_chest", "barrel", "ender_chest" -> true;
            default -> false;
        };
    }

    static boolean passBy(BlockPos at, BlockState offer, Iterable<Task> queued, Predicate<BlockPos> reserved) {
        BlockPos second = partner(at, offer);
        if (!Perception.matchesBlockTarget(offer, "container") || reserved.test(at)
                || second != null && reserved.test(second)) return false;
        for (Task task : queued) {
            if (task.kind() == TaskKind.INTERACT_BLOCK && requested(task.target())
                    && (task.pos() == null || at.equals(task.pos()) || task.pos().equals(second))) return false;
        }
        return true;
    }

    CampTransfer bind(GenericContainerScreenHandler handler, int tick) {
        if (!opening() || expired(tick) || handler.getRows() != (partner == null ? 3 : 6)) return null;
        transfer = new CampTransfer(handler, GuiHands.CacheMode.PACK_ALL);
        return transfer;
    }

    boolean close(CampTransfer job, BooleanSupplier closeMenu) {
        if (result != null || transfer == null || job != transfer || !job.synced() || !job.confirm()) return false;
        var snapshot = job.result();
        String detail = snapshot.moved() > 0 ? "collected " + transfer.received() : "no items collected";
        if (!closeMenu.getAsBoolean()) {
            cancel("container closure unconfirmed");
            return false;
        }
        if (result != null) return false; // A cancellation during closure stays terminal.
        String status = snapshot.moved() > 0 && snapshot.empty() ? "completed" : "partial";
        result = new Result(status, detail + " at " + site.toShortString()
            + (snapshot.empty() ? ", container empty" : snapshot.full() ? ", items remain, need space"
                : ", container contents changed"), snapshot.empty());
        return true;
    }

    void cancel(String reason) {
        if (result != null) return;
        String paid = transfer == null || transfer.received().isEmpty()
            ? "no confirmed transfer" : "confirmed " + transfer.received();
        result = new Result("partial", reason + " at " + site.toShortString() + ", " + paid, false);
    }

    /** Do not spend the reach/aim budget while genuinely closing distance.
     * Returning to a previous best or changing the selected target earns nothing. */
    static final class Approach {
        private BlockPos target;
        private int best, advanced;
        private final Set<BlockPos> blind = new HashSet<>();

        void clear() { target = null; advanced = 0; blind.clear(); }

        /** The live crosshair has already failed here. Reject that stance,
         * then aim for a place with a view rather than a radius through a wall. */
        Pathfinder.Goal approach(BlockPos from, BlockPos site, Function<BlockPos, BlockState> seen) {
            var reach = Pathfinder.Goal.interactReach(site, 3.2);
            if (reach.isSatisfied(from.getX(), from.getY(), from.getZ())) blind.add(from.toImmutable());
            return new Pathfinder.Goal() {
                public boolean isSatisfied(int x, int y, int z) {
                    if (!reach.isSatisfied(x, y, z)) return false;
                    var feet = new BlockPos(x, y, z);
                    if (blind.contains(feet)) return false;
                    var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
                    var aim = Vec3d.ofCenter(site);
                    // This is a candidate route only. Require the actual
                    // interaction ray again on arrival, including off-center hits.
                    for (var p : BlockPos.iterate(BlockPos.ofFloored(eye), site)) {
                        if (p.equals(site) || p.equals(feet) || p.equals(feet.up())) continue;
                        var block = seen.apply(p);
                        if (block != null && !block.isAir()
                                && block.getOutlineShape(EmptyBlockView.INSTANCE, p).raycast(eye, aim, p) != null)
                            return false;
                    }
                    return true;
                }

                public double heuristic(int x, int y, int z) { return reach.heuristic(x, y, z); }
            };
        }

        boolean stalled(BlockPos feet, BlockPos at, int activeTicks) {
            int distance = (int) Math.ceil(Math.sqrt(feet.getSquaredDistance(at)));
            if (target == null) {
                target = at.toImmutable();
                best = distance;
            } else if (target.equals(at) && distance < best) {
                best = distance;
                advanced = activeTicks;
            }
            return activeTicks - advanced > 220;
        }
    }

    // Only nearby offers are remembered. Reconsider after observing a
    // replacement, making space for a partial transfer or leaving the area.
    static final class Memory {
        private record Offer(Block block, BlockPos partner, boolean empty, int free) {}
        private final LinkedHashMap<BlockPos, Offer> seen = new LinkedHashMap<>();

        void clear() { seen.clear(); }
        Set<BlockPos> visited() { return seen.keySet(); }

        void remember(ChestVisit visit, int free) {
            boolean empty = visit.result.empty();
            seen.put(visit.site, new Offer(visit.block, visit.partner, empty, free));
            if (visit.partner != null)
                seen.put(visit.partner, new Offer(visit.block, visit.site, empty, free));
            while (seen.size() > 32) seen.pollFirstEntry();
        }

        boolean depleted(BlockPos at) {
            Offer offer = seen.get(at);
            return offer != null && offer.empty;
        }

        void observe(BlockPos feet, int free, Function<BlockPos, BlockState> observed) {
            seen.entrySet().removeIf(entry -> {
                BlockPos at = entry.getKey();
                Offer last = entry.getValue();
                BlockState state = observed.apply(at);
                return feet.getSquaredDistance(at) > 16 * 16 || state != null && (!state.isOf(last.block)
                    || !Objects.equals(partner(at, state), last.partner))
                    || !last.empty && free > last.free;
            });
        }
    }
}
