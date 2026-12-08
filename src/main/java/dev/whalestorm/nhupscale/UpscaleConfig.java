package dev.whalestorm.nhupscale;

import java.io.File;

import net.minecraftforge.common.config.Configuration;

/** Settings, stored in config/nhupscale.cfg. Changing them with the keybinds saves them here too. */
public final class UpscaleConfig {

    /** Render scale presets in percent. 100 = off. Matches FSR 1's named modes. */
    public static final int[] PRESETS = { 100, 77, 67, 59, 50 };
    public static final String[] PRESET_NAMES = { "Off (native)", "Ultra Quality", "Quality", "Balanced",
        "Performance" };

    public enum Upscaler {
        FSR1,
        BILINEAR,
        DLSS
    }

    /** World render scale in percent (50..200). 100 disables everything; above 100 supersamples. */
    public static int renderScale = 100;
    /** Which filter rebuilds the full-size image. */
    public static Upscaler upscaler = Upscaler.FSR1;
    /** FSR 1 sharpening strength, 0..100. Higher is sharper. */
    public static int sharpness = 75;
    /** Phase 2 test: draw the OpenGL -> Vulkan -> OpenGL round-trip box (half world, half magenta). */
    public static boolean debugBridge = false;
    /** Phase 3: sub-pixel camera jitter (for DLSS; makes the image wobble on its own). */
    public static boolean jitter = false;
    /** Phase 3 debug: paint motion vectors over the world (red = sideways, green = vertical, blue = hand). */
    public static boolean debugMotion = false;
    public static float motionDebugGain = 0.05f;
    /** Read depth from Iris's render targets instead of the framebuffer's own depth texture. */
    public static boolean motionUseIrisDepth = true;
    /**
     * Depth source for motion vectors: 0 framebuffer/iris depth, 1 Iris depthtex1 (no translucents), 2 Iris depthtex2
     * (no hand).
     */
    public static int motionDepthSource = 0;
    public static boolean motionDiagnostics = false;
    /** DLSS render preset: 11 = K (NVIDIA's default for DLAA/Quality). */
    public static int dlssPreset = 11;
    /** Multipliers for the jitter handed to DLSS (+1/-1), in case the sign convention is flipped. */
    public static float dlssJitterSignX = 1f, dlssJitterSignY = 1f;
    /** Temporal upscaler backend: Auto (NVIDIA RTX -> DLSS, else FSR), DLSS or FSR. */
    public static String backend = "Auto";
    /** FSR's RCAS sharpening 0..100 (0 = off). */
    public static int fsrSharpness = 0;
    /** FSR quality mode while FSR runs; "SameAsQuality" follows the main quality setting. */
    public static String fsrQuality = "SameAsQuality";
    /** Pin an FSR version (part of the name the API offers, e.g. "3.1"); empty = the API's choice. */
    public static String fsrVersion = "";
    /** Linux: folder with the player's own FSR 4 library (amd_fidelityfx_upscaler_vk.so); empty = not set. */
    public static String fsrLibraryDir = "";
    public static boolean fsrDebugView = false, fsrDebugChecking = false;
    /** Multipliers for the jitter handed to FSR (+1/-1). Derived: same as DLSS (GL images are bottom-up for both). */
    public static float fsrJitterSignX = 1f, fsrJitterSignY = 1f;
    public static final String[] FSR_QUALITY_NAMES = { "SameAsQuality", "NativeAA", "Quality", "Balanced",
        "Performance", "UltraPerformance" };
    public static final int[] FSR_QUALITY_SCALES = { -1, 100, 67, 59, 50, 33 };
    /** Phase 5: sharpen texture sampling while rendering below screen resolution. */
    public static boolean mipBias = true;
    /** Extra mip bias for DLSS on top of log2(render/display) (NVIDIA: -1). */
    public static float dlssMipBiasOffset = -1f;
    /** Use NVIDIA's development DLSS DLL (watermark + debug hotkeys) instead of the release one. */
    public static boolean dlssDevDll = false;
    /** Frame-time driven dynamic resolution (DLSS only). Off = the fixed render scale, exactly as before. */
    public static boolean dynamicResolution = false;
    public static int dynTargetFps = 60;
    public static int dynHoldMs = 2000;
    public static float dynMinScale = 0.5f, dynMaxScale = 0.67f;
    /** Small FPS / frame-time / top GPU passes text in the top-left corner (Performance+ page). */
    public static volatile boolean perfOverlay = false;
    /** Say in chat when a part turns itself off (and how to fix it). Off = log only. */
    public static volatile boolean chatWarnings = true;
    /** AMD FSR 3.1 frame generation (Windows): presents through Vulkan and inserts a generated frame. */
    public static boolean frameGeneration = false;
    public static boolean vulkanPresent = false, presentMirror = false, presentOnGameWindow = false;
    /** 0 auto, 1 immediate, 2 mailbox, 3 fifo (only while vsync is off). */
    public static int presentMode = 0;
    public static boolean fgDebugView = false, fgDebugLines = false, fsrSwapchain = false, fgAsync = true,
        fgEarlyFlush = true, fgGate = true;
    /** Test only (not saved): FSR presents only generated frames. */
    public static boolean fgOnlyGenerated = false;
    /** Test only: swapchain image count (queue depth), 0 = default 3. */
    public static int fgImages = 0;
    /**
     * Present from a dedicated thread: the render thread copies its frame into a ring slot and moves on; FSR's
     * queuePresent (which waits for the previous interpolation) runs on the present thread.
     */
    public static boolean fgThreaded = true;
    /** Ring slots for threaded presentation (2-6, 0 = 3): how many frames the render thread may run ahead. */
    public static int fgQueueDepth = 0;
    /** Run FSR's async interpolation on the compute-only queue family (real async compute next to OpenGL). */
    public static boolean fgComputeQueue = false;
    /** Test: present into an owned top-level popup over the game instead of a child window. */
    public static boolean fgPopup = false;
    /** FSR swapchain pacing: safety margin (ms) and variance factor. */
    public static float fgPaceSafetyMs = 0.1f, fgPaceVariance = 0.1f;

