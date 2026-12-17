package io.gameharness.survival;

import java.util.Comparator;
import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import static io.gameharness.survival.CoPilotScene.Landmark;

/** Uses Survival's face selection, reach and tool scores, without invoking its locomotion loop. */
final class CoPilotBlocks {
    private final MinecraftClient client;
    private final Perception sight;
    private final Motor motor;
    private final CoPilotCamera camera;
    private final CoPilotScene scene;
    private BlockPos cut, placement;
    private Block cutBlock;
    private String focus = "";
    private int clickedAt = -1, before, lastBreak = -100, lastProgress;
    private boolean armed, clearing;
    private Item placed;
    private BlockState prior;
    private BlockPos interacted;

    CoPilotBlocks(MinecraftClient client, Perception sight, Motor motor, CoPilotCamera camera, CoPilotScene scene) {
        this.client = client;
        this.sight = sight;
        this.motor = motor;
        this.camera = camera;
        this.scene = scene;
    }

    void reset() {
        cut = placement = interacted = null;
        clickedAt = -1;
        armed = clearing = false;
        lastBreak = -100;
        focus = "";
        motor.clearAim();
    }

    static boolean matchesStation(BlockState state, String screen) {
        return state.isOf(net.minecraft.block.Blocks.CRAFTING_TABLE) && screen.equals("crafting_table")
            || state.isOf(net.minecraft.block.Blocks.FURNACE) && screen.equals("furnace");
    }

    /** Settle pending world clicks even if the captain opens a menu before the next tick. */
    String receipt(int tick, String screen) {
        if (!committed()) throw new IllegalStateException("No outstanding click");
        if (interacted != null) {
            boolean station = prior.isOf(net.minecraft.block.Blocks.CRAFTING_TABLE)
                || prior.isOf(net.minecraft.block.Blocks.FURNACE);
            var state = client.world.getBlockState(interacted);
            boolean confirmed = station ? matchesStation(prior, screen)
                : state.isOf(prior.getBlock()) && state != prior;
            if (!confirmed && tick - clickedAt < 20 && screen.equals("world")) return "checking_interaction";
            clickedAt = -1;
            interacted = null;
            return confirmed ? "done" : "blocked_unconfirmed";
        }
        if (tick - clickedAt < 7) return "checking_placement";
        clickedAt = -1;
        var state = client.world.getBlockState(placement);
        if (state.getBlock().asItem() != placed || GuiHands.countItem(client.player, placed) >= before)
            return "blocked_unconfirmed";
        sight.recordObserved(placement, state, false);
        return "done";
    }

    boolean committed() { return clickedAt >= 0; }
    boolean cutting() { return armed && cut != null; }
    void disarm() { armed = false; }
    String focus() { return focus; }

    private boolean supporting(BlockPos pos) {
        return pos.getY() < client.player.getBlockY() &&
            client.player.getBoundingBox().offset(0, -1, 0).intersects(new net.minecraft.util.math.Box(pos));
    }

    boolean underCursor() {
        var player = client.player;
        if (!armed || cut == null || player == null || client.currentScreen != null || player.isUsingItem()
                || !(client.crosshairTarget instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK
                || !cut.equals(hit.getBlockPos()) || unsafeCut(cut) || !camera.canInteract(hit.getPos())) return false;
        var state = client.world.getBlockState(cut);
        return state.isOf(cutBlock) && state.getFluidState().isEmpty() && !state.hasBlockEntity()
            && (!state.isToolRequired() || player.getMainHandStack().isSuitableFor(state));
    }

    private boolean unsafeCut(BlockPos pos) {
        if (clearing && camera.moving()) return true;
        if (supporting(pos) || sight.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())) return true;
        var overhead = sight.getObserved(pos.up());
        if (overhead != null && overhead.getBlock() instanceof net.minecraft.block.FallingBlock) return true;
        if (!camera.moving()) return false;
        var player = client.player;
        return camera.dangerAhead() || pos.getY() < player.getBlockY() &&
            player.getBoundingBox().stretch(player.getVelocity().multiply(6)).offset(0, -1, 0)
                .intersects(new net.minecraft.util.math.Box(pos));
    }

