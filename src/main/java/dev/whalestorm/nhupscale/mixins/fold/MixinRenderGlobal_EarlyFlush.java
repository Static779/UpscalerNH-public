package dev.whalestorm.nhupscale.mixins.fold;

import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.entity.EntityLivingBase;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.whalestorm.nhupscale.perf.EarlyFlush;

/** EarlyFlush bits 2 (after opaque terrain incl. deferred LODs) and 4 (after entities / block entities). */
@Mixin(value = RenderGlobal.class, priority = 950)
public class MixinRenderGlobal_EarlyFlush {

    @Inject(method = "sortAndRender", at = @At("TAIL"), require = 0)
    private void nhupscale$flushAfterTerrain(EntityLivingBase entity, int pass, double partialTicks,
        CallbackInfoReturnable<Integer> cir) {
        if (pass == 0) EarlyFlush.at(2);
    }

    @Inject(method = "renderEntities", at = @At("RETURN"), require = 0)
    private void nhupscale$flushAfterEntities(EntityLivingBase entity, ICamera camera, float partialTicks,
        CallbackInfo ci) {
        EarlyFlush.at(4);
    }
}
