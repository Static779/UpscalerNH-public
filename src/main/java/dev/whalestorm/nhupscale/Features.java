package dev.whalestorm.nhupscale;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

import dev.whalestorm.nhupscale.fold.FoldModules;
import dev.whalestorm.nhupscale.fold.ModuleSwitches;

/**
 * Diagnostics switches (config/nhupscale.cfg, category "features"; Performance+ "Diagnostics / feature toggles"):
 * a master switch ("NH Upscale: everything off") and one absolute on/off per feature, to narrow down a performance
 * problem by switching parts off one at a time.
 *
 * <p>
 * "Off" means the feature's code does nothing: every hook returns at its first line (one static read), nothing is
 * allocated, queried or bound, its event handlers are unregistered, and what it holds is released when it goes off
 * (Vulkan bridge + DLSS/FSR feature, scaled framebuffers, mip bias back to 0, VRS off, shader packs re-read without
 * the pinning rewrite / Photonics defines). Every switch applies LIVE (the next frame). A feature that is off when the
 * game STARTS gets no hooks at all (its mixins are not applied: as close to "not installed" as it gets); turning it on
 * after such a start needs a restart, and the log line and the Performance+ row say so.
 *
 * <p>
 * Hooks read the effective public booleans below ({@code master && own switch && what it needs}); {@link #calls}
 * counts hook calls that did work (after the gate), per feature, for {@link #report} (test drivers: claudetest
 * {@code call dev.whalestorm.nhupscale.Features report}).
 */
public final class Features {

    public static final String CATEGORY = "features";

    public static final int UPSCALER = 0, TEMPORAL = 1, JITTER = 2, MIP_BIAS = 3, DH_LOD = 4, DYNRES = 5,
        DYNRES_PIN = 6, FRAME_GEN = 7, VRS = 8, SHADOW_THROTTLE = 9, PHOTONICS_HDR_FIX = 10, PHOTONICS_RELOAD = 11,
        DH_MATRIX_FIX = 12, HOLO_FOG_FIX = 13, CHROMA_HUD_FIX = 14, FRAME_PROBE = 15, GPU_TIMERS = 16,
        PERF_OVERLAY = 17, CHAT_WARNINGS = 18, N = 19;

    /** Config keys (prefixed so Performance+'s case-insensitive soft lookups never match them). */
    public static final String[] KEY = { "featureUpscaler", "featureTemporalUpscaler", "featureJitter",
        "featureMipBias", "featureDhLod", "featureDynamicResolution", "featureDynresPinning", "featureFrameGeneration",
        "featureVrs", "featureShadowThrottle", "featurePhotonicsHdrFix", "featurePhotonicsReloadGuard",
        "featureDhMatrixFix", "featureHoloFogFix", "featureChromaHudFix", "featureFrameProbe", "featureGpuTimers",
        "featurePerfOverlay", "featureChatWarnings" };

    public static final String[] NAME = { "Upscaler (render scale)", "Temporal upscaler", "Camera jitter", "Mip bias",
        "DH LOD integration", "Dynamic resolution", "Dynres pinning", "Frame generation", "VRS", "Shadow throttle",
        "Photonics HDR fix", "Photonics reload guard", "DH matrix fix", "Holo fog fix", "Chroma HUD fix",
        "Frame profiler", "GPU timers", "FPS overlay", "Chat warnings" };

