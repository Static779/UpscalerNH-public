package dev.whalestorm.nhupscale.fold;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which folded modules were switched on at startup, which mixins they queued, and which of those Mixin actually
 * applied. No Minecraft types here: the mixin config plugins use it at coremod time.
 */
public final class FoldModules {

    /** Runtime switches read by shared hooks (true = this module's mixins were queued). */
    public static volatile boolean shadowThrottle, vrs, dynresPinning, frameProbe, holoFogFix, photonicsHdrFix,
        dhPrefill, tesrThrottle, earlyFlush;

    /**
     * Early (vanilla-class) hooks applied at startup: render scale + jitter + Distant Horizons (upscaler feature),
     * presentation (frame generation), the Distant Horizons LOD program hook (upscaler or dhMatrixFix). All true unless
     * the feature was switched off in the features category when the game started.
     */
    public static volatile boolean coreHooks = true, presentHook = true, lodProgramHook = true;

    /** Distant Horizons hooks of the upscaler (DH LOD integration feature) applied at startup. */
    public static volatile boolean dhLodHooks = true;

    /** The Photonics reload guard mixin applied at startup (false: off when the game started). */
    public static volatile boolean photonicsReloadHook = true;
    /** MixinCustomUniforms_DhKeep applied (false = DH matrix fix off at startup). */
    public static volatile boolean dhKeepHook = true;

    public static final class Module {

        public final String name;
        public final List<String> mixins = new ArrayList<>();
        /** Classes whose loading applies the mixins (forced at report time so the report is definitive). */
        public final List<String> targets = new ArrayList<>();
        public String inactiveReason;

        Module(String name) {
            this.name = name;
        }
    }

    public static final Map<String, Module> MODULES = Collections.synchronizedMap(new LinkedHashMap<>());
    /** Mixin class simple names Mixin reported as applied (postApply), with their targets. */
    public static final Map<String, Set<String>> APPLIED = new ConcurrentHashMap<>();

    private FoldModules() {}

    public static Module module(String name) {
        return MODULES.computeIfAbsent(name, Module::new);
    }

    public static void applied(String mixinClass, String target) {
        String simple = mixinClass.substring(mixinClass.lastIndexOf('.') + 1);
        APPLIED.computeIfAbsent(simple, k -> ConcurrentHashMap.newKeySet())
            .add(target);
    }
}
