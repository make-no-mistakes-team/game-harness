package io.gameharness.bedwars.mixin;

import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(MinecraftClient.class)
public interface BedWarsClientAccess {
    @Invoker("doAttack") boolean bedwars$attack();
    @Invoker("doItemUse") void bedwars$use();
}
