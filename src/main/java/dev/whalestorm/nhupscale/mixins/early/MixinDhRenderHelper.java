package dev.whalestorm.nhupscale.mixins.early;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.DhCompat;
import dev.whalestorm.nhupscale.perf.DhTimer;

/**
 * Distant Horizons (1.7.10 port): right after DH has drawn its LODs (opaque pass from RenderGlobal, and
 * the deferred pass used with shader packs). With a shader pack the LOD depth is gone again by the time
 * our motion pass runs, so DhCompat takes a copy here.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.forge17.RenderHelper", remap = false)
public class MixinDhRenderHelper {

    // Perf overlay: GPU time of the LOD passes (no-op while the overlay is off). The RETURN timer hooks are declared
    // before the depth-snapshot hooks so the snapshot copy is not counted as DH time.
    @Inject(method = "renderLods", at = @At("HEAD"), require = 0)
    private static void nhupscale$timeLods(CallbackInfo ci) {
        DhTimer.begin();
    }

    @Inject(method = "renderLods", at = @At("RETURN"), require = 0)
    private static void nhupscale$timeLodsEnd(CallbackInfo ci) {
        DhTimer.end();
    }

    @Inject(method = "renderDeferredLods", at = @At("HEAD"), require = 0)
    private static void nhupscale$timeDeferred(CallbackInfo ci) {
        DhTimer.begin();
    }

    @Inject(method = "renderDeferredLods", at = @At("RETURN"), require = 0)
    private static void nhupscale$timeDeferredEnd(CallbackInfo ci) {
        DhTimer.end();
    }

    @Inject(method = "renderLods", at = @At("RETURN"), require = 0)
    private static void nhupscale$afterLods(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.dhLod) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DH_LOD]++;
        DhCompat.afterDhPass(false);
    }

    @Inject(method = "renderDeferredLods", at = @At("RETURN"), require = 0)
    private static void nhupscale$afterDeferredLods(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.dhLod) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DH_LOD]++;
        DhCompat.afterDhPass(true);
    }
}
