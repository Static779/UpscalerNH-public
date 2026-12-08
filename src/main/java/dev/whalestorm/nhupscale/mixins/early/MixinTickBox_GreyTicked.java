package dev.whalestorm.nhupscale.mixins.early;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import dev.whalestorm.nhupscale.settings.OptionHolder;
import dev.whalestorm.nhupscale.settings.PerfPlusHook;

/**
 * Angelica draws a tick box as ticked only when the option is AVAILABLE and true, so a greyed-out option that is on
 * (frame generation set in nhupscale.cfg, "Also downscaled passes") looked off (QA2 UI-Framegeneration-cfg=true,
 * UI-Alsodownscaledpasses-grey). For our page, "ticked" follows the value; the colour stays grey.
 */
@Pseudo
@Mixin(
    targets = "me.jellysquid.mods.sodium.client.gui.options.control.element.SodiumControlElementFactory$TickBoxControlElement",
    remap = false)
public abstract class MixinTickBox_GreyTicked {

    @ModifyVariable(method = "render", at = @At("STORE"), ordinal = 1, remap = false, require = 1)
    private boolean nhupscale$tickedFollowsValue(boolean ticked) {
        Object option = ((OptionHolder) this).nhupscale$option();
        if (ticked || !PerfPlusHook.ours(option)) return ticked;
        Object v = ((me.jellysquid.mods.sodium.client.gui.options.Option<?>) option).getValue();
        return Boolean.TRUE.equals(v);
    }
}
