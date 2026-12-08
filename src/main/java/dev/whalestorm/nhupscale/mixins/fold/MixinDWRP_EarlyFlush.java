package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.pipeline.DeferredWorldRenderingPipeline;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.perf.EarlyFlush;

/** EarlyFlush bit 8: start of Iris's beginLevelRendering (priority 100: before PhotonicsNH's HEAD hook); bit 1: end. */
@Mixin(value = DeferredWorldRenderingPipeline.class, remap = false, priority = 100)
public abstract class MixinDWRP_EarlyFlush {

    @Inject(method = "beginLevelRendering", at = @At("HEAD"), require = 0)
    private void nhupscale$flushBeforeBegin(CallbackInfo ci) {
        EarlyFlush.at(8);
    }

    @Inject(method = "beginLevelRendering", at = @At("RETURN"), require = 0)
    private void nhupscale$flushAfterBegin(CallbackInfo ci) {
        EarlyFlush.at(1);
    }
}
