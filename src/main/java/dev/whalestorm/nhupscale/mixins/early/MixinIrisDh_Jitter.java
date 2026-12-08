package dev.whalestorm.nhupscale.mixins.early;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.whalestorm.nhupscale.DhCompat;

/**
 * Distant Horizons with a shader pack: Iris builds the LOD projection with a fresh
 * setPerspective(fov, aspect, near, far), which drops our sub-pixel jitter. This is the
 * {@code dhProjection} uniform (Complementary draws LODs with it); jitter it as it is handed out.
 */
@Pseudo
@Mixin(targets = "net.coderbot.iris.compat.dh.DHCompat", remap = false)
public class MixinIrisDh_Jitter {

    @Inject(method = "getProjection", at = @At("RETURN"), require = 0)
    private static void nhupscale$jitterDhProjection(CallbackInfoReturnable<Object> cir) {
        if (!dev.whalestorm.nhupscale.Features.dhLod) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DH_LOD]++;
        DhCompat.onIrisDhProjection(cir.getReturnValue());
    }
}
