package io.gameharness.bedwars;

import static io.gameharness.bedwars.BedWarsMotion.*;

import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Hand;
import net.minecraft.util.math.Vec3d;

/** Maintains aim on the opponent selected by the model. */
final class BedWarsFight implements BedWarsSkill {
    private final PlayerEntity target;
    private int ticks, lostTicks, swings;

    BedWarsFight(PlayerEntity target) { this.target = target; }

    @Override public Result tick(MinecraftClient client, long tick) {
        if (target.isRemoved()) return new Result(swings > 0, "opponent_lost");
        if (!target.isAlive() || target.isSpectator()) return new Result(swings > 0, "opponent_down");
        if (ticks++ >= 230) return new Result(swings > 0, swings > 0 ? "combat_interval_ended" : "opponent_out_of_reach");
        var player = client.player;
        Vec3d aim = BedWarsTargets.opponentAim(target);
        if (!BedWarsTargets.clearSight(client, aim)) {
            move(client, false, false, brakingAtLedge(client));
            return ++lostTicks > 16 ? new Result(swings > 0, "opponent_obscured") : null;
        }
        lostTicks = 0;
        for (int slot = 0; slot < 9; slot++) {
            if (player.getInventory().getStack(slot).isIn(ItemTags.SWORDS)) {
                player.getInventory().selectedSlot = slot;
                break;
            }
        }
        boolean facing = lookAt(player, aim);
        Vec3d eye = player.getEyePos();
        Vec3d reach = eye.add(player.getRotationVec(1).multiply(player.getEntityInteractionRange()));
        var hit = target.getBoundingBox().raycast(eye, reach);
        boolean aligned = hit.isPresent() && BedWarsTargets.clearSight(client, hit.get());
        if (aligned && player.getAttackCooldownProgress(.5f) >= .92f) {
            client.interactionManager.attackEntity(player, target);
            player.swingHand(Hand.MAIN_HAND);
            swings++;
        }
        Vec3d separation = target.getPos().subtract(player.getPos());
        boolean ledge = nearLedge(client, separation.x, separation.z) || brakingAtLedge(client);
        move(client, facing && separation.horizontalLength() > 2.25, false, ledge);
        return null;
    }
}
