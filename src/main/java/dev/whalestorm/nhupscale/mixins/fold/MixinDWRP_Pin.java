package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.pipeline.DeferredWorldRenderingPipeline;
import net.coderbot.iris.rendertarget.RenderTargets;
import net.coderbot.iris.shaderpack.PackDirectives;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.gtnewhorizons.angelica.glsm.texture.DepthBufferFormat;

import dev.whalestorm.nhupscale.fold.DynresPin;

/** Dynres pinning: Iris sizes its render targets from the allocated (max) size; resizes are counted either way. */
@Mixin(value = DeferredWorldRenderingPipeline.class, remap = false)
public abstract class MixinDWRP_Pin {

    @Redirect(
        method = "prepareRenderTargets",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/rendertarget/RenderTargets;resizeIfNeeded(IIIILcom/gtnewhorizons/angelica/glsm/texture/DepthBufferFormat;Lnet/coderbot/iris/shaderpack/PackDirectives;)Z"),
        require = 1)
    private boolean nhupscale$pinResize(RenderTargets targets, int depthVersion, int depthTex, int w, int h,
        DepthBufferFormat format, PackDirectives directives) {
        if (!dev.whalestorm.nhupscale.Features.dynresPin)
            return targets.resizeIfNeeded(depthVersion, depthTex, w, h, format, directives);
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DYNRES_PIN]++;
        int pw = DynresPin.targetWidth(w), ph = DynresPin.targetHeight(h);
        boolean changed = targets.resizeIfNeeded(depthVersion, depthTex, pw, ph, format, directives);
        DynresPin.onResizeCheck(changed, pw, ph);
        return changed;
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 1)
    private void nhupscale$pinDestroy(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.dynresPin) return;
        DynresPin.onPipelineDestroy();
    }
}
