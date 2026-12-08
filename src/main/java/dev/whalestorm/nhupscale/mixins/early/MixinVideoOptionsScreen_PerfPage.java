package dev.whalestorm.nhupscale.mixins.early;

import java.util.List;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import dev.whalestorm.nhupscale.settings.PerfPlusHook;

/**
 * Adds the "Performance+" page to Angelica's Video Settings (stock Angelica 2.2.47: the constructor fills
 * {@code pages} with general, renderer, quality, advanced, performance, ... - bytecode offsets 35-177). The page goes
 * right after Sodium's "Performance" page. If anything fails, the screen opens without it.
 */
@Pseudo
@Mixin(targets = "me.flashyreese.mods.reeses_sodium_options.client.gui.ReeseSodiumVideoOptionsScreen", remap = false)
public abstract class MixinVideoOptionsScreen_PerfPage {

    @Shadow(remap = false)
    @Final
    private List<Object> pages;

    @Inject(method = "<init>", at = @At("RETURN"), remap = false, require = 1)
    private void nhupscale$addPerfPage(CallbackInfo ci) {
        PerfPlusHook.addPage(this.pages);
    }
}