    /** What switching it off stops (cfg comment, Performance+ tooltip, docs). */
    public static final String[] WHAT = {
        "Render-scale framebuffer swap, FSR 1 / bilinear / DLSS / FSR upscaling, the Vulkan bridge and NGX (released), "
            + "camera jitter, motion vectors, mip bias (set back to 0), Distant Horizons LOD jitter + depth copy, "
            + "automatic retries. The world is drawn at native size exactly as without NH Upscale. Everything that "
            + "belongs to the upscaler (temporal pass, jitter, mip bias, DH LOD, dynamic resolution, frame generation) "
            + "goes off with it.",
        "DLSS / FSR 2+ temporal pass, its motion-vector pass and textures, the Vulkan bridge (released). The render "
            + "scale stays: the world is upscaled by the spatial FSR 1 / bilinear pass instead. Dynamic resolution and "
            + "frame generation need it and go off with it.",
        "Sub-pixel camera jitter on the world, hand and Distant Horizons projections (DLSS/FSR still run, without "
            + "jitter: less anti-aliasing).",
        "Texture mip bias (samplers + block/item atlases set back to 0).",
        "Distant Horizons hooks of the upscaler: LOD projection jitter, LOD depth copy for motion vectors, DH "
            + "anti-aliasing override (given back). Far terrain may smear with DLSS while it is off.",
        "The frame-time controller and its per-frame shader-pack check. The fixed Quality scale is used.",
        "Iris render-target pinning hooks: shader-source rewrite, the uniform set on every program bind, viewport "
            + "remap, mip fill, the resize counter. Shader packs are re-read (reload) when it changes while pinning is "
            + "in use.",
        "Vulkan presentation and FSR 3.1 frame generation (presenter stopped), its per-frame present hook and frame "
            + "counters.",
        "Variable Rate Shading: rate-image build, shading-rate state, the pre-hand depth copy it asks Iris for.",
        "Shadow-map throttle: no skipped shadow frames, no snap-grid tracking; Iris renders shadows every frame.",
        "PhotonicsNH + GTNH-HDR define-list fix. Shader packs are re-read (reload): with HDR installed Photonics is "
            + "then inactive. The reload guard needs it and goes off with it. Also stops the idle check "
            + "(photonics.idleWhenUnused): PhotonicsNH then allocates its structure buffers even for packs that do not "
            + "read them.",
        "Photonics reload-loop guard: PhotonicsNH's own reload after every failed pass comes back (with Complementary "
            + "HDR that is an endless reload loop).",
        "Distant Horizons + shaders: upload of the DH matrices Angelica 2.2.47 drops (Shadow Quality off). Off = LODs "
            + "may vanish with such packs.",
        "HoloInventory: hologram drawn with fog off.",
        "Chroma Patch: font antialiasing restored after the world pass (handler unregistered).",
        "Frame profiler (frameprobe): every profiler-section hook, GPU timestamp queries, GC listener.",
        "NH Upscale's own GL timestamp queries + CPU timing around the world render (overlay / self-test numbers).",
        "Top-left FPS text (handlers unregistered).",
        "Chat lines when a part turns itself off (log only; handler unregistered)." };

    /** Features whose hooks are mixins: off at startup = not applied, so on again needs a restart. */
    private static final boolean[] HAS_MIXINS = { true, false, false, false, true, false, true, true, true, true, true,
        true, true, true, false, true, false, false, false };

    /** What a feature needs (it goes off with it): index of the parent, or -1. Parents have lower indices. */
    private static final int[] NEEDS = { -1, UPSCALER, UPSCALER, UPSCALER, UPSCALER, TEMPORAL, -1, TEMPORAL, -1, -1, -1,
        PHOTONICS_HDR_FIX, -1, -1, -1, -1, -1, -1, -1 };

    /** Name of the feature this one needs, or null. */
    public static String needs(int f) {
        return NEEDS[f] < 0 ? null : NAME[NEEDS[f]];
    }

    /** Off at startup = its hooks are not applied (restart to turn it back on). */
    public static boolean startupOnly(int f) {
        return HAS_MIXINS[f];
    }

    // effective switches read by hooks (master && own && dependencies)
    public static volatile boolean master = true, upscaler = true, temporal = true, jitter = true, mipBias = true,
        dhLod = true, dynres = true, dynresPin = true, frameGen = true, vrs = true, shadowThrottle = true,
        photonicsHdrFix = true, photonicsReload = true, holoFogFix = true, chromaHudFix = true, frameProbe = true,
        chatWarnings = true, perfOverlay = true, gpuTimers = true, dhMatrixFix = true;

