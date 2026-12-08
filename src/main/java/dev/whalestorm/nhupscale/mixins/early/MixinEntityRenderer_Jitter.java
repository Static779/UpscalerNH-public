package dev.whalestorm.nhupscale.mixins.early;

import net.minecraft.client.renderer.EntityRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.FrameState;

/**
 * Phase 3: capture the world camera's matrices and add the sub-pixel jitter to every vanilla
 * perspective (world in setupCameraTransform; the hand in renderHand when shaders are off).
 * Angelica already @ModifyArg's the same gluPerspective call (captureFov); both coexist.
 */
@Mixin(EntityRenderer.class)
public class MixinEntityRenderer_Jitter {

    @Inject(
        method = "setupCameraTransform",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/util/glu/Project;gluPerspective(FFFF)V",
            shift = At.Shift.AFTER,
            remap = false))
    private void nhupscale$worldProjection(float partialTicks, int pass, CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.upscaler) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.UPSCALER]++;
        FrameState.onWorldProjection();
    }

    @Inject(method = "setupCameraTransform", at = @At("TAIL"))
    private void nhupscale$worldModelView(float partialTicks, int pass, CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.upscaler) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.UPSCALER]++;
        FrameState.onWorldModelView();
    }

    /** Last moment the scene's depth exists: renderWorld clears depth right before the vanilla hand. */
    @Inject(
        method = "renderWorld",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glClear(I)V", ordinal = 1, remap = false),
        require = 0)
    private void nhupscale$beforeHandDepthClear(float partialTicks, long finishTimeNano, CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.upscaler) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.UPSCALER]++;
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getMinecraft();
        if (dev.whalestorm.nhupscale.UpscaleConfig.debugMotion || dev.whalestorm.nhupscale.MotionVectors.probeRequested
            || dev.whalestorm.nhupscale.bridge.Dlss.active()) {
            dev.whalestorm.nhupscale.MotionVectors.run(mc, mc.getFramebuffer(), true);
        }
    }

    @Inject(
        method = "renderHand",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/util/glu/Project;gluPerspective(FFFF)V",
            shift = At.Shift.AFTER,
            remap = false))
    private void nhupscale$handProjection(float partialTicks, int pass, CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.upscaler) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.UPSCALER]++;
        FrameState.onHandProjection();
    }
}
