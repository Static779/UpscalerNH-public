package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.pipeline.DeferredWorldRenderingPipeline;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.probe.Probe;

/**
 * Frame probe, finer split of "iris_begin" (2.2-3.1 ms GPU on the user's base, only ~0.2 ms of it in Iris's own
 * child sections): the parts of beginLevelRendering that have no profiler section of their own are timed as wrapped
 * sections (own stack, CPU + GPU timestamps). Priority 2000: applied after PhotonicsNH's HEAD inject, so our HEAD
 * wrap is placed ... either way both ends are inside the method; the Photonics frame hook is timed by its own wrap.
 */
@Mixin(value = DeferredWorldRenderingPipeline.class, remap = false, priority = 2000)
public abstract class MixinDWRP_ProbeBegin {

    @Inject(method = "beginLevelRendering", at = @At("HEAD"), require = 0)
    private void nhupscale$pbBeginHead(CallbackInfo ci) {
        Probe.beginWrap("iris.beginLevelRendering");
    }

    @Inject(method = "beginLevelRendering", at = @At("RETURN"), require = 0)
    private void nhupscale$pbBeginReturn(CallbackInfo ci) {
        Probe.endWrap("iris.beginLevelRendering");
    }

    @Inject(method = "prepareRenderTargets", at = @At("HEAD"), require = 0)
    private void nhupscale$pbPrepHead(CallbackInfo ci) {
        Probe.beginWrap("iris.prepareRenderTargets");
    }

    @Inject(method = "prepareRenderTargets", at = @At("RETURN"), require = 0)
    private void nhupscale$pbPrepReturn(CallbackInfo ci) {
        Probe.endWrap("iris.prepareRenderTargets");
    }

    @Inject(method = "updatePbrSamplers", at = @At("HEAD"), require = 0)
    private void nhupscale$pbPbrHead(CallbackInfo ci) {
        Probe.beginWrap("iris.updatePbrSamplers");
    }

    @Inject(method = "updatePbrSamplers", at = @At("RETURN"), require = 0)
    private void nhupscale$pbPbrReturn(CallbackInfo ci) {
        Probe.endWrap("iris.updatePbrSamplers");
    }

    @Inject(method = "checkWorld", at = @At("HEAD"), require = 0)
    private void nhupscale$pbWorldHead(CallbackInfo ci) {
        Probe.beginWrap("iris.checkWorld");
    }

    @Inject(method = "checkWorld", at = @At("RETURN"), require = 0)
    private void nhupscale$pbWorldReturn(CallbackInfo ci) {
        Probe.endWrap("iris.checkWorld");
    }

    @Inject(
        method = "beginLevelRendering",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/pipeline/DeferredWorldRenderingPipeline;setPhase(Lnet/coderbot/iris/pipeline/WorldRenderingPhase;)V",
            ordinal = 0),
        require = 0)
    private void nhupscale$pbPhaseHead(CallbackInfo ci) {
        Probe.beginWrap("iris.setPhaseSky");
    }

    @Inject(
        method = "beginLevelRendering",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/pipeline/DeferredWorldRenderingPipeline;setPhase(Lnet/coderbot/iris/pipeline/WorldRenderingPhase;)V",
            ordinal = 0,
            shift = At.Shift.AFTER),
        require = 0)
    private void nhupscale$pbPhaseReturn(CallbackInfo ci) {
        Probe.endWrap("iris.setPhaseSky");
    }
}