    /** Hook calls that did work since the last {@link #report}, per feature (render thread; approximate elsewhere). */
    public static final long[] calls = new long[N];

    private static final boolean[] own = new boolean[N];
    private static final boolean[] eff = new boolean[N];
    private static boolean ownMaster = true, synced;
    private static long reportNs;

    private Features() {}

    static {
        for (int i = 0; i < N; i++) own[i] = eff[i] = true;
    }

    public static boolean on(int f) {
        return eff[f];
    }

    /** Hooks of this feature were applied at startup (false = turning it on needs a restart). */
    public static boolean hooksApplied(int f) {
        switch (f) {
            case UPSCALER:
                return FoldModules.coreHooks;
            case FRAME_GEN:
                return FoldModules.presentHook;
            case DH_MATRIX_FIX:
                return FoldModules.lodProgramHook && FoldModules.dhKeepHook;
            case DH_LOD:
                return FoldModules.dhLodHooks;
            case PHOTONICS_RELOAD:
                return hooksApplied(PHOTONICS_HDR_FIX) && FoldModules.photonicsReloadHook;
            case VRS:
                return FoldModules.vrs || !moduleQueuedReasonIsStartup("vrs");
            case SHADOW_THROTTLE:
                return FoldModules.shadowThrottle || !moduleQueuedReasonIsStartup("shadowThrottle");
            case DYNRES_PIN:
                return FoldModules.dynresPinning || !moduleQueuedReasonIsStartup("dynresPinning");
            case PHOTONICS_HDR_FIX:
                return FoldModules.photonicsHdrFix || !moduleQueuedReasonIsStartup("photonicsHdrFix");
            case HOLO_FOG_FIX:
                return FoldModules.holoFogFix || !moduleQueuedReasonIsStartup("holoFogFix");
            case FRAME_PROBE:
                return FoldModules.frameProbe || !moduleQueuedReasonIsStartup("frameProbe");
            default:
                return true;
        }
    }

    /** The module was left out at startup because of a features switch (not a missing mod or a modules switch). */
    private static boolean moduleQueuedReasonIsStartup(String module) {
        FoldModules.Module m = FoldModules.MODULES.get(module);
        return m != null && m.inactiveReason != null && m.inactiveReason.contains("features.");
    }

    /** Why the feature has no effect even when on (missing mod, modules.* switch), or null. */
    public static String noEffectReason(int f) {
        String module = f == VRS ? "vrs"
            : f == SHADOW_THROTTLE ? "shadowThrottle"
                : f == DYNRES_PIN ? "dynresPinning"
                    : f == PHOTONICS_HDR_FIX || f == PHOTONICS_RELOAD ? "photonicsHdrFix"
                        : f == HOLO_FOG_FIX ? "holoFogFix"
                            : f == FRAME_PROBE ? "frameProbe" : f == CHROMA_HUD_FIX ? "chromaHudFix" : null;
        if (module == null) return null;
        FoldModules.Module m = FoldModules.MODULES.get(module);
        return m == null ? null : m.inactiveReason;
    }

    /** Reads the features category (called from UpscaleConfig.sync: start, Mod Options, Performance+, drivers). */
    public static void sync(Configuration c) {
        c.setCategoryComment(
            CATEGORY,
            "Diagnostics: absolute on/off switches to narrow down a problem. Off = that part of NH Upscale does nothing "
                + "(applies live, next frame). A feature that is off when the game STARTS gets no hooks at all; turning "
                + "it back on after such a start needs a restart. Same switches: Video Settings -> Performance+ -> "
                + "Diagnostics / feature toggles.");
        List<String> order = new ArrayList<>();
        order.add(ModuleSwitches.MASTER);
        ownMaster = c.get(
            CATEGORY,
            ModuleSwitches.MASTER,
            true,
            "Master switch. false = NH Upscale: everything off (pure Angelica path: no framebuffer swap, no upscaler, "
                + "no hooks doing work; the perf.* tweaks stop too). Live; restart with it off and no NH Upscale hook is applied at all (only the "
                + "Performance+ page stays).")
            .getBoolean();
        for (int i = 0; i < N; i++) {
            Property p = c.get(
                CATEGORY,
                KEY[i],
                true,
                NAME[i] + ". Off = "
                    + WHAT[i]
                    + (HAS_MIXINS[i] ? " Live; off at startup = its hooks are not applied (restart to turn back on)."
                        : " Live."));
            own[i] = p.getBoolean();
            order.add(KEY[i]);
        }
        c.setCategoryPropertyOrder(CATEGORY, order);
        apply();
    }

