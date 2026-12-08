package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.Iris;
import net.coderbot.iris.shaderpack.StringPair;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.whalestorm.nhupscale.fold.PhotonicsHdrFix;

/**
 * photonicsHdrFix: GTNH-HDR returns an ImmutableList from createStandardEnvironmentDefines; PhotonicsNH appends its PH_
 * defines to that same list later (ShaderProperties.<init> -> ShaderHooks.appendDefines). Copy it into an ArrayList
 * when it is stored in loadExternalShaderpack's only Iterable local (environmentDefines), before new ShaderPack(...).
 */
@Mixin(value = Iris.class, remap = false)
public class MixinIris_PhotonicsList {

    @ModifyVariable(
        method = "loadExternalShaderpack",
        at = @At(value = "STORE", remap = false),
        ordinal = 0,
        require = 1,
        remap = false)
    private static Iterable<StringPair> nhupscale$mutableDefines(Iterable<StringPair> defines) {
        if (!dev.whalestorm.nhupscale.Features.photonicsHdrFix) return defines;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.PHOTONICS_HDR_FIX]++;
        return PhotonicsHdrFix.mutable(defines);
    }

    /**
     * Pack cache key (load and prepare paths): include PhotonicsNH's fallback state, so a pack parsed before a fallback
     * is not reused for the fallback reload (see PhotonicsHdrFix). Unchanged when no fallback is active.
     */
    @Inject(method = "describeSettings", at = @At("RETURN"), cancellable = true, require = 1, remap = false)
    private static void nhupscale$photonicsFallbackKey(CallbackInfoReturnable<String> cir) {
        if (!dev.whalestorm.nhupscale.Features.photonicsHdrFix) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.PHOTONICS_HDR_FIX]++;
        String k = cir.getReturnValue(), n = PhotonicsHdrFix.settingsKey(k);
        if (n != k) cir.setReturnValue(n);
    }
}
