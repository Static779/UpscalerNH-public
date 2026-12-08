package dev.whalestorm.nhupscale.mixins.early;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.bridge.FrameGen;

/**
 * func_147120_f ("resetSize" in MCP, really "update the display") = Display.update() + window-resize check, once per
 * frame (also on loading screens). When presentation through Vulkan is on, FrameGen presents the back buffer at HEAD
 * and makes lwjgl3ify skip only its SDL_GL_SwapWindow; RETURN restores the flag. Nothing is cancelled, so event
 * pumping, resizing and other mods' hooks run as before.
 */
@Mixin(Minecraft.class)
public class MixinMinecraft_Present {

    @Inject(method = "func_147120_f", at = @At("HEAD"), remap = false)
    private void nhupscale$present(CallbackInfo ci) {
        if (!FrameGen.hookNeeded()) return; // feature off and no presenter running: OpenGL presents, nothing here
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_GEN]++;
        FrameGen.beforeDisplayUpdate((Minecraft) (Object) this);
    }

    @Inject(method = "func_147120_f", at = @At("RETURN"), remap = false)
    private void nhupscale$afterPresent(CallbackInfo ci) {
        if (!FrameGen.swapSuppressed()) return; // only undoes what the HEAD hook did this frame
        FrameGen.afterDisplayUpdate();
    }

    /**
     * shutdownMinecraftApplet: the game is closing (render thread, GL still current). A live swapchain / FSR
     * presenter left to process exit hangs the exit, so it is torn down here, before the window goes away.
     */
    @Inject(method = "func_71405_e", at = @At("HEAD"), remap = false)
    private void nhupscale$shutdown(CallbackInfo ci) {
        FrameGen.gameClosing();
    }
}
