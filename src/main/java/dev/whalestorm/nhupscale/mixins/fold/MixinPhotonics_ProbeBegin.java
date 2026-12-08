package dev.whalestorm.nhupscale.mixins.fold;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.probe.Probe;

/**
 * Frame probe, finer split of "iris_begin": PhotonicsNH's per-frame update (Engine.frame, called from its
 * beginLevelRendering HEAD hook) and the GPU-side steps inside it (light store, geometry upload/cache, bake store).
 *
 * @Pseudo: PhotonicsNH is not on the compile classpath; every injector is require = 0.
 */
@Pseudo
@Mixin(targets = "obs07.photonics.runtime.Engine", remap = false)
public class MixinPhotonics_ProbeBegin {

    private static final String LIGHT = "Lobs07/photonics/runtime/LightStore;frame(DDDJZ)V",
        UPLOAD = "Lobs07/photonics/runtime/GpuStore;upload(Lobs07/photonics/runtime/Compiler$Batch;)V",
        CACHE = "Lobs07/photonics/runtime/GpuStore;cache(ZZ)V", BAKE = "Lobs07/photonics/runtime/BakeStore;frame(III)V",
        BAKECHECK = "Lobs07/photonics/runtime/BakeStore;check(ZJ)V",
        DRAIN = "Lobs07/photonics/runtime/SectionTracker;drain(Lnet/minecraft/world/World;Lobs07/photonics/runtime/Resolver;Lobs07/photonics/runtime/Compiler;IIIJI)V",
        MODELS = "Lobs07/photonics/runtime/Engine;buildModels()V";

    @Inject(method = "frame(Ljava/lang/Object;)V", at = @At("HEAD"), require = 0, remap = false)
    private void nhupscale$pbFrameHead(CallbackInfo ci) {
        Probe.beginWrap("ph.frame");
    }