    static boolean matches(String target, String kind) {
        return switch (target) {
            case "logs", "wood", "log" -> kind.endsWith("_log") || kind.endsWith("_stem") || kind.endsWith("_hyphae") || kind.endsWith("_wood");
            case "stone", "cobblestone" -> List.of("stone", "cobblestone", "deepslate", "cobbled_deepslate", "blackstone").contains(kind);
            case "iron", "raw_iron", "iron_ore" -> kind.equals("iron_ore") || kind.equals("deepslate_iron_ore") || kind.equals("raw_iron");
            case "diamond", "coal", "gold", "copper" -> kind.equals(target) || kind.equals(target + "_ore") ||
                kind.equals("deepslate_" + target + "_ore") || kind.equals("raw_" + target);
            default -> !target.isEmpty() && kind.equals(target);
        };
    }

    private int stock(String target) {
        var player = client.player;
        return switch (target) {
            case "wood", "logs", "log" -> GuiHands.countLogs(player);
            case "stone", "cobblestone" -> GuiHands.countStone(player);
            case "iron", "iron_ore", "deepslate_iron_ore" -> GuiHands.countItem(player, Items.RAW_IRON);
            case "coal_ore", "deepslate_coal_ore" -> GuiHands.countItem(player, Items.COAL);
            case "diamond_ore", "deepslate_diamond_ore" -> GuiHands.countItem(player, Items.DIAMOND);
            case "gold", "gold_ore", "deepslate_gold_ore" -> GuiHands.countItem(player, Items.RAW_GOLD);
            case "copper", "copper_ore", "deepslate_copper_ore" -> GuiHands.countItem(player, Items.RAW_COPPER);
            case "deepslate" -> GuiHands.countItem(player, Items.COBBLED_DEEPSLATE);
            default -> GuiHands.inventoryCounts(player).getOrDefault(target, 0);
        };
    }

    Landmark closest(String target) {
        return scene.landmarks().stream().filter(mark -> matches(target, mark.kind()) && !supporting(mark.pos())
                && !mark.risks().contains("lava"))
            .min(Comparator.comparingDouble(p -> p.distance() + Math.abs(p.bearing()) / 55 +
                (p.reachable() ? 0 : p.visible() ? 3 : 8))).orElse(null);
    }

    private String show(Landmark mark) {
        focus = mark.id();
        scene.preferRoute(focus);
        camera.guide(mark.point(), mark.approach());
        return mark.visible() ? "approaching" : "checking_memory";
    }

    String observe(CoPilotPlan.Step step, int age, int tick) {
        if (!step.action().equals("guide") && !step.ref().isEmpty() && scene.inspected(step.ref(), tick))
            return "done";
        Landmark mark = scene.find(step.ref());
        if (mark == null && !step.ref().isBlank()) return "blocked_changed";
        if (mark == null && !step.target().isBlank()) mark = closest(step.target());
        if (mark == null) {
            camera.survey();
            return age > 100 ? "blocked_no_evidence" : "searching";
        }
        boolean guiding = step.action().equals("guide");
        if (guiding || camera.moving()) show(mark);
        else {
            focus = mark.id();
            camera.inspect(mark.point());
        }
        Vec3d direction = mark.point().subtract(client.player.getEyePos()).normalize();
        if (age >= 10 && client.player.getRotationVec(1).dotProduct(direction) > .96 &&
                (mark.visible() || mark.kind().equals("viewpoint"))) {
            if (!guiding) scene.markInspected(mark.id(), tick);
            if (!guiding || mark.reachable() || mark.distance() < 3 ||
                    mark.kind().equals("viewpoint") && mark.pos().isWithinDistance(client.player.getBlockPos(), 1.5))
                return "done";
        }
        return "observing";
    }

