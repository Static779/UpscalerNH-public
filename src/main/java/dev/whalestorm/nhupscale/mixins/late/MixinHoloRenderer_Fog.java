package dev.whalestorm.nhupscale.mixins.late;

import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * HoloInventory fog fix (was holofogfix 1.0.0): the hologram is drawn with GL_FOG off, the previous fog state is put
 * back afterwards. Only applied when HoloInventory is loaded (LateMixinsLoader). The field keeps holofogfix's name so
 * earlier checks still find it.
 */
@Pseudo
@Mixin(targets = "net.dries007.holoInventory.client.Renderer", remap = false)
public class MixinHoloRenderer_Fog {

    private static boolean holofogfix$fogWas;
    /** HEAD changed the fog state this call (feature switch was on), so RETURN restores it. */
    private static boolean nhupscale$fogTouched;

    @Inject(method = "doEvent(F)V", at = @At("HEAD"), require = 1)
    private void nhupscale$fogOff(float partial, CallbackInfo ci) {
        nhupscale$fogTouched = dev.whalestorm.nhupscale.Features.holoFogFix;
        if (!nhupscale$fogTouched) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.HOLO_FOG_FIX]++;
        holofogfix$fogWas = GL11.glIsEnabled(GL11.GL_FOG);
        GL11.glDisable(GL11.GL_FOG);
    }

    @Inject(method = "doEvent(F)V", at = @At("RETURN"), require = 1)
    private void nhupscale$fogRestore(float partial, CallbackInfo ci) {
        if (!nhupscale$fogTouched) return;
        nhupscale$fogTouched = false;
        if (holofogfix$fogWas) GL11.glEnable(GL11.GL_FOG);
    }
}
