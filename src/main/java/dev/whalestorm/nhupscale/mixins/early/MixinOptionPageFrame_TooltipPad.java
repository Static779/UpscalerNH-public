package dev.whalestorm.nhupscale.mixins.early;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * Angelica's option tooltip wraps its text to (box width - 6) and draws it 3 px in, so a full line (and its
 * shadow) ran into the right outline. Wrap 8 px narrower: about 7 px of margin on the right, like the left.
 */
@Pseudo
@Mixin(targets = "me.flashyreese.mods.reeses_sodium_options.client.gui.frame.OptionPageFrame", remap = false)
public abstract class MixinOptionPageFrame_TooltipPad {

    @ModifyArg(
        method = "renderOptionTooltip",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/FontRenderer;func_78271_c(Ljava/lang/String;I)Ljava/util/List;",
            remap = false),
        index = 1,
        remap = false,
        require = 1)
    private int nhupscale$tooltipWrap(int width) {
        return Math.max(40, width - 8);
    }

    /**
     * The tooltip box was 0xE0000000 (88% black): the option rows under it showed through as ghost text around the
     * tooltip's own lines (QA 2026-12-01, 100% crop of the Shadow updates tooltip). Opaque near-black instead.
     */
    @ModifyArg(
        method = "renderOptionTooltip",
        at = @At(value = "INVOKE", target = "drawRect(DDDDI)V", ordinal = 0, remap = false),
        index = 4,
        remap = false,
        require = 1)
    private int nhupscale$tooltipOpaque(int color) {
        return 0xFF0C0C0C;
    }
}
