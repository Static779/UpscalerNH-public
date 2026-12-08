package dev.whalestorm.nhupscale;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.gui.GuiScreen;
import net.minecraftforge.common.config.ConfigElement;
import net.minecraftforge.common.config.Configuration;

import cpw.mods.fml.client.config.GuiConfig;
import cpw.mods.fml.client.config.IConfigElement;

/**
 * The in-game options screen (pause menu -> Mod Options -> NH Upscale -> Config). Main settings on the
 * first page, DLSS and debug views as sub-pages. Changes apply on the next frame (OnConfigChangedEvent
 * in ClientProxy); the DLSS DLL choice needs a restart.
 */
public class ConfigGui extends GuiConfig {

    public ConfigGui(GuiScreen parent) {
        super(parent, elements(), NHUpscale.MODID, false, false, "NH Upscale");
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static List<IConfigElement> elements() {
        List<IConfigElement> list = new ArrayList<>();
        Configuration c = UpscaleConfig.config();
        list.addAll(new ConfigElement(c.getCategory(UpscaleConfig.CAT_MAIN)).getChildElements());
        list.add(new ConfigElement(c.getCategory(UpscaleConfig.CAT_DLSS)));
        list.add(new ConfigElement(c.getCategory(UpscaleConfig.CAT_DEBUG)));
        // Module switches (restart), shadow throttle, VRS (incl. the pass list) and dynres pinning had no UI anywhere
        // (QA2 MG-modules.*, MG-vrs.vrsPrograms, MG-dynres_pinning.pinTargets).
        for (String cat : new String[] { dev.whalestorm.nhupscale.fold.FoldConfig.CAT_MODULES,
            dev.whalestorm.nhupscale.fold.FoldConfig.CAT_SHADOWS, dev.whalestorm.nhupscale.fold.FoldConfig.CAT_VRS,
            dev.whalestorm.nhupscale.fold.FoldConfig.CAT_DYNRES, Features.CATEGORY }) {
            if (c.hasCategory(cat)) list.add(new ConfigElement(c.getCategory(cat)));
        }
        return list;
    }
}
