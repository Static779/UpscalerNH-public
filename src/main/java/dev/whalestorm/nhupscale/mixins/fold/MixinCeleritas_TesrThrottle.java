package dev.whalestorm.nhupscale.mixins.fold;

import net.minecraft.tileentity.TileEntity;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.gtnewhorizons.angelica.rendering.celeritas.CeleritasWorldRenderer;

import dev.whalestorm.nhupscale.perf.TesrThrottle;

/** perf.tesrThrottle: Angelica's per-block-entity dispatch (main passes only; the shadow pass uses its own path). */
@Mixin(value = CeleritasWorldRenderer.class, remap = false)
public class MixinCeleritas_TesrThrottle {

    @Inject(method = "renderBlockEntities(F)I", at = @At("HEAD"), require = 0, remap = false)
    private void nhupscale$tesrPass(float partialTicks, CallbackInfoReturnable<Integer> cir) {
        TesrThrottle.beginPass();
    }

    @Inject(
        method = "dispatchTE(Lnet/minecraft/tileentity/TileEntity;F)V",
        at = @At("HEAD"),
        cancellable = true,
        require = 0,
        remap = false)
    private void nhupscale$tesrSkip(TileEntity te, float partialTicks, CallbackInfo ci) {
        if (TesrThrottle.skip(te)) ci.cancel();
    }

    @Inject(
        method = "dispatchTE(Lnet/minecraft/tileentity/TileEntity;F)V",
        at = @At("RETURN"),
        require = 0,
        remap = false)
    private void nhupscale$tesrAfter(TileEntity te, float partialTicks, CallbackInfo ci) {
        TesrThrottle.after(te);
    }
}
