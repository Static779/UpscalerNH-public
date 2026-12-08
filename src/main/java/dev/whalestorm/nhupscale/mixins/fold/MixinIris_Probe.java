package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.pipeline.ShadowRenderer;
import net.coderbot.iris.postprocess.CompositeRenderer;
import net.coderbot.iris.postprocess.FinalPassRenderer;
import net.coderbot.iris.shadows.ShadowCompositeRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.probe.Probe;

/**
 * Frame probe: Iris methods timed as wrapped sections (own stack, see Probe). Section names as in frameprobe 1.0.0.
 * One mixin class for four targets; each handler only matches the method its target class has.
 */
@Mixin(
    value = { CompositeRenderer.class, ShadowCompositeRenderer.class, FinalPassRenderer.class, ShadowRenderer.class },
    remap = false)
public class MixinIris_Probe {

    @Inject(method = "renderAll", at = @At("HEAD"), require = 0)
    private void nhupscale$probeRenderAllHead(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.beginWrap("iris.renderAll");
    }

    @Inject(method = "renderAll", at = @At("RETURN"), require = 0)
    private void nhupscale$probeRenderAllReturn(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.endWrap("iris.renderAll");
    }

    @Inject(method = "renderFinalPass", at = @At("HEAD"), require = 0)
    private void nhupscale$probeFinalHead(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.beginWrap("iris.renderFinalPass");
    }

    @Inject(method = "renderFinalPass", at = @At("RETURN"), require = 0)
    private void nhupscale$probeFinalReturn(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.endWrap("iris.renderFinalPass");
    }

    @Inject(method = "renderShadows", at = @At("HEAD"), require = 0)
    private void nhupscale$probeShadowsHead(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.beginWrap("iris.renderShadows");
    }

    @Inject(method = "renderShadows", at = @At("RETURN"), require = 0)
    private void nhupscale$probeShadowsReturn(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.endWrap("iris.renderShadows");
    }
}
