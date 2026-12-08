package dev.whalestorm.nhupscale.mixins.early;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.DhCompat;

/**
 * Distant Horizons: DH is about to clear its depth texture and draw a LOD pass. DH updates its render
 * parameters before its early returns (renderer off, level not ready), so this - not matching matrices - is
 * the proof that the LOD depth texture holds this frame's LODs.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.render.openGl.GlDhMetaRenderer", remap = false)
public class MixinDhMetaRenderer {

    @Inject(method = "runRenderPassSetup", at = @At("HEAD"), require = 0)
    private void nhupscale$beforeLodPass(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.dhLod) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DH_LOD]++;
        DhCompat.onDhPassSetup();
    }
}
