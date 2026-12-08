package dev.whalestorm.nhupscale.mixins.fold;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.perf.DhPrefill;

/**
 * perf.dhDepthPrefill: DH's opaque LOD call from the HEAD of RenderGlobal.sortAndRender(pass 0) is cancelled and made
 * again at its TAIL (MixinRenderGlobal_DhPrefill), after the real terrain. Priority 500: before any other HEAD hook,
 * so a cancelled call leaves no half-done state behind.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.forge17.RenderHelper", remap = false, priority = 500)
public class MixinDhRenderHelper_DhPrefill {

    @Inject(method = "renderLods()V", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private static void nhupscale$deferLods(CallbackInfo ci) {
        if (DhPrefill.onRenderLodsHead()) ci.cancel();
    }
}
