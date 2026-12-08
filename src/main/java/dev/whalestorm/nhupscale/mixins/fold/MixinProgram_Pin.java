package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.gl.program.Program;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.fold.DynresPin;

/** Dynres pinning: set the rectangle uniform whenever Iris binds one of its programs. */
@Mixin(value = Program.class, remap = false)
public class MixinProgram_Pin {

    @Inject(method = "use", at = @At("TAIL"), require = 1)
    private void nhupscale$pinUniform(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.dynresPin) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DYNRES_PIN]++;
        DynresPin.onProgramUse();
    }
}
