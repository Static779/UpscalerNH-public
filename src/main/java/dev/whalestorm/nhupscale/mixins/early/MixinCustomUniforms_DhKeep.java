package dev.whalestorm.nhupscale.mixins.early;

import java.util.ArrayList;
import java.util.List;

import net.coderbot.iris.uniforms.custom.CustomUniforms;
import net.coderbot.iris.uniforms.custom.cached.CachedUniform;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.DhCompat;

/**
 * Distant Horizons with shaders: Angelica 2.2.47's DeferredWorldRenderingPipeline runs CustomUniforms.optimise()
 * BEFORE it builds the DH programs (and before the lazily built chunk programs). optimise() drops every uniform no
 * already-built program reads, so dhProjection / dhProjectionInverse / dhPreviousProjection never reach programs
 * built later (all zeros: invisible LODs, or LOD motion vectors from a zero previous projection). Keep these three:
 * put back what optimise removed, so Iris itself updates and uploads them (true previous-frame matrix included).
 * DhCompat.uploadMissingDhMatrices stays as the fallback and then finds nothing missing.
 */
@Mixin(value = CustomUniforms.class, remap = false)
public class MixinCustomUniforms_DhKeep {

    @Shadow(remap = false)
    @Final
    private List<CachedUniform> uniformOrder;

    @Unique
    private List<CachedUniform> nhupscale$dhKept;

    @Inject(method = "optimise", at = @At("HEAD"), require = 0, remap = false)
    private void nhupscale$beforeOptimise(CallbackInfo ci) {
        nhupscale$dhKept = null;
        if (!DhCompat.keepDhMatricesThroughOptimise()) return;
        for (CachedUniform u : uniformOrder) {
            if (DhCompat.isDhMatrixName(u.getName())) {
                if (nhupscale$dhKept == null) nhupscale$dhKept = new ArrayList<>(3);
                nhupscale$dhKept.add(u);
            }
        }
    }

    @Inject(method = "optimise", at = @At("RETURN"), require = 0, remap = false)
    private void nhupscale$afterOptimise(CallbackInfo ci) {
        List<CachedUniform> kept = nhupscale$dhKept;
        nhupscale$dhKept = null;
        int restored = 0;
        if (kept != null) for (CachedUniform u : kept) {
            if (!uniformOrder.contains(u)) {
                uniformOrder.add(u); // leaf uniforms (supplier-backed matrices): position is irrelevant
                restored++;
            }
        }
        DhCompat.onDhMatricesKept(kept == null ? 0 : kept.size(), restored);
    }
}
