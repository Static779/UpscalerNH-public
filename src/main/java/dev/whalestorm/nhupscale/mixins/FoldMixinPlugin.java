package dev.whalestorm.nhupscale.mixins;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.spongepowered.asm.lib.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import dev.whalestorm.nhupscale.fold.FoldModules;
import dev.whalestorm.nhupscale.fold.ModuleSwitches;

/**
 * Plugin of mixins.nhupscale.fold.json: decides per module (config switch + target classes present) which mixins
 * are applied, logs one line per module, and records what Mixin actually applied (postApply) for the in-game report.
 * The config is "required": false and every injector has require = 1: a changed Angelica makes the affected mixin
 * fail LOUDLY in the log (no crash), and the module report then says "inactive".
 */
public class FoldMixinPlugin implements IMixinConfigPlugin {

    private static final Logger LOG = LogManager.getLogger("NH Upscale");
    static final String IRIS_PROBE = "net/coderbot/iris/pipeline/ShadowRenderer.class";
    static final String DWRP = "net.coderbot.iris.pipeline.DeferredWorldRenderingPipeline",
        SHADOW = "net.coderbot.iris.pipeline.ShadowRenderer",
        COMPOSITE = "net.coderbot.iris.postprocess.CompositeRenderer",
        COMPOSITE_PASS = "net.coderbot.iris.postprocess.CompositeRenderer$Pass",
        FINAL = "net.coderbot.iris.postprocess.FinalPassRenderer", GLSHADER = "net.coderbot.iris.gl.shader.GlShader",
        PROGRAM = "net.coderbot.iris.gl.program.Program",
        SHADOWCOMP = "net.coderbot.iris.shadows.ShadowCompositeRenderer";

    private final List<String> mixins = new ArrayList<>();

