package io.gameharness.survival;

import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import static io.gameharness.survival.CoPilotClient.keyName;
import static io.gameharness.survival.CoPilotClient.say;
import static io.gameharness.survival.GuiHands.RecipeId;

/** A short cooperative Survival objective: gather wood, make a table and craft a pick. */
final class CoPilotPartner {
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final CoPilotCrafting crafting;
    private final String returnKey;
    private BlockPos log;
    private BlockPos table;
    private BlockPos placement;
    private int tick;
    private int lastCut;
    private int nextUse;
    private String previousHint = "";
    private int repeatHintAt;
    private int nextHintAt;
    private boolean finished;

    CoPilotPartner(MinecraftClient client, Motor motor, Perception perception, String returnKey) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.crafting = new CoPilotCrafting(client);
        this.returnKey = returnKey;
    }

    void yieldControl() {
        log = null;
        placement = null;
        motor.clearAim();
        crafting.interrupt();
    }

    boolean finished() { return finished; }

    void renderFrame() {
        if (client.currentScreen == null) motor.steerFrame();
        else crafting.frame();
    }

    boolean miningTargetUnderCursor() {
        return log != null && client.crosshairTarget instanceof BlockHitResult hit
            && hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(log)
            && client.world.getBlockState(log).isIn(BlockTags.LOGS)
            && client.player.getEyePos().distanceTo(hit.getPos()) <= client.player.getBlockInteractionRange();
    }

    void tick(int now) {
        tick = now;
        if (client.currentScreen != null) {
            log = null;
            motor.clearAim();
            crafting.tick(now);
            return;
        }
        crafting.screenClosed();
        var player = client.player;
        if (GuiHands.countItem(player, Items.WOODEN_PICKAXE) > 0) {
            motor.clearAim();
            log = null;
            finished = true;
            say(client, "Деревянная кирка готова! Нажми " + returnKey + ", чтобы забрать мышь.");
            return;
        }
        if (tick % 3 == 0) perception.tick(tick);
        if (client.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                && client.world.getBlockState(hit.getBlockPos()).isOf(Blocks.CRAFTING_TABLE)) {
            table = hit.getBlockPos();
        }
        if (table != null && (!player.getBlockPos().isWithinDistance(table, 6)
                || !client.world.getBlockState(table).isOf(Blocks.CRAFTING_TABLE))) table = null;

        var step = CraftCapacity.plan(player.getInventory(), player.currentScreenHandler,
            RecipeId.WOODEN_PICKAXE, 1, table != null);
        if (step.blocker() != null && !CraftCapacity.FULL.equals(step.blocker())) {
            harvest();
            return;
        }

        log = null;
        if (step.blocker() != null) {
            motor.clearAim();
            hint("Освободи пару мест для крафта.");
        } else if (!step.recipe().needsTable) {
            motor.clearAim();
            if (crafting.askForInventory(tick, table != null)) {
                say(client, "Капитан, открой инвентарь (" + keyName(client.options.inventoryKey)
                    + "). Я сделаю заготовки для кирки.");
            }
        } else if (table != null) {
            if (tick < nextUse) return;
            if (motor.findAimPoint(table) == null) {
                motor.clearAim();
                hint("Подойди поближе к верстаку.");
            } else if (motor.interactBlock(table)) {
                crafting.expectTable(tick);
                nextUse = tick + 20;
            }
        } else {
            placeTable();
        }
    }

    private void harvest() {
        if (log != null && !client.world.getBlockState(log).isIn(BlockTags.LOGS)) {
            lastCut = tick;
            log = null;
        }
        if (log == null || motor.findAimPoint(log) == null) log = visibleLog();
        if (log == null) {
            motor.clearAim();
            if (tick - lastCut > 30) hint("Подойди к дереву и остановись рядом со стволом.");
            return;
        }
        motor.lookAtPoint(motor.findAimPoint(log), Motor.LookMode.NORMAL);
    }

    private BlockPos visibleLog() {
        var player = client.player;
        Vec3d eye = player.getEyePos();
        Vec3d facing = player.getRotationVec(1);
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (BlockPos candidate : perception.observedLogs()) {
            if (candidate.getY() < player.getBlockY() || !candidate.isWithinDistance(player.getBlockPos(), 6)) continue;
            Vec3d delta = Vec3d.ofCenter(candidate).subtract(eye);
            double dot = facing.dotProduct(delta.normalize());
            if (dot < 0.25 || !client.world.getBlockState(candidate).isIn(BlockTags.LOGS)) continue;
            double score = delta.length() + 2 * (1 - dot);
            if (score < bestScore && motor.findAimPoint(candidate) != null) {
                best = candidate;
                bestScore = score;
            }
        }
        return best;
    }

    private void placeTable() {
        var player = client.player;
        if (placement != null && client.world.getBlockState(placement).isOf(Blocks.CRAFTING_TABLE)) {
            table = placement;
            placement = null;
            return;
        }
        if (tick < nextUse) return;
        if (!player.getMainHandStack().isOf(Items.CRAFTING_TABLE)) {
            motor.clearAim();
            int slot = motor.findHotbarItem(Items.CRAFTING_TABLE);
            if (slot < 0) hint("Переложи верстак на панель и выбери его.");
            else hint("Выбери верстак (" + keyName(client.options.hotbarKeys[slot]) + "). Я поставлю его перед нами.");
            return;
        }
        if (placement == null) placement = player.getBlockPos().offset(player.getHorizontalFacing());
        BlockPos ground = placement.down();
        var support = client.world.getBlockState(ground);
        if (!client.world.isAir(placement) || !support.isSideSolidFullSquare(client.world, ground, Direction.UP)
                || client.world.getBlockState(ground).hasBlockEntity()
                || player.getBoundingBox().intersects(Vec3d.of(placement), Vec3d.of(placement).add(1, 1, 1))) {
            motor.clearAim();
            placement = null;
            hint("Нужна ровная площадка перед нами. Сделай пару шагов.");
            return;
        }
        if (motor.placeBlockAgainst(ground, Direction.UP, Vec3d.ofCenter(ground).add(0, .5, 0), player.getInventory().selectedSlot)) {
            nextUse = tick + 8;
        }
    }

    private void hint(String text) {
        if (tick < nextHintAt || (previousHint.equals(text) && tick < repeatHintAt)) return;
        say(client, text);
        previousHint = text;
        nextHintAt = tick + 60;
        repeatHintAt = tick + 600;
    }
}
