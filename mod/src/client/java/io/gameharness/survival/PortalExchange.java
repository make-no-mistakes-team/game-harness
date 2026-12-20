package io.gameharness.survival;

import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A bucket request and its two independent witnesses: an inventory exchange and the intended cell. */
record PortalExchange(Use use, BlockPos target, Counts before, int tick) {
    enum Use {
        TAKE_LAVA, TAKE_WATER, PLACE_WATER, POUR_LAVA;

        Item held() {
            return switch (this) {
                case TAKE_LAVA, TAKE_WATER -> Items.BUCKET;
                case PLACE_WATER -> Items.WATER_BUCKET;
                case POUR_LAVA -> Items.LAVA_BUCKET;
            };
        }
    }

    record Counts(int empty, int water, int lava) {
        static Counts read(ClientPlayerEntity player) {
            return new Counts(GuiHands.countItem(player, Items.BUCKET),
                GuiHands.countItem(player, Items.WATER_BUCKET), GuiHands.countItem(player, Items.LAVA_BUCKET));
        }

        Counts after(Use use) {
            return switch (use) {
                case TAKE_WATER -> new Counts(empty - 1, water + 1, lava);
                case TAKE_LAVA -> new Counts(empty - 1, water, lava + 1);
                case PLACE_WATER -> new Counts(empty + 1, water - 1, lava);
                case POUR_LAVA -> new Counts(empty + 1, water, lava - 1);
            };
        }
    }

    enum Result { WAIT, CONFIRMED, RETRY, UNRESOLVED }

    Result check(int now, Counts inventory, boolean targetChanged, boolean unchanged) {
        if (now - tick < 3) return Result.WAIT;
        if (targetChanged && before.after(use).equals(inventory)) return Result.CONFIRMED;
        if (now - tick < 18) return Result.WAIT;
        return unchanged && before.equals(inventory) ? Result.RETRY : Result.UNRESOLVED;
    }

    record Aim(int tick, int slot, Use use, BlockPos hit, Direction face, Vec3d eye) {
        boolean follows(Aim previous) {
            return previous != null && previous.tick + 1 == tick && previous.slot == slot
                && use == previous.use && face == previous.face && hit.equals(previous.hit)
                && eye.squaredDistanceTo(previous.eye) < .02 * .02;
        }
    }
}
