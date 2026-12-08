package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.pipeline.DeferredWorldRenderingPipeline;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.fold.VrsManager;

/** VRS, pipeline side: the four DeferredWorldRenderingPipeline changes of fork 58ede9a6 + f00144bc. */
@Mixin(value = DeferredWorldRenderingPipeline.class, remap = false)
public abstract class MixinDWRP_Vrs {

    @Shadow
    private boolean usesSampler(int usage) {
        throw new AssertionError();
    }

    /** beginPassNow: Program.unbind() runs exactly when "current = pass" stored a null pass (fork: endPass there). */
    @Inject(
        method = "beginPassNow",
        at = @At(value = "INVOKE", target = "Lnet/coderbot/iris/gl/program/Program;unbind()V"),
        require = 1)
    private void nhupscale$vrsNullPass(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.vrs) return;
        VrsManager.endPass();
    }

    @Inject(method = "destroy", at = @At("HEAD"), require = 1)
    private void nhupscale$vrsDestroy(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.vrs) return;
        VrsManager.onPipelineDestroy();
    }

    /** beginHand: VRS needs the pre-hand depth too, to keep every hand pixel at full rate. */
    @Redirect(
        method = "beginHand",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/pipeline/DeferredWorldRenderingPipeline;usesSampler(I)Z"),
        require = 1)
    private boolean nhupscale$vrsHandDepth(DeferredWorldRenderingPipeline self, int usage) {
        return usesSampler(usage) || (dev.whalestorm.nhupscale.Features.vrs && VrsManager.wantsHandDepth());
    }

    @Inject(
        method = "beginHand",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/rendertarget/RenderTargets;copyPreHandDepth()V",
            shift = At.Shift.AFTER),
        require = 1)
    private void nhupscale$vrsHandCopied(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.vrs) return;
        VrsManager.markHandDepthCopied();
    }

    @Inject(
        method = "finalizeLevelRendering",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/postprocess/FinalPassRenderer;renderFinalPass()V",
            shift = At.Shift.AFTER),
        require = 1)
    private void nhupscale$vrsEndFrame(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.vrs) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.VRS]++;
        VrsManager.endFrame();
    }
}
