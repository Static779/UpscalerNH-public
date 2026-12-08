package dev.whalestorm.nhupscale.fold;

import net.minecraftforge.common.config.Configuration;

/**
 * Settings of the modules folded in from the Angelica fork and the small fix mods, kept in config/nhupscale.cfg.
 * Every default reproduces the old behaviour: fork defaults (shadowUpdateInterval 1, VRS off) and the fix mods
 * installed (holo fog fix, chroma HUD fix, frame probe on; the probe's own settings stay in config/frameprobe.cfg).
 */
public final class FoldConfig {

    public static final String CAT_MODULES = "modules", CAT_SHADOWS = "shadows", CAT_VRS = "vrs",
        CAT_DYNRES = "dynres_pinning";

    // modules (read once at game start: they decide which mixins are applied)
    public static boolean moduleShadowThrottle = true, moduleVrs = true, moduleHoloFogFix = true,
        moduleChromaHudFix = true, moduleFrameProbe = true, moduleDynresPinning = true, modulePhotonicsHdrFix = true;

    /** Re-render the shader shadow map only every Nth frame (1 = every frame). Was AngelicaConfig. */
    public static int shadowUpdateInterval = 1;

    // VRS (was AngelicaConfig)
    public static boolean enableVRS = false;
    public static String[] vrsPrograms = new String[0];
    public static boolean vrsScaledPasses = false;
    public static String vrsMaxRate = "2x2";
    public static double vrsColorEdgeThreshold = 0.004;

    /** Dynamic resolution: keep Iris render targets at the max size instead of resizing them on every scale step. */
    public static boolean pinTargets = false;

    public static final String CAT_PHOTONICS = "photonics";
    /** PhotonicsNH: no structure buffers / section capture while no pass and no pack program reads the structure. */
    public static boolean photonicsIdleWhenUnused = true;
    /** PhotonicsNH: remember a pack's shader-compile fallback (per pack + settings) so the next load skips it. */
    public static boolean photonicsRememberFallback = true;

    private FoldConfig() {}

    public static void sync(Configuration c) {
        c.setCategoryComment(
            CAT_MODULES,
            "Optional modules folded into NH Upscale (restart to apply). Off = its mixins are not applied at all.");
        c.setCategoryRequiresMcRestart(CAT_MODULES, true);
        moduleShadowThrottle = c
            .get(
                CAT_MODULES,
                "shadowThrottle",
                true,
                "Shadow map throttle for shader packs (see the shadows category).")
            .getBoolean();
        moduleVrs = c.get(CAT_MODULES, "vrs", true, "Variable Rate Shading hooks (see the vrs category).")
            .getBoolean();
        moduleHoloFogFix = c
            .get(
                CAT_MODULES,
                "holoFogFix",
                true,
                "HoloInventory: draw the hologram with fog off (was holofogfix). No effect without HoloInventory.")
            .getBoolean();
        moduleChromaHudFix = c.get(
            CAT_MODULES,
            "chromaHudFix",
            true,
            "Chroma Patch: restore font antialiasing after the world pass (was chromahudfix). No effect without Chroma Patch.")
            .getBoolean();
        moduleFrameProbe = c
            .get(
                CAT_MODULES,
                "frameProbe",
                true,
                "Per-section CPU/GPU frame profiler (was frameprobe). Its settings stay in config/frameprobe.cfg.")
            .getBoolean();
        moduleDynresPinning = c.get(
            CAT_MODULES,
            "dynresPinning",
            true,
            "Hooks for dynamic-resolution render-target pinning (nothing changes unless dynres_pinning.pinTargets is on).")
            .getBoolean();
        modulePhotonicsHdrFix = c.get(
            CAT_MODULES,
            "photonicsHdrFix",
            true,
            "PhotonicsNH + GTNH-HDR: define PHOTONICS (HDR's define-list hook otherwise hides PhotonicsNH's). Only applied when both are loaded.")
            .getBoolean();

        c.setCategoryComment(CAT_SHADOWS, "Shader shadow map (moved here from Angelica).");
        shadowUpdateInterval = c.get(
            CAT_SHADOWS,
            "shadowUpdateInterval",
            1,
            "Re-render the shader shadow map only every Nth frame (1 = every frame). Higher values trade shadow freshness for FPS.",
            1,
            8)
            .getInt();

        c.setCategoryComment(CAT_VRS, "Variable Rate Shading via GL_NV_shading_rate_image (moved here from Angelica).");
        enableVRS = c.get(
            CAT_VRS,
            "enableVRS",
            false,
            "NVIDIA Turing or newer. Off = no change. Shades flat screen tiles at a coarser rate to save fragment cost.")
            .getBoolean();
        vrsPrograms = c.get(
            CAT_VRS,
            "vrsPrograms",
            new String[0],
            "Iris programs VRS may coarsen, by program name (e.g. composite1, deferred1). Empty = VRS never applies. "
                + "Only list low-frequency passes (blurs, bloom, half-res volumetrics). final is refused even if listed.")
            .getStringList();
        vrsScaledPasses = c.get(
            CAT_VRS,
            "vrsScaledPasses",
            false,
            "Also apply VRS to any deferred/composite pass the pack draws below full resolution (scale.<pass> < 1).")
            .getBoolean();
        vrsMaxRate = c
            .get(CAT_VRS, "vrsMaxRate", "2x2", "Coarsest VRS rate: 2x2 or 4x4.", new String[] { "2x2", "4x4" })
            .getString();
        vrsColorEdgeThreshold = c.get(
            CAT_VRS,
            "vrsColorEdgeThreshold",
            0.004,
            "Largest colour error (0..1, gamma-2 space) coarse shading may make in a VRS tile: every pixel is compared with the pixel that would shade its 2x2 (4x4) block. Lower = stricter.",
            0.0,
            1.0)
            .getDouble();

        c.setCategoryComment(
            CAT_DYNRES,
            "EXPERIMENTAL. Dynamic resolution + shader pack: keep Iris render targets at the max size, draw into the current rectangle.");
        pinTargets = c.get(
            CAT_DYNRES,
            "pinTargets",
            false,
            "Keep Iris render targets at the max dynres size (no reallocation on scale steps). Needs a shader reload to apply.")
            .getBoolean();

        c.setCategoryComment(
            CAT_PHOTONICS,
            "PhotonicsNH helpers (module photonicsHdrFix). No effect without PhotonicsNH.");
        photonicsIdleWhenUnused = c.get(
            CAT_PHOTONICS,
            "idleWhenUnused",
            true,
            "When the pack ends up with indirect light and traced lamps off and none of its programs reads the Photonics structure (e.g. after a fallback), keep Photonics idle: no 384 MiB structure buffers, no section capture.")
            .getBoolean();
        photonicsRememberFallback = c.get(
            CAT_PHOTONICS,
            "rememberFallback",
            true,
            "Remember which Photonics passes failed to compile for a pack + its settings (config/nhupscale-photonics-fallback.properties), so later loads start in that fallback instead of reloading the pack 1-2 extra times. Changing a pack setting or pack file retries.")
            .getBoolean();

        dev.whalestorm.nhupscale.Features.sync(c);
    }
}