    public static final String CAT_MAIN = Configuration.CATEGORY_GENERAL, CAT_DLSS = "dlss", CAT_DEBUG = "debug";

    /** Quality modes shown in the menu: name, render scale in percent (-1 = use customScale). */
    public static final String[] QUALITY_NAMES = { "Native", "UltraQuality", "Quality", "Balanced", "Performance",
        "UltraPerformance", "Custom" };
    public static final int[] QUALITY_SCALES = { 100, 77, 67, 59, 50, 33, -1 };
    public static String quality = "Native";
    public static int customScale = 100;

    private static Configuration config;

    private UpscaleConfig() {}

    public static Configuration config() {
        return config;
    }

    public static void load(File file) {
        config = new Configuration(file);
        // Older builds kept everything in "general" with different names; drop the leftovers.
        for (String old : new String[] { "renderScale", "debugBridge", "jitter", "dlssDevDll", "debugMotion" }) {
            config.getCategory(CAT_MAIN)
                .remove(old);
        }
        sync();
    }

    /** (Re)reads every setting from the config object; called at start and after the in-game menu changes it. */
    public static void sync() {
        config.setCategoryComment(CAT_MAIN, "Upscaling. Upscaler + quality decide how the world is drawn.");
        config.setCategoryComment(CAT_DLSS, "DLSS / FSR details (the temporal upscaler).");
        config.setCategoryComment(CAT_DEBUG, "Test views for development. Leave off for normal play.");
        config.setCategoryLanguageKey(CAT_MAIN, "nhupscale.config.cat.main");
        config.setCategoryLanguageKey(CAT_DLSS, "nhupscale.config.cat.dlss");
        config.setCategoryLanguageKey(CAT_DEBUG, "nhupscale.config.cat.debug");

        String up = prop(
            config.get(
                CAT_MAIN,
                "upscaler",
                "FSR1",
                "FSR1: sharp, edge-aware, any GPU. DLSS: temporal AI upscaling - NVIDIA DLSS on RTX cards, AMD FSR 4 (or FSR 3.1) on other GPUs, see backend (Native quality = DLAA / native AA). BILINEAR: plain stretch, for comparison.",
                new String[] { "FSR1", "DLSS", "BILINEAR" })).getString();
        upscaler = "BILINEAR".equalsIgnoreCase(up) ? Upscaler.BILINEAR
            : "DLSS".equalsIgnoreCase(up) ? Upscaler.DLSS : Upscaler.FSR1;
        quality = prop(
            config.get(
                CAT_MAIN,
                "quality",
                "Native",
                "How small the world is drawn before upscaling. Native 100%, Ultra Quality 77%, Quality 67%, Balanced 59%, Performance 50%, Ultra Performance 33%, Custom = customScale.",
                QUALITY_NAMES)).getString();
        customScale = prop(
            config.get(
                CAT_MAIN,
                "customScale",
                100,
                "Render scale in percent when quality = Custom. Above 100 supersamples (slow, uses more VRAM).",
                33,
                200)).getInt();
        sharpness = prop(
            config.get(CAT_MAIN, "sharpness", 75, "FSR 1 sharpening, 0 = softest, 100 = sharpest.", 0, 100)).getInt();
        mipBias = prop(
            config.get(
                CAT_MAIN,
                "mipBias",
                true,
                "Keep textures sharp while the world is drawn below screen resolution. Recommended on.")).getBoolean();
        chatWarnings = prop(
            config.get(
                CAT_MAIN,
                "chatWarnings",
                true,
                "Say in chat when part of NH Upscale turns itself off, and how to fix it. Off = only the log file."))
                    .getBoolean();

        String preset = prop(
            config.get(
                CAT_DLSS,
                "dlssPreset",
                "K",
                "DLSS model. K: NVIDIA's default (best quality). J: slightly less ghosting, more flicker. Default: let the driver decide. M/L: DLSS 4.5 models, sharper at Performance/Ultra Performance but 2-2.6x the cost of K on RTX 30 (needs DLSS 310.5+).",
                new String[] { "K", "J", "Default", "M", "L" })).getString();
        dlssPreset = "J".equals(preset) ? 10
            : "Default".equals(preset) ? 0 : "M".equals(preset) ? 13 : "L".equals(preset) ? 12 : 11;
        backend = prop(
            config.get(
                CAT_DLSS,
                "backend",
                "Auto",
                "Which temporal upscaler runs when upscaler = DLSS. Auto: DLSS on NVIDIA RTX cards, AMD FSR on every other GPU (FSR 4 on Radeon RX 6000 and newer, FSR 3.1 elsewhere). Changing it restarts the Vulkan bridge.",
                new String[] { "Auto", "DLSS", "FSR" })).getString();
        fsrQuality = prop(
            config.get(
                CAT_DLSS,
                "fsrQuality",
                "SameAsQuality",
                "FSR quality mode while FSR runs. SameAsQuality follows the main quality setting. NativeAA 100%, Quality 67%, Balanced 59%, Performance 50%, UltraPerformance 33%.",
                FSR_QUALITY_NAMES)).getString();
        fsrSharpness = prop(
            config.get(CAT_DLSS, "fsrSharpness", 0, "FSR sharpening (RCAS), 0 = off, 100 = sharpest.", 0, 100))
                .getInt();
        fsrVersion = prop(
            config.get(
                CAT_DLSS,
                "fsrVersion",
                "",
                "Pin an FSR version by part of its name (e.g. 3.1.6). Empty = the newest version your GPU can run. Version names are in the log."))
                    .getString();
        fsrLibraryDir = prop(
            config.get(
                CAT_DLSS,
                "fsrLibraryDir",
                "",
                "Linux only: folder with your own FSR 4 library (amd_fidelityfx_upscaler_vk.so, third-party). Tried first, before the FSR 4 / FSR 3.1 libraries in this jar. Empty = also look at the NHUPSCALE_FSR_DIR and RX_FSR4_DIR environment variables and <game>/nhupscale/fsr/. Restart the bridge (change any setting) after changing it."))
                    .getString()
                    .trim();
        // Linux only: not shown in Mod Options on Windows, where it does nothing (QA2 MG-dlss.fsrLibraryDir).
        config.getCategory(CAT_DLSS)
            .get("fsrLibraryDir")
            .setShowInGui(
                !System.getProperty("os.name", "")
                    .toLowerCase()
                    .startsWith("windows"));
        fsrDebugView = prop(
            config.get(
                CAT_DEBUG,
                "fsrDebugView",
                false,
                "FSR's debug view (motion vectors, blend factor, ...) instead of the image.")).getBoolean();
        fsrDebugChecking = prop(
            config.get(CAT_DEBUG, "fsrDebugChecking", false, "FSR checks its inputs and writes problems to the log."))
                .getBoolean();
        dynamicResolution = prop(
            config.get(
                CAT_DLSS,
                "dynamicResolution",
                false,
                "Adjust the DLSS render size every few frames to hold the target FPS (DLSS only). Max scale sets the quality tier; the render size moves between min and max scale."))
                    .getBoolean();
        dynTargetFps = prop(
            config.get(CAT_DLSS, "dynTargetFps", 60, "Frame rate dynamic resolution aims for.", 20, 360)).getInt();
        dynMinScale = (float) prop(
            config.get(
                CAT_DLSS,
                "dynMinScale",
                0.5,
                "Smallest render scale dynamic resolution may use (0.33-1.0).",
                0.33,
                1.0)).getDouble();
        dynMaxScale = (float) prop(
            config.get(
                CAT_DLSS,
                "dynMaxScale",
                0.67,
                "Largest render scale, 0.33-0.99. DLSS uses the quality tier whose render-size range contains it; min scale is raised to that tier's smallest size if needed.",
                0.33,
                0.99)).getDouble();
        if (dynMinScale > dynMaxScale) dynMinScale = dynMaxScale;
        dynHoldMs = prop(
            config.get(
                CAT_DLSS,
                "dynHoldMs",
                2000,
                "Dynamic resolution: after a render-size change, hold it at least this long (ms) and judge the next step on the frame rate of that whole time. Longer = steadier, slower to react.",
                500,
                10000)).getInt();
        dlssDevDll = prop(
            config.get(
                CAT_DLSS,
                "dlssDevDll",
                false,
                "Use NVIDIA's development DLL: watermark + debug hotkeys (CTRL+ALT+F9 jitter, CTRL+ALT+F12 overlays). Needs a restart.")
                .setRequiresMcRestart(true)).getBoolean();

        debugMotion = prop(
            config.get(
                CAT_DEBUG,
                "debugMotion",
                false,
                "Show motion vectors instead of the world. Still = black, turning = colour, hand = blue."))
                    .getBoolean();
        debugBridge = prop(
            config.get(
                CAT_DEBUG,
                "debugBridge",
                false,
                "Show the OpenGL -> Vulkan -> OpenGL test box (half world, half magenta).")).getBoolean();
        jitter = prop(
            config.get(
                CAT_DEBUG,
                "jitter",
                false,
                "Camera jitter without DLSS (makes the image wobble). DLSS turns it on by itself.")).getBoolean();
        perfOverlay = prop(
            config.get(
                CAT_DEBUG,
                "perfOverlay",
                false,
                "Top-left text: FPS, frame time and (with frameprobe) the 3 slowest GPU passes.")).getBoolean();

        frameGeneration = prop(
            config.get(
                CAT_MAIN,
                "frameGeneration",
                false,
                "AMD FSR 3.1 frame generation: shows a generated frame between every two real ones (about 2x the frames on screen, a little more latency). Needs DLSS. Windows only. Off = the game shows its frames through OpenGL exactly as before."))
                    .getBoolean();
        vulkanPresent = prop(
            config.get(
                CAT_DEBUG,
                "vulkanPresent",
                false,
                "Show frames through a Vulkan swapchain even with frame generation off (test).")).getBoolean();
        presentMirror = prop(
            config.get(
                CAT_DEBUG,
                "presentMirror",
                false,
                "Mirror the Vulkan-presented image left-right (proves Vulkan is presenting).")).getBoolean();
        presentOnGameWindow = prop(
            config.get(
                CAT_DEBUG,
                "presentOnGameWindow",
                false,
                "Test: present on the game window itself instead of a child window over it (NVIDIA refuses this: the window already has an OpenGL context)."))
                    .getBoolean();
        fsrSwapchain = prop(
            config.get(
                CAT_DEBUG,
                "fsrSwapchain",
                false,
                "Test: present through FSR's frame-generation swapchain with generation off.")).getBoolean();
        fgAsync = prop(config.get(CAT_DEBUG, "fgAsync", true, "Frame generation on the async compute queue."))
            .getBoolean();
        fgEarlyFlush = prop(
            config.get(
                CAT_DEBUG,
                "fgEarlyFlush",
                true,
                "glFlush right after the world so the GPU starts before the present waits.")).getBoolean();
        fgGate = prop(
            config.get(
                CAT_DEBUG,
                "fgGate",
                true,
                "Generate frames only while the real FPS is below half the screen refresh.")).getBoolean();
        presentMode = prop(
            config.get(
                CAT_DEBUG,
                "presentMode",
                0,
                "Vulkan present mode with vsync off: 0 auto, 1 immediate, 2 mailbox, 3 fifo.",
                0,
                3)).getInt();
        fgDebugView = prop(config.get(CAT_DEBUG, "fgDebugView", false, "FSR frame generation debug view."))
            .getBoolean();
        fgThreaded = prop(
            config.get(
                CAT_DEBUG,
                "fgThreaded",
                true,
                "Present from a dedicated thread (the game never waits for frame interpolation or vsync, only for a free slot)."))
                    .getBoolean();
        fgQueueDepth = prop(
            config.get(
                CAT_DEBUG,
                "fgQueueDepth",
                0,
                "Threaded presentation: frames the game may run ahead of the screen (2-6, 0 = 3).",
                0,
                6)).getInt();
        fgComputeQueue = prop(
            config.get(
                CAT_DEBUG,
                "fgComputeQueue",
                false,
                "Run FSR's frame interpolation on the compute-only queue family (async compute next to OpenGL)."))
                    .getBoolean();
        fgDebugLines = prop(
            config.get(CAT_DEBUG, "fgDebugLines", false, "FSR frame generation tear/pacing debug lines.")).getBoolean();

        // Menu order: what to use, how much, then the fine-tuning.
        config.setCategoryPropertyOrder(
            CAT_MAIN,
            new java.util.ArrayList<>(
                java.util.Arrays.asList(
                    "upscaler",
                    "quality",
                    "customScale",
                    "sharpness",
                    "mipBias",
                    "frameGeneration",
                    "chatWarnings")));
        config.setCategoryPropertyOrder(
            CAT_DLSS,
            new java.util.ArrayList<>(
                java.util.Arrays.asList(
                    "backend",
                    "fsrQuality",
                    "fsrSharpness",
                    "fsrVersion",
                    "fsrLibraryDir",
                    "dlssPreset",
                    "dlssDevDll",
                    "dynamicResolution",
                    "dynTargetFps",
                    "dynMinScale",
                    "dynMaxScale",
                    "dynHoldMs")));
        config.setCategoryPropertyOrder(
            CAT_DEBUG,
            new java.util.ArrayList<>(
                java.util.Arrays.asList(
                    "debugMotion",
                    "debugBridge",
                    "jitter",
                    "perfOverlay",
                    "fsrDebugView",
                    "fsrDebugChecking")));
        renderScale = scaleFor(quality);
        dev.whalestorm.nhupscale.fold.FoldConfig.sync(config);
        dev.whalestorm.nhupscale.perf.PerfTweaks.sync(config);
        if (config.hasChanged()) config.save();
    }

