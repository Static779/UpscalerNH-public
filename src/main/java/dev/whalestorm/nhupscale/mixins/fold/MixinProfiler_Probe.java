package dev.whalestorm.nhupscale.mixins.fold;

import net.minecraft.profiler.Profiler;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.probe.Probe;

/** Frame probe: every vanilla profiler section (startSection / endSection, also used by endStartSection). */
@Mixin(Profiler.class)
public class MixinProfiler_Probe {

    @Inject(method = "startSection", at = @At("HEAD"), require = 1)
    private void nhupscale$probeStart(String name, CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.begin(name);
    }

    @Inject(method = "endSection", at = @At("HEAD"), require = 1)
    private void nhupscale$probeEnd(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.FRAME_PROBE]++;
        Probe.end();
    }
}
