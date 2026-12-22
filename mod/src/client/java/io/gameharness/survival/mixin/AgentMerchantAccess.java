package io.gameharness.survival.mixin;

import net.minecraft.client.gui.screen.ingame.MerchantScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Which offers vanilla is drawing and which row is selected. */
@Mixin(MerchantScreen.class)
public interface AgentMerchantAccess {
    @Accessor("indexStartOffset") int agent$firstOffer();
    @Accessor("selectedIndex") int agent$selectedOffer();
}
