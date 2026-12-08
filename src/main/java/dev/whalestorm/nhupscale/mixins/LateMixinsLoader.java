package dev.whalestorm.nhupscale.mixins;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.gtnewhorizon.gtnhmixins.ILateMixinLoader;
import com.gtnewhorizon.gtnhmixins.LateMixin;

import dev.whalestorm.nhupscale.fold.FoldModules;
import dev.whalestorm.nhupscale.fold.ModuleSwitches;

/** Mixins into other (non-coremod) mods: only HoloInventory's renderer for the holo fog fix. */
@LateMixin
public class LateMixinsLoader implements ILateMixinLoader {

    private static final Logger LOG = LogManager.getLogger("NH Upscale");

    @Override
    public String getMixinConfig() {
        return "mixins.nhupscale.late.json";
    }

    @Override
    public List<String> getMixins(Set<String> loadedMods) {
        List<String> out = new ArrayList<>();
        FoldModules.Module m = FoldModules.module("holoFogFix");
        String featureOff = ModuleSwitches.startupOffReason("featureHoloFogFix");
        if (!ModuleSwitches.early(ModuleSwitches.readModulesEarly(new File("config", "nhupscale.cfg")), "holoFogFix")) {
            m.inactiveReason = "disabled in config/nhupscale.cfg (modules.holoFogFix=false)";
        } else if (featureOff != null) {
            m.inactiveReason = featureOff;
        } else if (!loadedMods.contains("holoinventory")) {
            m.inactiveReason = "HoloInventory not loaded";
        } else {
            out.add("MixinHoloRenderer_Fog");
            m.mixins.add("MixinHoloRenderer_Fog");
            m.targets.add("net.dries007.holoInventory.client.Renderer");
            FoldModules.holoFogFix = true;
        }
        LOG.info(
            "NH Upscale module holoFogFix: {}",
            m.inactiveReason == null ? "queued mixins [MixinHoloRenderer_Fog]"
                : "not applied (" + m.inactiveReason + ")");
        return out;
    }
}
