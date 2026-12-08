package dev.whalestorm.nhupscale;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;

public class ClientProxy extends CommonProxy {

    @Override
    public void preInit(FMLPreInitializationEvent event) {
        UpscaleConfig.load(event.getSuggestedConfigurationFile());
        configDir = event.getModConfigurationDirectory();
    }

    @Override
    public void init(FMLInitializationEvent event) {
        KeyHandler keys = new KeyHandler();
        keys.register(); // key bindings + its input handler (only while NH Upscale is on, see Features)
        SelfTest.maybeStart(configDir);
        FMLCommonHandler.instance()
            .bus()
            .register(this);
        ChatWarn.register();
        dev.whalestorm.nhupscale.settings.PerfOverlay.register();
        dev.whalestorm.nhupscale.fold.FoldRuntime.init();
        Features.refreshHandlers();
    }

    /** The options screen changed something: save and apply on the next frame. */
    @cpw.mods.fml.common.eventhandler.SubscribeEvent
    public void onConfigChanged(cpw.mods.fml.client.event.ConfigChangedEvent.OnConfigChangedEvent event) {
        if (!NHUpscale.MODID.equals(event.modID)) return;
        UpscaleConfig.config()
            .save();
        UpscaleConfig.sync();
        NHUpscale.LOG.info(
            "Settings: upscaler={} quality={} ({}%) mipBias={} preset={}",
            UpscaleConfig.upscaler,
            UpscaleConfig.quality,
            UpscaleConfig.renderScale,
            UpscaleConfig.mipBias,
            UpscaleConfig.dlssPreset);
        // A player action: give everything that turned itself off another try (runs on the next world frame).
        Recovery.requestManualRetry();
        dev.whalestorm.nhupscale.bridge.FrameGen.settingsChanged();
        NHUpscale.LOG.info(
            "Settings: frameGeneration={} vulkanPresent={}",
            UpscaleConfig.frameGeneration,
            UpscaleConfig.vulkanPresent);
    }

    private java.io.File configDir;
}
