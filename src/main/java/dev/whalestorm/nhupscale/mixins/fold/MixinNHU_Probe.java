package dev.whalestorm.nhupscale.mixins.fold;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.whalestorm.nhupscale.RenderScale;
import dev.whalestorm.nhupscale.bridge.Dlss;
import dev.whalestorm.nhupscale.probe.Probe;

/** Frame probe: NH Upscale's own world-render begin/end and DLSS evaluation (names as in frameprobe 1.0.0). */
@Mixin(value = { RenderScale.class, Dlss.class }, remap = false)
public class MixinNHU_Probe {

    @Inject(method = "beginWorldRender", at = @At("HEAD"), require = 0)
    private static void nhupscale$probeBeginHead(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.beginWrap("nhupscale.beginWorldRender");
    }

    @Inject(method = "beginWorldRender", at = @At("RETURN"), require = 0)
    private static void nhupscale$probeBeginReturn(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.endWrap("nhupscale.beginWorldRender");
    }

    @Inject(method = "endWorldRenderInner", at = @At("HEAD"), require = 0)
    private static void nhupscale$probeEndHead(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.beginWrap("nhupscale.endWorldRenderInner");
    }

    @Inject(method = "endWorldRenderInner", at = @At("RETURN"), require = 0)
    private static void nhupscale$probeEndReturn(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.endWrap("nhupscale.endWorldRenderInner");
    }

    @Inject(method = "frame", at = @At("HEAD"), require = 0)
    private static void nhupscale$probeDlssHead(CallbackInfoReturnable<Boolean> ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.beginWrap("nhupscale.frame");
    }

    @Inject(method = "frame", at = @At("RETURN"), require = 0)
    private static void nhupscale$probeDlssReturn(CallbackInfoReturnable<Boolean> ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.endWrap("nhupscale.frame");
    }
}
