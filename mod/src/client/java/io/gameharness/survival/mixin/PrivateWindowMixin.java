package io.gameharness.survival.mixin;

import io.gameharness.survival.EglDeviceContext;
import io.gameharness.survival.MacCapture;
import io.gameharness.survival.X11Present;
import net.minecraft.client.util.Window;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Window.class)
abstract class PrivateWindowMixin {
    @Inject(method = "close", at = @At("HEAD"))
    private void closePresenter(CallbackInfo ci) {
        X11Present.close();
        EglDeviceContext.close();
    }

    @Shadow public abstract void setFramebufferWidth(int width);
    @Shadow public abstract void setFramebufferHeight(int height);

    // Cocoa can allocate a 2x backing store even for an invisible GLFW
    // window. Keep Minecraft's off-screen texture and GUI at the stream size.
    @Inject(method = {"updateFramebufferSize", "onFramebufferSizeChanged"}, at = @At("HEAD"), cancellable = true)
    private void privateRenderSize(CallbackInfo ci) {
        if (!MacCapture.enabled()) return;
        setFramebufferWidth(MacCapture.WIDTH);
        setFramebufferHeight(MacCapture.HEIGHT);
        ci.cancel();
    }

    @Inject(method = "<init>", at = @At(value = "INVOKE", remap = false,
            target = "Lorg/lwjgl/glfw/GLFW;glfwCreateWindow(IILjava/lang/CharSequence;JJ)J"))
    private void privateWindow(CallbackInfo ci) {
        if (MacCapture.enabled()) {
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
            GLFW.glfwWindowHint(GLFW.GLFW_FOCUSED, GLFW.GLFW_FALSE);
            GLFW.glfwWindowHint(GLFW.GLFW_COCOA_RETINA_FRAMEBUFFER, GLFW.GLFW_FALSE);
            return;
        }
        if (EglDeviceContext.prepare(1280, 720)) {
            GLFW.glfwWindowHint(GLFW.GLFW_CLIENT_API, GLFW.GLFW_NO_API);
        }
    }

    @Redirect(method = "<init>", at = @At(value = "INVOKE", remap = false,
            target = "Lorg/lwjgl/glfw/GLFW;glfwMakeContextCurrent(J)V"))
    private void makePrivateContextCurrent(long handle) {
        if (!EglDeviceContext.makeCurrent()) GLFW.glfwMakeContextCurrent(handle);
    }

    @Redirect(method = "setVsync", at = @At(value = "INVOKE", remap = false,
            target = "Lorg/lwjgl/glfw/GLFW;glfwSwapInterval(I)V"))
    private void setPrivateSwapInterval(int interval) {
        if (!EglDeviceContext.isActive()) GLFW.glfwSwapInterval(interval);
    }
}
