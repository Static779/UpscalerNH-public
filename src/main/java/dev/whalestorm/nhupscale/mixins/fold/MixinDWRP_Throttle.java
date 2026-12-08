package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.pipeline.DeferredWorldRenderingPipeline;
import net.coderbot.iris.pipeline.ShadowRenderer;
import net.coderbot.iris.shadows.ShadowRenderTargets;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import dev.whalestorm.nhupscale.fold.ShadowThrottle;

/**
 * Shadow throttle, pipeline side: the fork's prepareRenderTargets change. The first read of shadowRenderTargets there
 * is the "if (shadowRenderTargets != null)" around the shadow clears and shadow computes; returning null for it on a
 * skipped frame skips exactly that block, as the fork's "&& !skipShadowUpdate" did.
 */
@Mixin(value = DeferredWorldRenderingPipeline.class, remap = false)
public abstract class MixinDWRP_Throttle {

    @Shadow
    @Final
    private ShadowRenderer shadowRenderer;

    @Shadow
    private ShadowRenderTargets shadowRenderTargets;

    @Redirect(
        method = "prepareRenderTargets",
        at = @At(
            value = "FIELD",
            target = "Lnet/coderbot/iris/pipeline/DeferredWorldRenderingPipeline;shadowRenderTargets:Lnet/coderbot/iris/shadows/ShadowRenderTargets;",
            opcode = 180, // GETFIELD
            ordinal = 0),
        require = 1)
    private ShadowRenderTargets nhupscale$shadowClearGate(DeferredWorldRenderingPipeline self) {
        ShadowRenderTargets t = shadowRenderTargets;
        if (!dev.whalestorm.nhupscale.Features.shadowThrottle) return t;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.SHADOW_THROTTLE]++;
        if (t != null && shadowRenderer != null && ShadowThrottle.decideShadowSkip(t.isFullClearRequired()))
            return null;
        return t;
    }
}