    private static net.minecraftforge.common.config.Property prop(net.minecraftforge.common.config.Property p) {
        return p.setLanguageKey("nhupscale.config." + p.getName());
    }

    public static int scaleFor(String q) {
        for (int i = 0; i < QUALITY_NAMES.length; i++) {
            if (QUALITY_NAMES[i].equalsIgnoreCase(q))
                return QUALITY_SCALES[i] < 0 ? Math.max(33, Math.min(200, customScale)) : QUALITY_SCALES[i];
        }
        return 100;
    }

    /** Render scale for the FSR quality override, or -1 to follow the main quality setting. */
    public static int fsrQualityScale() {
        for (int i = 0; i < FSR_QUALITY_NAMES.length; i++) {
            if (FSR_QUALITY_NAMES[i].equalsIgnoreCase(fsrQuality)) return FSR_QUALITY_SCALES[i];
        }
        return -1;
    }

    /** Saves what the keybinds change (upscaler, quality). */
    public static void save() {
        if (config == null) return;
        config.get(CAT_MAIN, "upscaler", "FSR1")
            .set(upscaler.name());
        config.get(CAT_MAIN, "quality", "Native")
            .set(quality);
        config.get(CAT_MAIN, "sharpness", 75)
            .set(sharpness);
        config.save();
    }

    /** Index into PRESETS of the current scale, or -1 if the config holds a custom value. */
    public static int presetIndex() {
        for (int i = 0; i < PRESETS.length; i++) if (PRESETS[i] == renderScale) return i;
        return -1;
    }
}