    @Inject(method = "frame(Ljava/lang/Object;)V", at = @At("RETURN"), require = 0, remap = false)
    private void nhupscale$pbFrameReturn(CallbackInfo ci) {
        Probe.endWrap("ph.frame");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = LIGHT),
        require = 0,
        remap = false)
    private void nhupscale$pbLightA(CallbackInfo ci) {
        Probe.beginWrap("ph.lightStore");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = LIGHT, shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbLightB(CallbackInfo ci) {
        Probe.endWrap("ph.lightStore");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = UPLOAD),
        require = 0,
        remap = false)
    private void nhupscale$pbUploadA(CallbackInfo ci) {
        Probe.beginWrap("ph.upload");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = UPLOAD, shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbUploadB(CallbackInfo ci) {
        Probe.endWrap("ph.upload");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = CACHE),
        require = 0,
        remap = false)
    private void nhupscale$pbCacheA(CallbackInfo ci) {
        Probe.beginWrap("ph.cache");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = CACHE, shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbCacheB(CallbackInfo ci) {
        Probe.endWrap("ph.cache");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = BAKE),
        require = 0,
        remap = false)
    private void nhupscale$pbBakeA(CallbackInfo ci) {
        Probe.beginWrap("ph.bake");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = BAKE, shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbBakeB(CallbackInfo ci) {
        Probe.endWrap("ph.bake");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = BAKECHECK),
        require = 0,
        remap = false)
    private void nhupscale$pbBakeCheckA(CallbackInfo ci) {
        Probe.beginWrap("ph.bakeCheck");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = BAKECHECK, shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbBakeCheckB(CallbackInfo ci) {
        Probe.endWrap("ph.bakeCheck");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = DRAIN),
        require = 0,
        remap = false)
    private void nhupscale$pbDrainA(CallbackInfo ci) {
        Probe.beginWrap("ph.drain");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = DRAIN, shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbDrainB(CallbackInfo ci) {
        Probe.endWrap("ph.drain");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = MODELS),
        require = 0,
        remap = false)
    private void nhupscale$pbModelsA(CallbackInfo ci) {
        Probe.beginWrap("ph.models");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = MODELS, shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbModelsB(CallbackInfo ci) {
        Probe.endWrap("ph.models");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(
            value = "INVOKE",
            target = "Lobs07/photonics/runtime/Engine;activate(Ljava/lang/Object;Lobs07/photonics/shader/Directives;)V"),
        require = 0,
        remap = false)
    private void nhupscale$pbActivateA(CallbackInfo ci) {
        Probe.beginWrap("ph.activate");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(
            value = "INVOKE",
            target = "Lobs07/photonics/runtime/Engine;activate(Ljava/lang/Object;Lobs07/photonics/shader/Directives;)V",
            shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbActivateB(CallbackInfo ci) {
        Probe.endWrap("ph.activate");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/FrameTimer;begin(Ljava/lang/String;)V"),
        require = 0,
        remap = false)
    private void nhupscale$pbFtBeginA(CallbackInfo ci) {
        Probe.beginWrap("ph.ftBegin");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(
            value = "INVOKE",
            target = "Lobs07/photonics/runtime/FrameTimer;begin(Ljava/lang/String;)V",
            shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbFtBeginB(CallbackInfo ci) {
        Probe.endWrap("ph.ftBegin");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(
            value = "INVOKE",
            target = "Lobs07/photonics/runtime/CacheStore;follow(Lnet/minecraft/world/World;Lobs07/photonics/runtime/SectionTracker;)V"),
        require = 0,
        remap = false)
    private void nhupscale$pbFollowA(CallbackInfo ci) {
        Probe.beginWrap("ph.follow");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(
            value = "INVOKE",
            target = "Lobs07/photonics/runtime/CacheStore;follow(Lnet/minecraft/world/World;Lobs07/photonics/runtime/SectionTracker;)V",
            shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbFollowB(CallbackInfo ci) {
        Probe.endWrap("ph.follow");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/GpuStore;bind([I)V"),
        require = 0,
        remap = false)
    private void nhupscale$pbGpuBindA(CallbackInfo ci) {
        Probe.beginWrap("ph.gpuBind");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/GpuStore;bind([I)V", shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbGpuBindB(CallbackInfo ci) {
        Probe.endWrap("ph.gpuBind");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/LightStore;bind([I)V"),
        require = 0,
        remap = false)
    private void nhupscale$pbLightBindA(CallbackInfo ci) {
        Probe.beginWrap("ph.lightBind");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/LightStore;bind([I)V", shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbLightBindB(CallbackInfo ci) {
        Probe.endWrap("ph.lightBind");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/BakeStore;bind(II)V"),
        require = 0,
        remap = false)
    private void nhupscale$pbBakeBindA(CallbackInfo ci) {
        Probe.beginWrap("ph.bakeBind");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/BakeStore;bind(II)V", shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbBakeBindB(CallbackInfo ci) {
        Probe.endWrap("ph.bakeBind");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/FrameTimer;mark(Ljava/lang/String;)V"),
        require = 0,
        remap = false)
    private void nhupscale$pbFtMarkA(CallbackInfo ci) {
        Probe.beginWrap("ph.ftMark");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(
            value = "INVOKE",
            target = "Lobs07/photonics/runtime/FrameTimer;mark(Ljava/lang/String;)V",
            shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbFtMarkB(CallbackInfo ci) {
        Probe.endWrap("ph.ftMark");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/FrameTimer;roll()V"),
        require = 0,
        remap = false)
    private void nhupscale$pbFtRollA(CallbackInfo ci) {
        Probe.beginWrap("ph.ftRoll");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/FrameTimer;roll()V", shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbFtRollB(CallbackInfo ci) {
        Probe.endWrap("ph.ftRoll");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/GpuTimer;roll()V"),
        require = 0,
        remap = false)
    private void nhupscale$pbGtRollA(CallbackInfo ci) {
        Probe.beginWrap("ph.gtRoll");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/GpuTimer;roll()V", shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbGtRollB(CallbackInfo ci) {
        Probe.endWrap("ph.gtRoll");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(
            value = "INVOKE",
            target = "Lobs07/photonics/runtime/Compiler;poll()Lobs07/photonics/runtime/Compiler$Batch;"),
        require = 0,
        remap = false)
    private void nhupscale$pbPollA(CallbackInfo ci) {
        Probe.beginWrap("ph.poll");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(
            value = "INVOKE",
            target = "Lobs07/photonics/runtime/Compiler;poll()Lobs07/photonics/runtime/Compiler$Batch;",
            shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbPollB(CallbackInfo ci) {
        Probe.endWrap("ph.poll");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/Engine;fillReport()V"),
        require = 0,
        remap = false)
    private void nhupscale$pbReportA(CallbackInfo ci) {
        Probe.beginWrap("ph.report");
    }

    @Inject(
        method = "frame(Ljava/lang/Object;)V",
        at = @At(value = "INVOKE", target = "Lobs07/photonics/runtime/Engine;fillReport()V", shift = At.Shift.AFTER),
        require = 0,
        remap = false)
    private void nhupscale$pbReportB(CallbackInfo ci) {
        Probe.endWrap("ph.report");
    }
}
