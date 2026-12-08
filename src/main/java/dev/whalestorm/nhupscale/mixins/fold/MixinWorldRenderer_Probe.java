package dev.whalestorm.nhupscale.mixins.fold;

import net.minecraft.client.renderer.WorldRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.probe.Probe;

/**
 * Frame probe: vanilla chunk rebuild counter (with Angelica's Celeritas renderer this stays 0, as in frameprobe 1.0.0).
 */
@Mixin(WorldRenderer.class)
public class MixinWorldRenderer_Probe {

    @Inject(method = "updateRenderer", at = @At("HEAD"), require = 0)
    private void nhupscale$probeChunk(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.frameProbe) return;
        Probe.chunk();
    }
}
