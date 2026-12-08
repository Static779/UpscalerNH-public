package dev.whalestorm.nhupscale.mixins.early;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.whalestorm.nhupscale.settings.PerfPlusHook;

/**
 * Performance+ rows that are unavailable (greyed out) are drawn in plain grey instead of Angelica's grey +
 * strikethrough, which made the page look crossed out. Only options of our page are touched.
 */
@Pseudo
@Mixin(targets = "me.jellysquid.mods.sodium.client.gui.options.control.element.SodiumControlElement", remap = false)
public abstract class MixinControlElement_PlainGrey implements dev.whalestorm.nhupscale.settings.OptionHolder {

    @Shadow(remap = false)
    protected me.jellysquid.mods.sodium.client.gui.options.Option<?> option;

    @Override
    public Object nhupscale$option() {
        return option;
    }

    @Inject(method = "formatValue", at = @At("RETURN"), cancellable = true, remap = false, require = 1)
    private void nhupscale$plainValue(String value, CallbackInfoReturnable<String> cir) {
        if (PerfPlusHook.ours(option)) cir.setReturnValue(PerfPlusHook.unstrike(cir.getReturnValue()));
    }

    @ModifyArg(
        method = "render",
        at = @At(value = "INVOKE", target = "drawString(Ljava/lang/String;III)V", remap = false),
        index = 0,
        remap = false,
        require = 1)
    private String nhupscale$plainLabel(String label) {
        return PerfPlusHook.ours(option) ? PerfPlusHook.unstrike(label) : label;
    }
}
