package dev.whalestorm.nhupscale.mixins.fold;

import java.util.Map;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.fold.PhotonicsHdrFix;

/**
 * photonicsHdrFix, photonics.idleWhenUnused: when nothing reads the Photonics structure for this pipeline, Engine.frame
 * takes PhotonicsNH's own "pack without photonics" path (deactivate + return) instead of allocating the structure and
 * capturing sections. Its own mixin (not part of the reload guard), so switching the reload guard off at startup keeps
 * it. Feature switch: the Photonics HDR fix (master included); off = PhotonicsNH behaves as it would alone.
 *
 * @Pseudo: PhotonicsNH is not on the compile classpath; the plugin queues this only when it is loaded, require = 1.
 */
@Pseudo
@Mixin(targets = "obs07.photonics.runtime.Engine", remap = false)
public class MixinPhotonicsEngine_Idle {

    /** Map&lt;pipeline, Directives&gt;. */
    @Shadow(remap = false)
    private Map<Object, Object> pipelines;

    @Shadow(remap = false)
    private Object active;

    @Shadow(remap = false)
    private void deactivate() {}

    @Inject(method = "frame", at = @At("HEAD"), cancellable = true, require = 1, remap = false)
    private void nhupscale$idleWhenUnused(Object pipeline, CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.photonicsHdrFix) return;
        if (!PhotonicsHdrFix.structureUnused(pipelines.get(pipeline))) return;
        if (active != null) { // frees the structure buffers of the pipeline before
            deactivate();
            PhotonicsHdrFix.onIdleDeactivate();
        }
        ci.cancel();
    }
}
