package io.gameharness.survival.mixin;

import net.minecraft.client.network.ClientPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The agent uses a dedicated sprint key, not vanilla's forward double-tap gesture. */
@Mixin(ClientPlayerEntity.class)
public interface AgentSprintAccess {
    @Accessor("ticksLeftToDoubleTapSprint") void agent$setSprintTapTicks(int ticks);
}
