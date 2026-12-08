package dev.whalestorm.nhupscale.mixins.early;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.DhCompat;

/**
 * Distant Horizons with a shader pack: the same un-jittered LOD projection is also pushed into
 * GLSM (gl_ProjectionMatrix / ftransform) by IrisLodRenderProgram.fillUniformData. Jitter it right
 * after the push (skipped during the shadow pass).
 */
@Pseudo
@Mixin(targets = "net.coderbot.iris.compat.dh.IrisLodRenderProgram", remap = false)
public class MixinIrisLodProgram_Jitter {

    @Inject(
        method = "fillUniformData",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/compat/dh/LodRendererEvents;pushDhMatrices(Lorg/joml/Matrix4fc;Lorg/joml/Matrix4fc;)V",
            shift = At.Shift.AFTER),
        require = 0)
    private void nhupscale$jitterLodProgram(CallbackInfo ci) {
        if (dev.whalestorm.nhupscale.Features.dhMatrixFix) {
            dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DH_MATRIX_FIX]++;
            DhCompat.uploadMissingDhMatrices(this); // Angelica 2.2.47 drops dhProjection when the pack has no shadows
        }
        if (dev.whalestorm.nhupscale.Features.dhLod) {
            dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DH_LOD]++;
            DhCompat.onIrisLodProgramProjection();
        }
    }
}
