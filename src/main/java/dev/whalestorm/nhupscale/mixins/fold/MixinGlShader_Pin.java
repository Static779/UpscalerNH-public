package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.gl.shader.GlShader;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import dev.whalestorm.nhupscale.fold.DynresPin;

/** Dynres pinning: rewrite screen-target sampling in Iris shader sources (only when pinTargets is on). */
@Mixin(value = GlShader.class, remap = false)
public class MixinGlShader_Pin {

    @ModifyVariable(method = "createShader", at = @At("HEAD"), argsOnly = true, ordinal = 1, require = 1)
    private static String nhupscale$pinSource(String src) {
        if (!dev.whalestorm.nhupscale.Features.dynresPin) return src;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DYNRES_PIN]++;
        return DynresPin.rewrite("iris shader", src);
    }
}
