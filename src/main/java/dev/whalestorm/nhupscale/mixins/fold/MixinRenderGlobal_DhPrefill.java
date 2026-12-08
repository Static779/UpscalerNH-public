package dev.whalestorm.nhupscale.mixins.fold;

import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.entity.EntityLivingBase;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.whalestorm.nhupscale.perf.DhPrefill;

/**
 * perf.dhDepthPrefill: the TAIL of sortAndRender (Angelica's Celeritas overwrite: solid + cutout_mipped terrain are
 * drawn by now) is where the LOD call cancelled at HEAD is made. Priority 900: before DH's own TAIL hook (its LOD
 * fade), so LODs still come before the fade as they did.
 */
@Mixin(value = RenderGlobal.class, priority = 900)
public class MixinRenderGlobal_DhPrefill {

    @Inject(method = "sortAndRender", at = @At("TAIL"), require = 0)
    private void nhupscale$lodsAfterTerrain(EntityLivingBase entity, int pass, double partialTicks,
        CallbackInfoReturnable<Integer> cir) {
        DhPrefill.onSortAndRenderTail(pass);
    }
}
