package io.gameharness.survival.mixin;

import io.gameharness.survival.TogetherHost;
import java.net.InetAddress;
import java.net.UnknownHostException;
import net.minecraft.client.network.LanServerPinger;
import net.minecraft.server.integrated.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(IntegratedServer.class)
abstract class TogetherHostMixin {
    @ModifyArg(method = "openToLan", index = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/ServerNetworkIo;bind(Ljava/net/InetAddress;I)V"))
    private InetAddress together$bind(InetAddress address) throws UnknownHostException {
        return TogetherHost.opening((IntegratedServer) (Object) this)
            ? InetAddress.getByAddress(new byte[]{127, 0, 0, 1}) : address;
    }

    @Redirect(method = "openToLan", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/network/LanServerPinger;start()V"))
    private void together$announce(LanServerPinger pinger) {
        // The desktop forwards our private listing. Never broadcast this world to the network.
        if (!TogetherHost.opening((IntegratedServer) (Object) this)) pinger.start();
    }
}
