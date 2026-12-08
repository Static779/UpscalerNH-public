package dev.whalestorm.nhupscale.mixins.early;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.EntityRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.RenderScale;

/**
 * Brackets the call to renderWorld inside updateCameraAndRender: shrink before, upscale after.
 * Angelica's shader pipeline (including the pack's final pass) runs entirely inside renderWorld,
 * and the HUD is drawn after it, so the HUD stays at native resolution.
 */
@Mixin(EntityRenderer.class)
public class MixinEntityRenderer_RenderScale {

    @Inject(
        method = "updateCameraAndRender",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/EntityRenderer;renderWorld(FJ)V"))
    private void nhupscale$beforeRenderWorld(float partialTicks, CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.upscaler) return; // feature switch: native path, nothing else runs
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.UPSCALER]++;
        RenderScale.beginWorldRender(Minecraft.getMinecraft(), partialTicks);
    }

    @Inject(
        method = "updateCameraAndRender",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/EntityRenderer;renderWorld(FJ)V",
            shift = At.Shift.AFTER))
    private void nhupscale$afterRenderWorld(float partialTicks, CallbackInfo ci) {
        if (RenderScale.frameOpen()) RenderScale.endWorldRender(Minecraft.getMinecraft());
        if (dev.whalestorm.nhupscale.bridge.FrameGen.hookNeeded())
            dev.whalestorm.nhupscale.bridge.FrameGen.afterWorld(Minecraft.getMinecraft());
    }
}
