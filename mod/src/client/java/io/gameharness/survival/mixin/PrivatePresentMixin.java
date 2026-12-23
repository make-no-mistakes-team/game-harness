package io.gameharness.survival.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import io.gameharness.survival.X11Present;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(RenderSystem.class)
abstract class PrivatePresentMixin {
    // Keep vanilla's polling, render queue, frame limit and input handling.
    @Redirect(method = "flipFrame", remap = false, at = @At(value = "INVOKE",
            target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V"))
    private static void presentWindow(long handle) {
        if (!X11Present.present(handle)) GLFW.glfwSwapBuffers(handle);
    }
}