    @Override
    public void onLoad(String mixinPackage) {
        Map<String, Boolean> sw = ModuleSwitches.readModulesEarly(new File("config", "nhupscale.cfg"));
        boolean iris = getClass().getClassLoader()
            .getResource(IRIS_PROBE) != null;
        String noIris = "Angelica/Iris classes not found";
        Set<String> all = new LinkedHashSet<>();

        FoldModules.shadowThrottle = queue(
            sw,
            "shadowThrottle",
            "featureShadowThrottle",
            iris ? null : noIris,
            all,
            new String[] { "MixinShadowRenderer_Throttle", "MixinDWRP_Throttle" },
            SHADOW,
            DWRP);
        FoldModules.vrs = queue(
            sw,
            "vrs",
            "featureVrs",
            iris ? null : noIris,
            all,
            new String[] { "MixinDWRP_Vrs", "MixinFinalPassRenderer_Vrs", "MixinCompositeRenderer_Fold",
                "CompositePassAccessor" },
            DWRP,
            FINAL,
            COMPOSITE,
            COMPOSITE_PASS);
        FoldModules.dynresPinning = queue(
            sw,
            "dynresPinning",
            "featureDynresPinning",
            iris ? null : noIris,
            all,
            new String[] { "MixinDWRP_Pin", "MixinGlShader_Pin", "MixinProgram_Pin", "MixinIris_Pin",
                "MixinCompositeRenderer_Fold", "CompositePassAccessor", "MixinPinMipmaps" },
            "net.coderbot.iris.Iris",
            DWRP,
            FINAL,
            GLSHADER,
            PROGRAM,
            COMPOSITE,
            COMPOSITE_PASS);
        // PhotonicsNH + GTNH-HDR: both cancel the same define-list RETURN callback, HDR wins, PHOTONICS is never
        // defined.
        boolean photonics = res("obs07/photonics/hooks/ShaderHooks.class"),
            hdr = res("com/gtnhhdr/mixins/angelica/MixinStandardMacros_Hdr.class");
        FoldModules.photonicsHdrFix = queue(
            sw,
            "photonicsHdrFix",
            "featurePhotonicsHdrFix",
            !iris ? noIris
                : !photonics ? "PhotonicsNH not loaded"
                    : !hdr ? "GTNH-HDR not loaded (PhotonicsNH defines PHOTONICS itself)" : null,
            all,
            new String[] { "MixinStandardMacros_Photonics", "MixinIris_PhotonicsList", "MixinPhotonicsEngine_Reload",
                "MixinPhotonicsEngine_Idle" },
            "net.coderbot.iris.gl.shader.StandardMacros",
            "net.coderbot.iris.Iris",
            "obs07.photonics.runtime.Engine");
        // The Photonics reload guard is its own feature switch: off at startup = its mixin is left out.
        String reloadOff = ModuleSwitches.startupOffReason("featurePhotonicsReloadGuard");
        if (FoldModules.photonicsHdrFix && reloadOff != null) {
            all.remove("MixinPhotonicsEngine_Reload");
            FoldModules.module("photonicsHdrFix").mixins.remove("MixinPhotonicsEngine_Reload");
            FoldModules.photonicsReloadHook = false;
            LOG.info("NH Upscale module photonicsHdrFix: reload guard not applied ({})", reloadOff);
        }
        List<String> probe = new ArrayList<>(
            Arrays.asList("MixinProfiler_Probe", "MixinWorldRenderer_Probe", "MixinNHU_Probe"));
        List<String> probeTargets = new ArrayList<>(
            Arrays.asList(
                "net.minecraft.profiler.Profiler",
                "dev.whalestorm.nhupscale.RenderScale",
                "dev.whalestorm.nhupscale.bridge.Dlss"));
        if (iris) {
            probe.add("MixinIris_Probe");
            probeTargets.addAll(Arrays.asList(COMPOSITE, SHADOWCOMP, FINAL, SHADOW));
            // finer split of iris_begin (perf2)
            probe.add("MixinDWRP_ProbeBegin");
            probe.add("MixinIrisStatic_ProbeBegin");
            probeTargets.addAll(Arrays.asList(DWRP, "net.coderbot.iris.compat.dh.DHCompat", "net.coderbot.iris.Iris"));
            if (photonics) {
                probe.add("MixinPhotonics_ProbeBegin");
                probeTargets.add("obs07.photonics.runtime.Engine");
            }
        }
        FoldModules.frameProbe = queue(
            sw,
            "frameProbe",
            "featureFrameProbe",
            null,
            all,
            probe.toArray(new String[0]),
            probeTargets.toArray(new String[0]));
        // perf2: DH depth prefill (needs Iris + Distant Horizons' 1.7.10 port), TESR throttle (Angelica's Celeritas).
        boolean dh = res("com/seibel/distanthorizons/forge17/RenderHelper.class")
            && res("com/seibel/distanthorizons/core/render/renderer/LodRenderer.class");
        FoldModules.dhPrefill = queue(
            sw,
            "dhPrefill",
            null,
            !iris ? noIris : !dh ? "Distant Horizons not loaded" : null,
            all,
            new String[] { "MixinDhRenderHelper_DhPrefill", "MixinRenderGlobal_DhPrefill",
                "MixinLodRenderer_DhPrefill" },
            "com.seibel.distanthorizons.forge17.RenderHelper",
            "net.minecraft.client.renderer.RenderGlobal",
            "com.seibel.distanthorizons.core.render.renderer.LodRenderer");
        boolean celeritas = res("com/gtnewhorizons/angelica/rendering/celeritas/CeleritasWorldRenderer.class");
        FoldModules.tesrThrottle = queue(
            sw,
            "tesrThrottle",
            null,
            !celeritas ? "Angelica's Celeritas renderer not found" : null,
            all,
            new String[] { "MixinCeleritas_TesrThrottle", "MixinTesrBatch_TesrThrottle" },
            "com.gtnewhorizons.angelica.rendering.celeritas.CeleritasWorldRenderer",
            "com.gtnewhorizons.angelica.rendering.tesr.TesrBatchRenderer",
            "com.gtnewhorizons.angelica.rendering.tesr.PendingTesrDraws");
        // perf2 test: glFlush points early in the world render (EarlyFlush.mask, 0 = nothing happens).
        FoldModules.earlyFlush = queue(
            sw,
            "earlyFlush",
            null,
            iris ? null : noIris,
            all,
            new String[] { "MixinDWRP_EarlyFlush", "MixinRenderGlobal_EarlyFlush" },
            DWRP,
            "net.minecraft.client.renderer.RenderGlobal");
        mixins.addAll(all);
    }

    private boolean res(String path) {
        return getClass().getClassLoader()
            .getResource(path) != null;
    }

    private static boolean queue(Map<String, Boolean> sw, String name, String featureKey, String missing,
        Set<String> all, String[] mixinNames, String... targets) {
        FoldModules.Module m = FoldModules.module(name);
        String featureOff = ModuleSwitches.startupOffReason(featureKey);
        if (!ModuleSwitches.early(sw, name)) {
            m.inactiveReason = "disabled in config/nhupscale.cfg (modules." + name + "=false)";
        } else if (featureOff != null) {
            m.inactiveReason = featureOff;
        } else if (missing != null) {
            m.inactiveReason = missing;
        }
        if (m.inactiveReason != null) {
            LOG.info("NH Upscale module {}: not applied ({})", name, m.inactiveReason);
            return false;
        }
        m.mixins.addAll(Arrays.asList(mixinNames));
        m.targets.addAll(Arrays.asList(targets));
        all.addAll(Arrays.asList(mixinNames));
        LOG.info("NH Upscale module {}: queued mixins {}", name, Arrays.toString(mixinNames));
        return true;
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return mixins;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        FoldModules.applied(mixinClassName, targetClassName);
    }
}
