package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.pipeline.ShadowRenderer;
import net.coderbot.iris.shadow.ShadowMatrices;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.gtnewhorizons.angelica.compat.toremove.MatrixStack;

import dev.whalestorm.nhupscale.fold.ShadowThrottle;

/** Shadow throttle, ShadowRenderer side (fork 2919caa6 + 7183bfd2). */
@Mixin(value = ShadowRenderer.class, remap = false, priority = 900)
public class MixinShadowRenderer_Throttle {

    @Inject(method = "<init>", at = @At("RETURN"), require = 1)
    private void nhupscale$throttleReset(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.shadowThrottle) return; // switched on later: ShadowThrottle.featureOn
                                                                       // starts fresh
        ShadowThrottle.reset();
    }

    @Redirect(
        method = "createShadowModelView(FF)Lcom/gtnewhorizons/angelica/compat/toremove/MatrixStack;",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/shadow/ShadowMatrices;createModelViewMatrix(Lcom/gtnewhorizons/angelica/compat/toremove/MatrixStack;FFFDDD)V"),
        require = 1)
    private static void nhupscale$packModelView(MatrixStack m, float angle, float interval, float sunPath, double x,
        double y, double z) {
        if (!dev.whalestorm.nhupscale.Features.shadowThrottle) {
            ShadowMatrices.createModelViewMatrix(m, angle, interval, sunPath, x, y, z);
            return;
        }
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.SHADOW_THROTTLE]++;
        ShadowThrottle.createModelViewForPack(m, angle, interval, sunPath, x, y, z);
    }

    @Redirect(
        method = "getShadowModelView(F)Lcom/gtnewhorizons/angelica/compat/toremove/MatrixStack;",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/shadow/ShadowMatrices;createModelViewMatrix(Lcom/gtnewhorizons/angelica/compat/toremove/MatrixStack;FFFDDD)V"),
        require = 1)
    private void nhupscale$renderModelView(MatrixStack m, float angle, float interval, float sunPath, double x,
        double y, double z) {
        if (!dev.whalestorm.nhupscale.Features.shadowThrottle) {
            ShadowMatrices.createModelViewMatrix(m, angle, interval, sunPath, x, y, z);
            return;
        }
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.SHADOW_THROTTLE]++;
        ShadowThrottle.createModelViewForRender(m, angle, interval, sunPath, x, y, z);
    }

    @Inject(method = "renderShadows", at = @At("RETURN"), require = 1)
    private void nhupscale$shadowsDone(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.shadowThrottle) return;
        ShadowThrottle.onRenderShadowsReturn();
    }

    @Inject(method = "renderShadows", at = @At("HEAD"), cancellable = true, require = 1)
    private void nhupscale$skipShadows(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.shadowThrottle) return;
        if (ShadowThrottle.skipRender()) {
            // Reuse last shadow textures (decided before the shadow clears, which were skipped too).
            ShadowRenderer.SHADOW_TERRAIN_RELAID = false;
            ci.cancel();
        }
    }
}
