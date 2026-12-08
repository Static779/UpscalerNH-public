package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.postprocess.CompositeRenderer;
import net.coderbot.iris.postprocess.FinalPassRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import com.gtnewhorizons.angelica.glsm.RenderSystem;

import dev.whalestorm.nhupscale.fold.DynresPin;

/**
 * Dynres pinning: before Iris builds the mip chain of a pinned screen target, the texels outside the current
 * rectangle are filled with its edge (what CLAMP_TO_EDGE would give an unpinned target), so coarse mips no longer
 * average in stale content from frames drawn at a larger rectangle (QA2 PIN-EC-true: Eclipse's mipmapped colortex5
 * (bloom / DoF / exposure, not cleared) came out washed out with ghost blobs).
 */
@Mixin(value = { CompositeRenderer.class, FinalPassRenderer.class }, remap = false)
public class MixinPinMipmaps {

    @Redirect(
        method = "setupMipmapping",
        at = @At(value = "INVOKE", target = "Lcom/gtnewhorizons/angelica/glsm/RenderSystem;generateMipmaps(II)V"),
        require = 1)
    private static void nhupscale$fillBeforeMips(int texture, int target) {
        if (dev.whalestorm.nhupscale.Features.dynresPin) {
            dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DYNRES_PIN]++;
            DynresPin.fillOutsideRect(texture);
        }
        RenderSystem.generateMipmaps(texture, target);
    }
}
