package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.postprocess.FinalPassRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.fold.VrsManager;

/** VRS: the final pass writes the presented image, so VRS is off there whatever the config says (fork f00144bc). */
@Mixin(value = FinalPassRenderer.class, remap = false)
public class MixinFinalPassRenderer_Vrs {

    @Inject(
        method = "renderFinalPass",
        at = @At(value = "INVOKE", target = "Lnet/coderbot/iris/postprocess/FullScreenQuadRenderer;renderQuad()V"),
        require = 1)
    private void nhupscale$vrsOffForFinal(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.vrs) return;
        VrsManager.endPass();
    }
}