    String gather(CoPilotPlan.Step step, int tick, boolean allowSwitch) {
        var player = client.player;
        String target = step.target();
        Landmark ref = scene.find(step.ref());
        if (target.isBlank() && ref != null) target = ref.kind().replaceFirst("^drop:", "");
        if (target.isBlank()) return "blocked_target";
        if (stock(target) >= step.count()) return "done";
        if (cut != null && !client.world.getBlockState(cut).isOf(cutBlock)) {
            cut = null;
            lastBreak = tick;
            focus = "";
        }
        if (cut == null) {
            for (ItemEntity drop : sight.visibleDrops()) {
                if (!drop.isAlive() || drop.isRemoved()) continue;
                if (step.action().equals("collect") && !step.ref().isBlank() && scene.entityId(step.ref()) != drop.getId()) continue;
                String name = Registries.ITEM.getId(drop.getStack().getItem()).getPath();
                if (matches(target, name) || target.equals("deepslate") && name.equals("cobbled_deepslate")) {
                    camera.guide(drop.getPos(), null);
                    return "awaiting_pickup";
                }
            }
            if (tick - lastBreak < 14) return "checking_pickup";
            if (step.action().equals("collect")) {
                if (ref != null && ref.kind().startsWith("drop:")) return show(ref);
                return "blocked_no_drop";
            }
            if (ref == null || !matches(target, ref.kind()) || supporting(ref.pos())) {
                if (!step.ref().isEmpty() && lastBreak < 0) return "blocked_changed";
                ref = closest(target);
            }
            if (ref == null) {
                camera.survey();
                return "searching";
            }
            if (!ref.visible() || motor.findAimPoint(ref.pos()) == null) return show(ref);
            var candidate = client.world.getBlockState(ref.pos());
            if (!matches(target, Registries.BLOCK.getId(candidate.getBlock()).getPath())) return "blocked_changed";
            focus = ref.id();
            cut = ref.pos();
            cutBlock = candidate.getBlock();
            lastProgress = tick;
        }
        return workFace(tick, allowSwitch);
    }

    static boolean naturalObstacle(BlockState state) {
        return state != null && !state.isAir() && state.getFluidState().isEmpty()
            && !state.hasBlockEntity() && !Perception.isHazardBlock(state)
            && (Motor.isClearableMask(state) || state.isIn(BlockTags.DIRT)
                || state.isIn(BlockTags.BASE_STONE_OVERWORLD) || state.isIn(BlockTags.BASE_STONE_NETHER));
    }

    /** Clearing is about exposing a face. It never follows a drop or selects a second block. */
    String clear(CoPilotPlan.Step step, int tick, boolean allowSwitch) {
        if (cut != null && !client.world.getBlockState(cut).isOf(cutBlock)) {
            boolean open = client.world.getBlockState(cut).isAir();
            cut = null;
            scene.refresh();
            return open ? "done" : "blocked_changed";
        }
        if (camera.moving()) return "awaiting_footing";
        if (cut == null) {
            Landmark mark = scene.find(step.ref());
            if (mark == null || !mark.kind().equals(step.target()) || !mark.reachable() || !mark.visible())
                return "blocked_changed";
            var state = client.world.getBlockState(mark.pos());
            if (!naturalObstacle(state) || !Registries.BLOCK.getId(state.getBlock()).getPath().equals(mark.kind()))
                return "blocked_unsafe";
            clearing = true;
            cut = mark.pos();
            cutBlock = state.getBlock();
            focus = mark.id();
            lastProgress = tick;
        }
        return workFace(tick, allowSwitch);
    }

    private String workFace(int tick, boolean allowSwitch) {
        var player = client.player;
        var state = client.world.getBlockState(cut);
        if (unsafeCut(cut) || state.hasBlockEntity() || !state.getFluidState().isEmpty()
                || state.getHardness(client.world, cut) < 0 || Perception.isHazardBlock(state)) {
            cut = null;
            return "blocked_unsafe";
        }
        Vec3d aim = motor.findAimPoint(cut);
        if (aim == null || tick - lastProgress > 240) {
            cut = null;
            return "blocked_lost_face";
        }
        if (clearing) camera.inspect(aim);
        else camera.guide(aim, null);
        if (!camera.canInteract(aim)) return "aligning";
        var pack = player.getInventory();
        int slot = Motor.miningSlot(pack.selectedSlot, state.isAir(), false, state.getHardness(client.world, cut),
            i -> Motor.toolScore(pack.getStack(i), state));
        if (state.isToolRequired() && (slot < 0 || !pack.getStack(slot).isSuitableFor(state))) {
            for (int i = 9; i < 36; i++) {
                if (pack.getStack(i).isSuitableFor(state))
                    return "need_inventory:" + Registries.ITEM.getId(pack.getStack(i).getItem()).getPath();
            }
            return "blocked_tool";
        }
        if (slot < 0) return "blocked_tool";
        if (slot != pack.selectedSlot && allowSwitch && !CoPilotWheel.select(client, slot)) return "selecting";
        if (state.isToolRequired() && !player.getMainHandStack().isSuitableFor(state)) return "blocked_slot_override";
        armed = true;
        return underCursor() ? "mining" : "aligning";
    }

