package dev.whalestorm.nhupscale;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.SidedProxy;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;

@Mod(
    modid = NHUpscale.MODID,
    name = "NH Upscale",
    version = Tags.VERSION,
    acceptedMinecraftVersions = "[1.7.10]",
    acceptableRemoteVersions = "*",
    dependencies = "required-after:angelica",
    guiFactory = "dev.whalestorm.nhupscale.GuiFactory")
public class NHUpscale {

    public static final String MODID = "nhupscale";
    public static final Logger LOG = LogManager.getLogger(MODID);

    @SidedProxy(
        clientSide = "dev.whalestorm.nhupscale.ClientProxy",
        serverSide = "dev.whalestorm.nhupscale.CommonProxy")
    public static CommonProxy proxy;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        LOG.info(
            "NH Upscale {} loading next to Angelica {}",
            Tags.VERSION,
            Loader.instance()
                .getIndexedModList()
                .get("angelica")
                .getVersion());
        proxy.preInit(event);
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        proxy.init(event);
    }
}
