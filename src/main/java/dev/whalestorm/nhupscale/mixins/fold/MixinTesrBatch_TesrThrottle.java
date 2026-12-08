package dev.whalestorm.nhupscale.mixins.fold;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.gtnewhorizons.angelica.rendering.tesr.PendingTesrDraws;
import com.gtnewhorizons.angelica.rendering.tesr.TesrBatchRenderer;

/**
 * perf.tesrThrottle: work that is drawn later (a batched template, a pending draw held across block entities) counts
 * as "drew something" for the block entity that queued it.
 */
@Mixin(value = { TesrBatchRenderer.class, PendingTesrDraws.class }, remap = false)
public class MixinTesrBatch_TesrThrottle {

    @Inject(method = "queue", at = @At("HEAD"), require = 0, remap = false)
    private void nhupscale$tesrQueued(CallbackInfo ci) {
        dev.whalestorm.nhupscale.perf.TesrThrottle.queued++;
    }

    @Inject(method = "hold", at = @At("HEAD"), require = 0, remap = false)
    private static void nhupscale$tesrHeld(CallbackInfo ci) {
        dev.whalestorm.nhupscale.perf.TesrThrottle.queued++;
    }
}
