package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.Iris;
import net.coderbot.iris.compat.dh.DHCompat;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.whalestorm.nhupscale.probe.Probe;

/**
 * Frame probe, finer split of "iris_begin": the two static calls Angelica's iris$beginRender makes before the
 * pipeline's beginLevelRendering (DH frame check, which can Iris.reload; deferred shader-pack load).
 */
@Mixin(value = { DHCompat.class, Iris.class }, remap = false)
public abstract class MixinIrisStatic_ProbeBegin {

    @Inject(method = "checkFrame", at = @At("HEAD"), require = 0)
    private static void nhupscale$pbDhHead(CallbackInfoReturnable<Boolean> ci) {
        Probe.beginWrap("dh.checkFrame");
    }

    @Inject(method = "checkFrame", at = @At("RETURN"), require = 0)
    private static void nhupscale$pbDhReturn(CallbackInfoReturnable<Boolean> ci) {
        Probe.endWrap("dh.checkFrame");
    }

    @Inject(method = "tryLoadShaderpackWhenPossible", at = @At("HEAD"), require = 0)
    private static void nhupscale$pbLoadHead(CallbackInfo ci) {
        Probe.beginWrap("iris.tryLoad");
    }

    @Inject(method = "tryLoadShaderpackWhenPossible", at = @At("RETURN"), require = 0)
    private static void nhupscale$pbLoadReturn(CallbackInfo ci) {
        Probe.endWrap("iris.tryLoad");
    }
}
