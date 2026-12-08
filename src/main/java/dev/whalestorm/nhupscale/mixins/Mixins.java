package dev.whalestorm.nhupscale.mixins;

import javax.annotation.Nonnull;

import com.gtnewhorizon.gtnhmixins.builders.IMixins;
import com.gtnewhorizon.gtnhmixins.builders.MixinBuilder;

public enum Mixins implements IMixins {

    RENDER_SCALE(new MixinBuilder().setPhase(Phase.EARLY)
        .addClientMixins("MinecraftAccessor", "MixinEntityRenderer_RenderScale", "MixinMinecraft_Present")),
    JITTER(new MixinBuilder().setPhase(Phase.EARLY)
        .addClientMixins(
            "MixinEntityRenderer_Jitter",
            "MixinIrisHandRenderer_Jitter",
            "MixinIrisDh_Jitter",
            "MixinIrisLodProgram_Jitter",
            "MixinCustomUniforms_DhKeep",
            "MixinDhRenderHelper",
            "MixinDhMetaRenderer")),
    SETTINGS_PAGE(new MixinBuilder().setPhase(Phase.EARLY)
        .addClientMixins(
            "MixinVideoOptionsScreen_PerfPage",
            "MixinControlElement_PlainGrey",
            "MixinTickBox_GreyTicked",
            "MixinOptionPageFrame_TooltipPad"));

    private final MixinBuilder builder;

    Mixins(MixinBuilder builder) {
        this.builder = builder;
    }

    @Nonnull
    @Override
    public MixinBuilder getBuilder() {
        return builder;
    }
}
