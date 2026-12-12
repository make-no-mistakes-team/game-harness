package io.gameharness.survival;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import static io.gameharness.survival.CoPilotClient.keyName;
import static io.gameharness.survival.CoPilotClient.say;
import static io.gameharness.survival.CoPilotPlan.Stock;
import static io.gameharness.survival.CoPilotPlan.Work;

/** The captain owns the route. Advice selects a skill, never a click or an unobserved block. */
final class CoPilotPartner implements AutoCloseable {
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final CoPilotCrafting crafting;
    private final CoPilotAdvisor advisor = new CoPilotAdvisor();
    private final Work goal = Work.goal(System.getProperty("gh.copilot.goal", "iron_pickaxe"));
    private final String returnKey;
    private final Map<Work, BlockPos> resources = new EnumMap<>(Work.class);
    private BlockPos target;
    private Block targetBlock;
    private BlockPos table;
    private BlockPos furnace;
    private BlockPos placement;
    private int tick;
    private int nextUse;
    private int nextScan;
    private int lastCut;
    private int nextHint;
    private int repeatHint;
    private String previousHint = "";
    private Work selected;
    private int horizontal;
    private int vertical;
    private boolean finished;
    private boolean wasInScreen;

    CoPilotPartner(MinecraftClient client, Motor motor, Perception perception, String returnKey) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.crafting = new CoPilotCrafting(client);
        this.returnKey = returnKey;
    }

    String goalName() { return goal.recipe().output.getName().getString(); }
    boolean finished() { return finished; }
    boolean steering() { return horizontal != 0 || vertical != 0; }
    String craftingStatus() { return crafting.banner(); }

    void yieldControl() {
        target = null;
        placement = null;
        motor.clearAim();
        crafting.interrupt();
    }

    @Override public void close() {
        yieldControl();
        advisor.close();
    }

    void renderFrame() {
        if (client.currentScreen == null) motor.steerFrame();
        else crafting.frame();
    }

    boolean miningTargetUnderCursor() {
        return target != null && client.crosshairTarget instanceof BlockHitResult hit
            && hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(target)
            && client.world.getBlockState(target).isOf(targetBlock)
            && client.player.getEyePos().distanceTo(hit.getPos()) <= client.player.getBlockInteractionRange();
    }

    private int direction(int positive, int negative) {
        long window = client.getWindow().getHandle();
        return (InputUtil.isKeyPressed(window, positive) ? 1 : 0) - (InputUtil.isKeyPressed(window, negative) ? 1 : 0);
    }

    private String movement() {
        var keys = client.options;
        if (steering()) return "turning";
        if (keys.forwardKey.isPressed()) return "forward";
        if (keys.backKey.isPressed()) return "back";
        if (keys.leftKey.isPressed()) return "left";
        if (keys.rightKey.isPressed()) return "right";
        return keys.sneakKey.isPressed() ? "digging" : "standing";
    }

    void observe(int now) {
        tick = now;
        crafting.screenClosed(tick);
        if (wasInScreen) {
            selected = null;
            wasInScreen = false;
        }
        var player = client.player;
        if (GuiHands.countItem(player, goal.recipe().output) > 0) {
            finished = true;
            close();
            say(client, goalName() + " в инвентаре! " + returnKey + " — забрать мышь.");
            return;
        }
        horizontal = direction(GLFW.GLFW_KEY_RIGHT, GLFW.GLFW_KEY_LEFT);
        vertical = direction(GLFW.GLFW_KEY_DOWN, GLFW.GLFW_KEY_UP);
        if (steering()) {
            target = null;
            placement = null;
            motor.lookAtAngles(player.getYaw() + horizontal * 15, MathHelper.clamp(player.getPitch() + vertical * 11,
                -84, 84), Motor.LookMode.NORMAL);
        }
        if (tick % 3 == 0) perception.tick(tick);
        if (tick % 6 != 0 && selected != null) return;
        table = station(table, Blocks.CRAFTING_TABLE, perception.observedTables());
        BlockPos previousFurnace = furnace;
        furnace = station(furnace, Blocks.FURNACE, perception.observedFurnaces());
        if (previousFurnace != null && !previousFurnace.equals(furnace)) crafting.forgetFurnace();
        resources.clear();
        observeResource(Work.WOOD, perception.observedLogs());
        observeResource(Work.STONE, perception.observedStone());
        observeResource(Work.COAL, perception.observedCoal());
        observeResource(Work.IRON, perception.observedIron());
        Map<Work, Double> distances = new EnumMap<>(Work.class);
        resources.forEach((kind, pos) -> distances.put(kind, player.getEyePos().distanceTo(Vec3d.ofCenter(pos))));
        var stock = Stock.read(player, table != null, furnace != null, crafting.cooking());
        var options = CoPilotPlan.options(goal, stock, distances);
        Work choice = advisor.choose(client, goal, movement(), options, distances, tick);
        String tip = advisor.takeTip();
        if (tip != null && !tip.isBlank()) hint(tip);
        if (choice == Work.SCOUT && resources.containsKey(options.getFirst())) choice = options.getFirst();
        if (selected != choice) {
            target = null;
            placement = null;
            motor.clearAim();
        }
        crafting.reconsider(choice);
        selected = choice;
    }

    private BlockPos station(BlockPos current, Block block, Set<BlockPos> known) {
        var feet = client.player.getBlockPos();
        if (current != null && current.isWithinDistance(feet, 8) && client.world.getBlockState(current).isOf(block)) return current;
        BlockPos best = null;
        for (BlockPos pos : known) {
            if (!pos.isWithinDistance(feet, 8) || !client.world.getBlockState(pos).isOf(block)) continue;
            if (best == null || pos.getSquaredDistance(feet) < best.getSquaredDistance(feet)) best = pos;
        }
        return best;
    }

    private void observeResource(Work kind, Set<BlockPos> known) {
        var player = client.player;
        Vec3d eye = player.getEyePos();
        Vec3d facing = player.getRotationVec(1);
        double best = Double.POSITIVE_INFINITY;
        for (BlockPos pos : known) {
            Vec3d delta = Vec3d.ofCenter(pos).subtract(eye);
            if (delta.lengthSquared() > 24 * 24 || underfoot(pos)) continue;
            double dot = facing.dotProduct(delta.normalize());
            if (dot < .1) continue;
            double score = delta.length() + 3 * (1 - dot);
            if (score >= best || !matches(kind, client.world.getBlockState(pos))) continue;
            if (motor.findAimPoint(pos) == null) {
                if (score + 30 >= best || !visible(pos)) continue;
                score += 30;
            }
            resources.put(kind, pos);
            best = score;
        }
    }

    private boolean visible(BlockPos pos) {
        var player = client.player;
        var hit = client.world.raycast(new net.minecraft.world.RaycastContext(player.getEyePos(), Vec3d.ofCenter(pos),
            net.minecraft.world.RaycastContext.ShapeType.OUTLINE, net.minecraft.world.RaycastContext.FluidHandling.ANY, player));
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos);
    }

    private boolean underfoot(BlockPos pos) {
        return pos.getY() < client.player.getBlockY()
            && client.player.getBoundingBox().offset(0, -1, 0).intersects(new net.minecraft.util.math.Box(pos));
    }

    private static boolean matches(Work kind, BlockState state) {
        return switch (kind) {
            case WOOD -> state.isIn(BlockTags.LOGS);
            case STONE -> state.isOf(Blocks.STONE) || state.isOf(Blocks.DEEPSLATE) || state.isOf(Blocks.BLACKSTONE);
            case COAL -> state.isIn(BlockTags.COAL_ORES);
            case IRON -> state.isIn(BlockTags.IRON_ORES);
            default -> false;
        };
    }

    void tick(int now) {
        tick = now;
        if (client.currentScreen != null) {
            wasInScreen = true;
            target = null;
            motor.clearAim();
            crafting.tick(tick);
            return;
        }
        if (finished || selected == null) return;
        if (target != null && !client.world.getBlockState(target).isOf(targetBlock)) {
            target = null;
            lastCut = tick;
            motor.clearAim();
        }
        if (client.options.sneakKey.isPressed()) {
            digAhead();
            return;
        }
        if (target != null && selected.mining() && matches(selected, client.world.getBlockState(target))
                && mine(target)) return;
        target = null;
        if (selected.mining() || selected == Work.SCOUT) {
            gather();
            return;
        }
        if (tick < nextUse || !crafting.ready(tick)) return;
        if (selected == Work.SMELT) {
            useStation(Items.FURNACE, furnace);
            return;
        }
        var player = client.player;
        var step = CraftCapacity.plan(player.getInventory(), player.currentScreenHandler,
            selected.recipe(), 1, table != null);
        if (step.blocker() != null || step.recipe() == null) {
            motor.clearAim();
            hint(CraftCapacity.FULL.equals(step.blocker()) ? "Освободи пару мест для крафта." : "Проверь материалы для крафта.");
        } else if (!step.recipe().needsTable) {
            motor.clearAim();
            crafting.ask(tick, selected, table != null, null, "Приготовлю материалы.");
        } else {
            useStation(Items.CRAFTING_TABLE, table);
        }
    }

    private void gather() {
        if (pointToDrops()) return;
        BlockPos pos = resources.get(selected);
        if (pos != null && matches(selected, client.world.getBlockState(pos))) {
            if (motor.findAimPoint(pos) != null) {
                mine(pos);
                return;
            }
            if (visible(pos)) {
                motor.lookAtPoint(Vec3d.ofCenter(pos), Motor.LookMode.NORMAL);
                hint("Вижу " + resourceName(selected) + ". Подойди ближе.");
                return;
            }
        }
        if (tick - lastCut < 35) return;
        if (selected == Work.SCOUT && tick >= nextScan) {
            nextScan = tick + 52;
            motor.lookAtAngles(client.player.getYaw() + 50, 8, Motor.LookMode.SCAN);
        } else if (selected != Work.SCOUT) {
            motor.clearAim();
        }
        if (selected == Work.IRON) hint("Ищем железо. Веди к пещере. Зажми Shift у стены, чтобы сделать ступеньку.");
        else if (selected == Work.STONE) hint("Подойди к камню. На земле можно зажать Shift, я прокопаю ступеньку.");
        else if (selected == Work.WOOD) hint("Подойди к дереву и остановись рядом со стволом.");
        else if (selected == Work.COAL) hint("Подойди к углю для плавки.");
    }

    // The partner can expose the next block much faster than a stationary captain collects drops.
    private boolean pointToDrops() {
        if (!selected.mining() || lastCut == 0 || tick - lastCut > 160) return false;
        int count = 0;
        Vec3d closest = null;
        for (var drop : perception.visibleDrops()) {
            if (drop.isRemoved() || drop.squaredDistanceTo(client.player) > 36) continue;
            var stack = drop.getStack();
            boolean useful = switch (selected) {
                case STONE -> stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE)
                    || stack.isOf(Items.BLACKSTONE);
                case WOOD -> stack.isIn(ItemTags.LOGS);
                case IRON -> stack.isOf(Items.RAW_IRON);
                case COAL -> stack.isOf(Items.COAL);
                default -> false;
            };
            if (!useful) continue;
            if (closest == null) closest = drop.getPos();
            count += stack.getCount();
        }
        if (closest == null || count < (selected == Work.STONE ? 3 : 1)) return false;
        motor.lookAtPoint(closest, Motor.LookMode.NORMAL);
        hint("Подбери " + resourceName(selected) + " на земле. Для этого подойди к предметам.");
        return true;
    }

    private static String resourceName(Work work) {
        return switch (work) {
            case IRON -> "железо";
            case COAL -> "уголь";
            case WOOD -> "дерево";
            default -> "камень";
        };
    }

    private boolean mine(BlockPos pos) {
        if (underfoot(pos)) return false;
        var state = client.world.getBlockState(pos);
        if (state.isAir() || !state.getFluidState().isEmpty() || state.hasBlockEntity()) return false;
        Vec3d face = motor.findAimPoint(pos);
        if (face == null) return false;
        var player = client.player;
        if (state.isToolRequired() && !player.getMainHandStack().isSuitableFor(state)) {
            for (int i = 0; i < 9; i++) {
                if (player.getInventory().getStack(i).isSuitableFor(state)) {
                    player.getInventory().selectedSlot = i;
                    break;
                }
            }
            if (!player.getMainHandStack().isSuitableFor(state)) {
                for (int i = 9; i < 36; i++) {
                    var stack = player.getInventory().getStack(i);
                    if (stack.isSuitableFor(state)) {
                        crafting.ask(tick, selected, table != null, stack.getItem(), "Достану инструмент на панель.");
                        return false;
                    }
                }
                hint("Здесь нужна подходящая кирка.");
                return false;
            }
        }
        target = pos;
        targetBlock = state.getBlock();
        motor.lookAtPoint(face, Motor.LookMode.NORMAL);
        return true;
    }

    private void digAhead() {
        var feet = client.player.getBlockPos();
        var front = feet.offset(client.player.getHorizontalFacing());
        target = null;
        for (var pos : List.of(front.up(), front, front.down())) {
            var state = client.world.getBlockState(pos);
            if (state.isAir() || state.isReplaceable()) continue;
            if (state.isIn(BlockTags.DIRT) || state.isOf(Blocks.GRAVEL) || state.isIn(BlockTags.LEAVES)
                    || matches(Work.STONE, state) || matches(Work.COAL, state) || matches(Work.IRON, state)) {
                mine(pos);
            }
            return;
        }
    }

    private void useStation(Item item, BlockPos pos) {
        if (pos != null) {
            if (motor.findAimPoint(pos) == null) {
                motor.lookAtPoint(Vec3d.ofCenter(pos), Motor.LookMode.NORMAL);
                hint("Подойди ближе: " + item.getName().getString() + ".");
            } else if (motor.interactBlock(pos)) {
                crafting.expectStation(tick, selected);
                nextUse = tick + 15;
            }
            return;
        }
        int slot = motor.findHotbarItem(item);
        if (slot < 0) {
            motor.clearAim();
            if (GuiHands.countItem(client.player, item) > 0)
                crafting.ask(tick, selected, table != null, item, "Переложу на панель: " + item.getName().getString() + ".");
            return;
        }
        if (!client.player.getMainHandStack().isOf(item)) {
            motor.clearAim();
            hint("Выбери " + item.getName().getString() + " (" + keyName(client.options.hotbarKeys[slot]) + "). Я поставлю его рядом.");
            return;
        }
        if (placement == null) placement = site();
        if (placement == null) {
            motor.clearAim();
            hint("Нужна ровная площадка. Сделай пару шагов.");
            return;
        }
        if (motor.placeBlockAt(placement, slot)) {
            if (item == Items.FURNACE) furnace = placement;
            else table = placement;
            placement = null;
            nextUse = tick + 8;
        }
    }

    private BlockPos site() {
        var player = client.player;
        var feet = player.getBlockPos();
        var front = player.getHorizontalFacing();
        for (var dir : List.of(front, front.rotateYClockwise(), front.rotateYCounterclockwise(), front.getOpposite())) {
            for (int height : new int[]{0, 1, -1}) {
                var place = feet.offset(dir).up(height);
                var support = client.world.getBlockState(place.down());
                if (client.world.isAir(place) && !support.hasBlockEntity()
                        && support.isSideSolidFullSquare(client.world, place.down(), Direction.UP)
                        && motor.findPlacementHit(place) != null) return place;
            }
        }
        return null;
    }

    private void hint(String text) {
        if (tick < nextHint || previousHint.equals(text) && tick < repeatHint) return;
        say(client, text);
        previousHint = text;
        nextHint = tick + 90;
        repeatHint = tick + 600;
    }
}
