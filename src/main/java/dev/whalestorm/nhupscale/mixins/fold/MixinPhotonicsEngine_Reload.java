package dev.whalestorm.nhupscale.mixins.fold;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.fold.PhotonicsHdrFix;

/**
 * photonicsHdrFix: PhotonicsNH 0.1.0 Engine.passesFailed blocks the failed feature and sets reloadWanted (Iris.reload
 * on
 * the next tick). Its GI branch has no "already blocked" check, so when the reload does not remove the failing passes
 * it reloads forever. A call that switches nothing new off keeps its cleanup but does not reload. A new block is
 * also recorded per pack (PhotonicsHdrFix.remember).
 * <p>
 * The idle check (Engine.frame) is MixinPhotonicsEngine_Idle, so it stays when the reload guard is off at startup.
 *
 * @Pseudo: PhotonicsNH is not on the compile classpath; the plugin queues this only when it is loaded, require = 1.
 */
@Pseudo
@Mixin(targets = "obs07.photonics.runtime.Engine", remap = false)
public class MixinPhotonicsEngine_Reload {

    @Shadow(remap = false)
    private boolean reloadWanted;

    /** True when this call started with no reload pending, i.e. PhotonicsNH acts on it (else it returns at once). */
    @Unique
    private boolean nhupscale$judge;

    @Inject(method = "passesFailed", at = @At("HEAD"), require = 1, remap = false)
    private void nhupscale$before(boolean lampsFailed, String reason, Throwable error, CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.photonicsReload) {
            nhupscale$judge = false; // guard off (or the Photonics fix off): PhotonicsNH reloads as it would alone
            return;
        }
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.PHOTONICS_RELOAD]++;
        nhupscale$judge = !reloadWanted;
        if (nhupscale$judge) PhotonicsHdrFix.beforePassesFailed();
    }

    @Inject(method = "passesFailed", at = @At("RETURN"), require = 1, remap = false)
    private void nhupscale$after(boolean lampsFailed, String reason, Throwable error, CallbackInfo ci) {
        // A reload was already pending before this call: passesFailed returned at once, nothing to judge.
        if (nhupscale$judge && reloadWanted && !PhotonicsHdrFix.allowReload(reason, error)) reloadWanted = false;
    }
}
