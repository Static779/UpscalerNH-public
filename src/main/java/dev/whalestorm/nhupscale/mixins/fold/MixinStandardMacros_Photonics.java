package dev.whalestorm.nhupscale.mixins.fold;

import java.util.Collection;

import net.coderbot.iris.gl.shader.StandardMacros;
import net.coderbot.iris.shaderpack.StringPair;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import dev.whalestorm.nhupscale.fold.PhotonicsHdrFix;

/**
 * photonicsHdrFix: add PhotonicsNH's defines to the list before the method's single ImmutableList.copyOf (offset 561 in
 * Angelica 2.2.47, base and versions/17), i.e. before GTNH-HDR's and PhotonicsNH's cancelling RETURN callbacks. Does
 * not cancel; HDR's callback copies the incoming list and keeps them.
 */
@Mixin(value = StandardMacros.class, remap = false)
public class MixinStandardMacros_Photonics {

    @ModifyArg(
        method = "createStandardEnvironmentDefines",
        at = @At(
            value = "INVOKE",
            target = "Lcom/google/common/collect/ImmutableList;copyOf(Ljava/util/Collection;)Lcom/google/common/collect/ImmutableList;",
            remap = false),
        index = 0,
        require = 1,
        remap = false)
    private static Collection<StringPair> nhupscale$photonicsDefines(Collection<StringPair> defines) {
        if (!dev.whalestorm.nhupscale.Features.photonicsHdrFix) return defines;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.PHOTONICS_HDR_FIX]++;
        return PhotonicsHdrFix.addDefines(defines);
    }
}