    String equip(String target, boolean allowSwitch) {
        Item item = item(target);
        if (item == Items.AIR) return "blocked_item";
        int slot = motor.findHotbarItem(item);
        if (slot < 0) return GuiHands.countItem(client.player, item) > 0 ? "need_inventory:" + target : "blocked_missing_item";
        if (client.player.getMainHandStack().isOf(item)) return "done";
        if (!allowSwitch) return "blocked_slot_override";
        return CoPilotWheel.select(client, slot) ? "done" : "selecting";
    }

    private static Item item(String target) {
        return target.matches("[a-z0-9_]{1,80}") ? Registries.ITEM.get(Identifier.ofVanilla(target)) : Items.AIR;
    }

    String place(String target, int tick, boolean allowSwitch) {
        if (!(item(target) instanceof BlockItem block) || Perception.isHazardBlock(block.getBlock().getDefaultState()))
            return "blocked_item";
        String equipped = equip(target, allowSwitch);
        if (!equipped.equals("done")) return equipped;
        if (camera.moving()) { placement = null; return "awaiting_footing"; }
        if (placement == null || !client.world.isAir(placement)) placement = site();
        if (placement == null) return "blocked_placement";
        var hit = motor.findPlacementHit(placement, block == Items.TORCH);
        if (hit == null) { placement = null; return "blocked_placement"; }
        camera.guide(hit.point(), null);
        if (!camera.canInteract(hit.point()) || motor.currentAimErrorDeg() > 5) return "aligning";
        before = GuiHands.countItem(client.player, block);
        if (motor.placeBlockAgainst(hit.support(), hit.face(), hit.point(), client.player.getInventory().selectedSlot)) {
            placed = block;
            clickedAt = tick;
            return "checking_placement";
        }
        return "aligning";
    }

    private BlockPos site() {
        var player = client.player;
        var feet = player.getBlockPos();
        var front = player.getHorizontalFacing();
        for (var dir : List.of(front, front.rotateYClockwise(), front.rotateYCounterclockwise(), front.getOpposite())) {
            for (int height : new int[]{0, 1, -1}) {
                var place = feet.offset(dir).up(height);
                var support = client.world.getBlockState(place.down());
                if (client.world.isAir(place) && !support.hasBlockEntity() && !Perception.isHazardBlock(support)
                        && support.isSideSolidFullSquare(client.world, place.down(), Direction.UP)
                        && motor.findPlacementHit(place) != null) return place;
            }
        }
        return null;
    }

    String interact(String target, String ref, int tick) {
        if (client.currentScreen != null) return "need_close";
        Landmark station = ref.isBlank() ? closest(target) : scene.find(ref);
        if (station == null) return "blocked_no_station";
        if (!target.isEmpty() && !matches(target, station.kind())) return "blocked_changed";
        BlockPos pos = station.pos();
        if (!station.visible()) return show(station);
        var aim = motor.findAimPoint(pos);
        if (aim == null) return show(station);
        camera.guide(aim, null);
        if (!camera.canInteract(aim) || camera.moving()) return "aligning";
        prior = client.world.getBlockState(pos);
        if (!station.kind().equals(Registries.BLOCK.getId(prior.getBlock()).getPath())) return "blocked_changed";
        if (!(prior.getBlock() instanceof net.minecraft.block.DoorBlock)
                && !prior.isOf(net.minecraft.block.Blocks.CRAFTING_TABLE)
                && !prior.isOf(net.minecraft.block.Blocks.FURNACE)) return "blocked_interaction";
        if (motor.interactBlock(pos)) {
            interacted = pos;
            clickedAt = tick;
            return "checking_interaction";
        }
        return "aligning";
    }
}
