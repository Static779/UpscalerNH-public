package dev.whalestorm.nhupscale.mixins.fold;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.perf.DhPrefill;

/**
 * perf.dhDepthPrefill, inside DH's LodRenderer.renderTerrain(RenderParam, IProfilerWrapper, boolean): right before
 * the opaque LOD draw (ordinal 0 of the inner renderTerrain call, after the "LOD Clear" step) the LOD depth gets the
 * real terrain's coverage; right before the pass cleanup those pixels are set back to "no LOD". Both are no-ops unless
 * DhPrefill made this call itself.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.core.render.renderer.LodRenderer", remap = false)
public class MixinLodRenderer_DhPrefill {

    private static final String OUTER = "renderTerrain(Lcom/seibel/distanthorizons/core/render/RenderParam;Lcom/seibel/distanthorizons/core/wrapperInterfaces/minecraft/IProfilerWrapper;Z)V";

    @Inject(
        method = OUTER,
        at = @At(
            value = "INVOKE",
            target = "Lcom/seibel/distanthorizons/core/render/renderer/LodRenderer;renderTerrain(Lcom/seibel/distanthorizons/api/interfaces/render/renderDef/IDhApiTerrainRenderer;Lcom/seibel/distanthorizons/core/render/RenderBufferHandler;Lcom/seibel/distanthorizons/core/render/RenderParam;Z)V",
            ordinal = 0,
            remap = false),
        require = 0,
        remap = false)
    private void nhupscale$prefill(CallbackInfo ci) {
        DhPrefill.beforeOpaqueLods();
    }

    @Inject(
        method = OUTER,
        at = @At(
            value = "INVOKE",
            target = "Lcom/seibel/distanthorizons/api/interfaces/render/renderDef/IDhApiMetaRenderer;runRenderPassCleanup(Lcom/seibel/distanthorizons/api/methods/events/sharedParameterObjects/DhApiRenderParam;)V",
            remap = false),
        require = 0,
        remap = false)
    private void nhupscale$unfill(CallbackInfo ci) {
        DhPrefill.beforeLodCleanup();
    }
}