    /** Effective switches from master + own + dependencies; transitions and one INFO line per change. */
    private static synchronized void apply() {
        boolean[] next = new boolean[N];
        for (int i = 0; i < N; i++) next[i] = ownMaster && own[i];
        // Dependencies (NEEDS; parents have lower indices, so one pass settles chains): dynamic resolution and frame
        // generation need the temporal upscaler, which needs the render scale; the reload guard belongs to the
        // Photonics fix.
        for (int i = 0; i < N; i++) if (NEEDS[i] >= 0 && !next[NEEDS[i]]) next[i] = false;
        boolean first = !synced;
        synced = true;
        boolean masterChanged = master != ownMaster;
        List<String> turnedOff = new ArrayList<>(), turnedOn = new ArrayList<>();
        boolean[] was = eff.clone();
        for (int i = 0; i < N; i++) {
            eff[i] = next[i];
            if (was[i] != next[i]) (next[i] ? turnedOn : turnedOff).add(NAME[i]);
        }
        publish();
        if (first) {
            List<String> off = new ArrayList<>();
            for (int i = 0; i < N; i++) if (!eff[i]) off.add(NAME[i]);
            NHUpscale.LOG.info(
                "Features: master={} off={}{}",
                master ? "on" : "OFF (NH Upscale: everything off)",
                off,
                ModuleSwitches.featureAtStartup(null) ? "" : " - started with everything off: no hooks applied");
            refreshHandlers();
            return;
        }
        // Transitions (client thread = render thread, between frames: GUI apply, config event, test driver).
        boolean reload = false;
        List<String> notes = new ArrayList<>();
        int[] order = new int[N];
        int k = 0;
        for (int i = N - 1; i >= 0; i--) if (was[i] && !eff[i]) order[k++] = i; // off: dependents first
        for (int i = 0; i < N; i++) if (!was[i] && eff[i]) order[k++] = i; // on: parents first
        for (int j = 0; j < k; j++) {
            int i = order[j];
            try {
                String note = transition(i, eff[i]);
                if ("RELOAD".equals(note)) reload = true;
                else if (note != null) notes.add(NAME[i] + ": " + note);
            } catch (Throwable t) {
                NHUpscale.LOG.warn("Feature {}: switching {} failed: {}", NAME[i], eff[i] ? "on" : "off", t.toString());
            }
        }
        refreshHandlers();
        if (reload) notes.add(reloadShaders());
        if (masterChanged) {
            NHUpscale.LOG.info(
                "Feature NH Upscale (everything, master switch): {} - turned {}: {}{}",
                master ? "on" : "off",
                master ? "on" : "off",
                master ? turnedOn : turnedOff,
                notes.isEmpty() ? "" : " (" + String.join("; ", notes) + ")");
            return;
        }
        for (int i = 0; i < N; i++) {
            if (was[i] == eff[i]) continue;
            String n = null;
            for (String s : notes) if (s.startsWith(NAME[i] + ": ")) n = s.substring(NAME[i].length() + 2);
            boolean parentChanged = false;
            for (int x = NEEDS[i]; x >= 0; x = NEEDS[x]) if (was[x] != eff[x]) parentChanged = true;
            if (parentChanged && own[i]) continue; // said with the feature it needs
            List<String> deps = new ArrayList<>();
            if (own[i]) for (int d = 0; d < N; d++) if (d != i && dependsOn(d, i) && was[d] != eff[d] && own[d]) {
                String dn = null;
                for (String s : notes) if (s.startsWith(NAME[d] + ": ")) dn = s.substring(NAME[d].length() + 2);
                deps.add(dn == null ? NAME[d] : NAME[d] + " (" + dn + ")");
            }
            NHUpscale.LOG.info(
                "Feature {}: {}{}{}{}",
                NAME[i],
                eff[i] ? "on" : "off",
                deps.isEmpty() ? "" : " (also " + (eff[i] ? "on" : "off") + ": " + deps + ", they need it)",
                n == null ? "" : " (" + n + ")",
                reload && (i == DYNRES_PIN || i == PHOTONICS_HDR_FIX) ? " (shader pack reloaded)" : "");
        }
    }

