package dev.whalestorm.nhupscale.mixins.early;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.FrameState;

/**
 * Phase 3: with a shader pack, Iris draws the hand with its own projection (HandRenderer.setupGlState,
 * Angelica 2.2.47 line 58). Jitter it right before it switches back to MODELVIEW (second
 * glMatrixMode call in that method), while PROJECTION is still the current matrix.
 */
@Pseudo
@Mixin(targets = "net.coderbot.iris.pipeline.HandRenderer", remap = false)
public class MixinIrisHandRenderer_Jitter {

    @Inject(
        method = "setupGlState",
        at = @At(
            value = "INVOKE",
            target = "Lcom/gtnewhorizons/angelica/glsm/GLSMMatrices;glMatrixMode(I)V",
            ordinal = 1),
        require = 0)
    private void nhupscale$jitterIrisHand(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.upscaler) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.UPSCALER]++;
        FrameState.onHandProjection();
    }
}
