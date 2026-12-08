package dev.whalestorm.nhupscale.mixins;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.gtnewhorizon.gtnhmixins.IEarlyMixinLoader;
import com.gtnewhorizon.gtnhmixins.builders.IMixins;

import cpw.mods.fml.relauncher.IFMLLoadingPlugin;

/** Registers the early (vanilla-class) mixins. Follows the GTNH ExampleMod IMixins setup. */
@IFMLLoadingPlugin.MCVersion("1.7.10")
@IFMLLoadingPlugin.Name("NHUpscaleCore")
public class EarlyMixinsLoader implements IFMLLoadingPlugin, IEarlyMixinLoader {

    private static boolean foldRegistered;

    @Override
    public String[] getASMTransformerClass() {
        return null;
    }

    @Override
    public String getModContainerClass() {
        return null;
    }

    @Override
    public String getSetupClass() {
        return null;
    }

    @Override
    public void injectData(Map<String, Object> data) {}

    @Override
    public String getAccessTransformerClass() {
        return null;
    }

    @Override
    public String getMixinConfig() {
        return "mixins.nhupscale.early.json";
    }

    @Override
    public List<String> getMixins(Set<String> loadedCoreMods) {
        // Folded modules (shadow throttle, VRS, dynres pinning, frame probe): own config, not required, plugin-guarded.
        if (!foldRegistered) {
            foldRegistered = true;
            org.spongepowered.asm.mixin.Mixins.addConfiguration("mixins.nhupscale.fold.json");
        }
        List<String> mixins = new java.util.ArrayList<>(IMixins.getEarlyMixins(Mixins.class, loadedCoreMods));
        // Diagnostics feature switches (config/nhupscale.cfg, features category): a feature that is off when the game
        // starts gets no hooks at all. The Performance+ page mixins always stay (they switch things back on).
        boolean upscaler = dev.whalestorm.nhupscale.fold.ModuleSwitches.featureAtStartup("featureUpscaler");
        boolean frameGen = upscaler
            && dev.whalestorm.nhupscale.fold.ModuleSwitches.featureAtStartup("featureFrameGeneration");
        boolean dhFix = dev.whalestorm.nhupscale.fold.ModuleSwitches.featureAtStartup("featureDhMatrixFix");
        boolean dhLod = upscaler && dev.whalestorm.nhupscale.fold.ModuleSwitches.featureAtStartup("featureDhLod");
        java.util.List<String> drop = new java.util.ArrayList<>();
        if (!upscaler) drop.addAll(
            java.util.Arrays.asList(
                "MixinEntityRenderer_RenderScale",
                "MixinEntityRenderer_Jitter",
                "MixinIrisHandRenderer_Jitter"));
        if (!dhLod)
            drop.addAll(java.util.Arrays.asList("MixinIrisDh_Jitter", "MixinDhRenderHelper", "MixinDhMetaRenderer"));
        if (!frameGen) drop.add("MixinMinecraft_Present");
        if (!dhLod && !dhFix) drop.add("MixinIrisLodProgram_Jitter");
        if (!dhFix) drop.add("MixinCustomUniforms_DhKeep");
        if (!drop.isEmpty()) {
            mixins.removeIf(m -> {
                for (String d : drop) if (m.equals(d) || m.endsWith("." + d)) return true;
                return false;
            });
            System.out.println("[NH Upscale] features off at startup: hooks left out " + drop);
        }
        dev.whalestorm.nhupscale.fold.FoldModules.coreHooks = upscaler;
        dev.whalestorm.nhupscale.fold.FoldModules.presentHook = frameGen;
        dev.whalestorm.nhupscale.fold.FoldModules.lodProgramHook = dhLod || dhFix;
        dev.whalestorm.nhupscale.fold.FoldModules.dhLodHooks = dhLod;
        dev.whalestorm.nhupscale.fold.FoldModules.dhKeepHook = dhFix;
        // Self-test only: config/nhupscale-selftest.properties "skipMixins=A,B" leaves those mixins out (bisecting).
        java.io.File f = new java.io.File("config/nhupscale-selftest.properties");
        if (f.isFile()) {
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                java.util.Properties p = new java.util.Properties();
                p.load(in);
                for (String skip : p.getProperty("skipMixins", "")
                    .split(",")) {
                    String s = skip.trim();
                    if (s.isEmpty()) continue;
                    mixins.removeIf(m -> m.equals(s) || m.endsWith("." + s));
                }
                System.out.println("[NH Upscale] self-test mixins: " + mixins);
            } catch (Exception e) {
                System.out.println("[NH Upscale] could not read self-test mixin list: " + e);
            }
        }
        return mixins;
    }
}