    /** f needs p, directly or through another feature. */
    private static boolean dependsOn(int f, int p) {
        for (int x = NEEDS[f]; x >= 0; x = NEEDS[x]) if (x == p) return true;
        return false;
    }

    private static void publish() {
        master = ownMaster;
        upscaler = eff[UPSCALER];
        temporal = eff[TEMPORAL];
        jitter = eff[JITTER];
        mipBias = eff[MIP_BIAS];
        dhLod = eff[DH_LOD];
        photonicsReload = eff[PHOTONICS_RELOAD];
        dynres = eff[DYNRES];
        dynresPin = eff[DYNRES_PIN];
        frameGen = eff[FRAME_GEN];
        vrs = eff[VRS];
        shadowThrottle = eff[SHADOW_THROTTLE];
        photonicsHdrFix = eff[PHOTONICS_HDR_FIX];
        holoFogFix = eff[HOLO_FOG_FIX];
        chromaHudFix = eff[CHROMA_HUD_FIX];
        frameProbe = eff[FRAME_PROBE];
        chatWarnings = eff[CHAT_WARNINGS];
        perfOverlay = eff[PERF_OVERLAY];
        gpuTimers = eff[GPU_TIMERS];
        dhMatrixFix = eff[DH_MATRIX_FIX];
    }

    /** Event handlers follow the switches (registered only while they have work). Also after any settings change. */
    public static void refreshHandlers() {
        dev.whalestorm.nhupscale.settings.PerfOverlay.refresh();
        ChatWarn.refresh();
        dev.whalestorm.nhupscale.fold.FoldRuntime.refresh();
        KeyHandler.refresh();
    }

    /**
     * One feature changed (render thread). Returns a short note for the log line, "RELOAD" when the shader pack must
     * be re-read, or null.
     */
    private static String transition(int f, boolean on) {
        Minecraft mc = Minecraft.getMinecraft();
        String restart = on && !hooksApplied(f) ? "restart required: its hooks were not applied at startup" : null;
        switch (f) {
            case UPSCALER:
                if (!on) return RenderScale.releaseForFeatureOff(mc);
                return restart;
            case TEMPORAL:
                if (!on) return releaseTemporal(mc);
                return restart;
            case JITTER:
                if (!on) FrameState.jitterOff();
                return restart;
            case MIP_BIAS:
                if (!on && upscaler) {
                    float before = MipBias.current;
                    MipBias.apply(mc, 0f);
                    return before != 0f ? "mip bias " + before + " -> 0" : null;
                }
                return restart;
            case DH_LOD:
                if (!on) DhCompat.featureOff();
                return restart;
            case DYNRES:
                if (!on) DynamicRes.reset();
                return restart;
            case DYNRES_PIN:
                if (restart != null) return restart;
                return dev.whalestorm.nhupscale.fold.DynresPin.featureSwitched(on) ? "RELOAD" : null;
            case FRAME_GEN:
                if (!on) dev.whalestorm.nhupscale.bridge.FrameGen.featureOff();
                return restart;
            case VRS:
                if (!on) dev.whalestorm.nhupscale.fold.VrsManager.featureOff();
                return restart;
            case SHADOW_THROTTLE:
                if (on) dev.whalestorm.nhupscale.fold.ShadowThrottle.featureOn();
                return restart;
            case PHOTONICS_HDR_FIX:
                if (restart != null) return restart;
                return FoldModules.photonicsHdrFix ? "RELOAD" : null;
            case FRAME_PROBE:
                if (on) dev.whalestorm.nhupscale.probe.Probe.resume();
                else dev.whalestorm.nhupscale.probe.Probe.suspend();
                return restart;
            case GPU_TIMERS:
                if (on) RenderScale.resetTimers();
                return null;
            default:
                return restart;
        }
    }

    /**
     * Temporal upscaler off: DLSS/FSR stop (Dlss.active() is false from now); the bridge and motion vectors are freed.
     */
    private static String releaseTemporal(Minecraft mc) {
        List<String> done = new ArrayList<>();
        try {
            if (dev.whalestorm.nhupscale.bridge.VulkanBridge.running()) {
                dev.whalestorm.nhupscale.bridge.VulkanBridge.restart(mc);
                done.add("Vulkan bridge + DLSS/FSR released");
            }
        } catch (Throwable t) {
            done.add("bridge release failed: " + t);
        }
        try {
            if (!UpscaleConfig.debugMotion && MotionVectors.release()) done.add("motion vectors freed");
        } catch (Throwable t) {
            done.add("motion vector release failed: " + t);
        }
        return done.isEmpty() ? "nothing was allocated" : String.join(", ", done);
    }

    /** Re-reads the shader pack (Iris.reload) when one is in use; the pinning rewrite / defines follow the switches. */
    private static String reloadShaders() {
        try {
            if (!net.irisshaders.iris.api.v0.IrisApi.getInstance()
                .isShaderPackInUse()) return "no shader pack in use, no reload";
            long t0 = System.nanoTime();
            Class.forName("net.coderbot.iris.Iris")
                .getMethod("reload")
                .invoke(null);
            return String.format(Locale.ROOT, "shader pack reloaded in %d ms", (System.nanoTime() - t0) / 1_000_000L);
        } catch (Throwable t) {
            return "shader reload failed: " + t;
        }
    }

    /**
     * Test driver input (claudetest {@code set dev.whalestorm.nhupscale.Features driver <list>}): comma list of
     * {@code key=true|false}; keys are the cfg keys, {@code nhupscaleOn} (master) or {@code all} (every feature key).
     */
    public static String driver = "";

    /**
     * Test hook (claudetest {@code call dev.whalestorm.nhupscale.Features applyDriver}): applies {@link #driver} the
     * way the Performance+ page does (config properties, then the normal settings sync), on the calling (client)
     * thread. Not saved to disk.
     */
    public static String applyDriver() {
        Configuration c = UpscaleConfig.config();
        List<String> set = new ArrayList<>();
        for (String part : driver.split(",")) {
            String[] kv = part.trim()
                .split("=");
            if (kv.length != 2) continue;
            boolean v = Boolean.parseBoolean(kv[1].trim());
            String k = kv[0].trim();
            if (k.equals("all")) {
                for (String key : KEY) c.get(CATEGORY, key, true)
                    .set(v);
            } else c.get(CATEGORY, k, true)
                .set(v);
            set.add(k + "=" + v);
        }
        UpscaleConfig.sync();
        refreshHandlers();
        return "driver set " + set + " -> " + report();
    }

    /**
     * Test hook (claudetest "call"): every switch, and the hook calls that did work per feature since the last call
     * (with the seconds they cover). Resets the counters.
     */
    public static String report() {
        long now = System.nanoTime();
        double secs = reportNs == 0 ? 0 : (now - reportNs) / 1e9;
        reportNs = now;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "FEATURES secs=%.1f master=%s", secs, master ? "on" : "OFF"));
        for (int i = 0; i < N; i++) {
            long n = calls[i];
            calls[i] = 0;
            sb.append(" | ")
                .append(KEY[i].substring(7))
                .append('=')
                .append(eff[i] ? "on" : "off")
                .append(' ')
                .append(n);
        }
        return sb.toString();
    }
}
