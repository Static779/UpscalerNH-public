package dev.whalestorm.nhupscale.settings;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import net.minecraft.client.Minecraft;
import net.minecraftforge.common.config.Configuration;

import com.google.common.collect.ImmutableList;

import dev.whalestorm.nhupscale.DynamicRes;
import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.Recovery;
import dev.whalestorm.nhupscale.RenderScale;
import dev.whalestorm.nhupscale.UpscaleConfig;
import dev.whalestorm.nhupscale.bridge.Dlss;
import dev.whalestorm.nhupscale.bridge.VulkanBridge;
import me.jellysquid.mods.sodium.client.gui.options.ActionOption;
import me.jellysquid.mods.sodium.client.gui.options.OptionFlag;
import me.jellysquid.mods.sodium.client.gui.options.OptionGroup;
import me.jellysquid.mods.sodium.client.gui.options.OptionImpl;
import me.jellysquid.mods.sodium.client.gui.options.OptionPage;
import me.jellysquid.mods.sodium.client.gui.options.control.CyclingControl;
import me.jellysquid.mods.sodium.client.gui.options.control.SliderControl;
import me.jellysquid.mods.sodium.client.gui.options.control.TickBoxControl;
import me.jellysquid.mods.sodium.client.gui.options.storage.OptionStorage;

/**
 * "Performance+" page in Angelica's Video Settings (added by MixinVideoOptionsScreen_PerfPage). One place for
 * upscaling, dynamic resolution, frame generation, shadow throttling, VRS and the frame profiler.
 *
 * <p>
 * Storage is NH Upscale's own {@code nhupscale.cfg} (the same {@link Configuration} its Mod Options screen edits);
 * Apply saves it and re-syncs exactly like that screen does. Settings that live elsewhere (the Angelica fork's
 * shadow/VRS fields, standalone frameprobe) are found by {@link Knob} lookups and greyed out when absent.
 *
 * <p>
 * This class touches Angelica's options GUI classes, so it is only ever loaded from the mixin on that screen.
 */
public final class PerfPlusPage {

    public static final String PAGE_NAME = "Performance+";
    private static final String H = "§6§l"; // header style: gold, bold
    private static final String GREY = "§7";
    private static final String[] ANGELICA = { "com.gtnewhorizons.angelica.config.AngelicaConfig" };
    private static final String[] PROBE = { "com.local.frameprobe.Probe", "dev.whalestorm.nhupscale.frameprobe.Probe",
        "dev.whalestorm.nhupscale.probe.Probe" };

    private PerfPlusPage() {}

    // ---------------------------------------------------------------- enums shown in cycling controls

    public enum Quality {
        Native,
        UltraQuality,
        Quality,
        Balanced,
        Performance,
        UltraPerformance,
        Custom
    }

    static final String[] QUALITY_LABELS = { "Native 100%", "Ultra Q. 77%", "Quality 67%", "Balanced 59%",
        "Perform. 50%", "Ultra P. 33%", "Custom" };

    public enum Preset {
        K,
        J,
        Default,
        M,
        L
    }

    static final String[] PRESET_LABELS = { "K (rec.)", "J", "Driver", "M (heavy)", "L (heavy)" };

    public enum Rate {
        R2,
        R4
    }

    /** VRS pass lists per pack (QA2 MG-vrs.vrsPrograms: the list could only be edited in nhupscale.cfg). */
    public enum PassPreset {

        CUSTOM(null),
        NONE(""),
        COMPLEMENTARY("composite1,composite2,deferred1"),
        ECLIPSE("composite3,composite7,composite8,composite9,composite10"),
        SOLAS("composite1,composite13");

        final String list;

        PassPreset(String list) {
            this.list = list;
        }

        static PassPreset of(String[] current) {
            String joined = String.join(",", current == null ? new String[0] : current)
                .replace(" ", "");
            for (PassPreset p : values()) if (p.list != null && p.list.equals(joined)) return p;
            return CUSTOM;
        }
    }

    // ---------------------------------------------------------------- storage: nhupscale.cfg + soft owners

    /** One storage for the page: Apply saves nhupscale.cfg, re-syncs, and runs any queued foreign saver. */
    static final class Storage implements OptionStorage<Configuration> {

        @Override
        public Configuration getData() {
            return UpscaleConfig.config();
        }

        @Override
        public void save() {
            // Lowest scale is clamped here, after every binding of this Apply ran (Highest may come after it).
            if (pendingMinPct >= 0) {
                double max = prop(UpscaleConfig.CAT_DLSS, "dynMaxScale").getDouble();
                prop(UpscaleConfig.CAT_DLSS, "dynMinScale").set(Math.min(pendingMinPct / 100.0, max));
                pendingMinPct = -1;
            }
            Configuration c = UpscaleConfig.config();
            if (c != null && c.hasChanged()) c.save();
            UpscaleConfig.sync();
            Knob.flush();
            frameGenSettingsChanged();
            Recovery.requestManualRetry();
            // Rows whose shown value may differ from what was entered (clamped) re-read the stored value.
            for (OptionImpl<?, ?> o : REFRESH_AFTER_SAVE) o.reset();
            NHUpscale.LOG.info(
                String.format(
                    Locale.ROOT,
                    "Performance+ applied: upscaler=%s quality=%s (%d%%) preset=%d dynRes=%s target=%d min=%.2f max=%.2f",
                    UpscaleConfig.upscaler,
                    UpscaleConfig.quality,
                    UpscaleConfig.renderScale,
                    UpscaleConfig.dlssPreset,
                    UpscaleConfig.dynamicResolution,
                    UpscaleConfig.dynTargetFps,
                    UpscaleConfig.dynMinScale,
                    UpscaleConfig.dynMaxScale));
        }
    }

    private static final Storage STORE = new Storage();
    /** Lowest scale entered in this Apply (percent), -1 = none; clamped to Highest in Storage.save. */
    static int pendingMinPct = -1;
    static final List<OptionImpl<?, ?>> REFRESH_AFTER_SAVE = new java.util.ArrayList<>();

    // ---------------------------------------------------------------- entry point

    /** Builds the page; null if NH Upscale's config is not loaded yet. Never throws. */
    public static OptionPage build() {
        if (UpscaleConfig.config() == null) return null;
        try {
            List<OptionGroup> groups = new ArrayList<>();
            Up up = upscaling(groups);
            dynamicResolution(groups, up);
            frameGeneration(groups, up);
            shadows(groups);
            vrs(groups);
            perfTweaks(groups);
            diagnostics(groups);
            featureToggles(groups);
            return new OptionPage(PAGE_NAME, ImmutableList.copyOf(groups));
        } catch (Throwable t) {
            NHUpscale.LOG.error("Performance+ page could not be built; use Mod Options -> NH Upscale instead", t);
            return null;
        }
    }

    static ActionOption header(String title, String tooltip, Supplier<String> status) {
        return ActionOption.label(H + title, tooltip, safe(status));
    }

    static ActionOption info(String name, String tooltip, Supplier<String> status) {
        return ActionOption.label(name, tooltip, safe(status));
    }

    static Supplier<String> safe(Supplier<String> s) {
        return () -> {
            try {
                String v = s.get();
                return v == null ? "" : v;
            } catch (Throwable t) {
                return "?";
            }
        };
    }

    static <T> void when(OptionImpl<?, T> o, BooleanSupplier b) {
        o.iris$dynamicallyEnable(() -> {
            try {
                return b.getAsBoolean();
            } catch (Throwable t) {
                return false;
            }
        });
    }

    private static Minecraft mc() {
        return Minecraft.getMinecraft();
    }

    static boolean shaderPackInUse() {
        try {
            return net.irisshaders.iris.api.v0.IrisApi.getInstance()
                .isShaderPackInUse();
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------------- Upscaling

    /** Options other groups grey out against (their pending, not yet applied, values). */
    static final class Up {

        OptionImpl<Configuration, UpscaleConfig.Upscaler> upscaler;

        boolean dlss() {
            return upscaler.getValue() == UpscaleConfig.Upscaler.DLSS;
        }
    }

    private static Up upscaling(List<OptionGroup> groups) {
        Up up = new Up();
        up.upscaler = OptionImpl.createBuilder(UpscaleConfig.Upscaler.class, STORE)
            .setName("Upscaler")
            .setTooltip(
                "Which method rebuilds the full-size picture from the smaller one the world is drawn at.\n"
                    + "DLSS: NVIDIA RTX only, best image; with Quality = Native it is DLAA (anti-aliasing, no speed-up).\n"
                    + "On AMD / Intel / GTX cards (Windows and Linux) this choice runs AMD FSR 4 or FSR 3.1 instead (shown as FSR).\n"
                    + "FSR 1: any GPU, sharp but can shimmer on fine detail.\n"
                    + "Bilinear: plain stretch, for comparison only.\n"
                    + "Applies on the next frame. Same setting as Mod Options -> NH Upscale.")
            .setControl(
                o -> new CyclingControl<>(
                    o,
                    UpscaleConfig.Upscaler.class,
                    new String[] { "FSR 1", "Bilinear",
                        dev.whalestorm.nhupscale.bridge.Backends.chosenFsr() ? "FSR (AMD)" : "DLSS" }))
            .setBinding((c, v) -> prop(UpscaleConfig.CAT_MAIN, "upscaler").set(v.name()), c -> UpscaleConfig.upscaler)
            .build();

        OptionImpl<Configuration, Quality> quality = OptionImpl.createBuilder(Quality.class, STORE)
            .setName("Quality")
            .setTooltip(
                "How large the world is drawn before upscaling (percent of the screen size per side).\n"
                    + "Lower = more FPS, softer image. Native = full size (with DLSS this is DLAA).\n"
                    + "Ultra Quality 77, Quality 67, Balanced 59, Performance 50, Ultra Performance 33 %. Custom uses the slider below.\n"
                    + "DLSS has no Ultra Quality mode of its own: Ultra Quality and Custom sizes run on the DLSS tier whose size range contains them.\n"
                    + "Known issue: with a shader pack, Ultra Quality is no faster than Native (measured, Complementary on an RTX 3070: "
                    + "FSR 1 5.45 ms GPU at 77% vs 4.97 ms at Native; DLSS 77% = DLAA). Drawing below full size costs more per "
                    + "pixel than drawing at full size; below about 70% it is a gain. Use Quality or lower for more FPS.\n"
                    + "Ignored while Dynamic Resolution is running (it picks the size itself).")
            .setControl(o -> new CyclingControl<>(o, Quality.class, QUALITY_LABELS))
            .setBinding(
                (c, v) -> prop(UpscaleConfig.CAT_MAIN, "quality").set(v.name()),
                c -> quality(UpscaleConfig.quality))
            .build();

        OptionImpl<Configuration, Integer> custom = OptionImpl.createBuilder(int.class, STORE)
            .setName("Custom scale")
            .setTooltip(
                "Render size for Quality = Custom, in percent. Above 100 supersamples: sharper, but much slower and uses more video memory.")
            .setControl(o -> new SliderControl(o, 33, 200, 1, v -> v + "%"))
            .setBinding((c, v) -> prop(UpscaleConfig.CAT_MAIN, "customScale").set(v), c -> UpscaleConfig.customScale)
            .build();
        when(custom, () -> quality.getValue() == Quality.Custom);

        OptionImpl<Configuration, Integer> sharp = OptionImpl.createBuilder(int.class, STORE)
            .setName("FSR sharpness")
            .setTooltip(
                "FSR 1 sharpening. 0 = softest, 100 = sharpest (more shimmer). Only used by FSR 1; DLSS has its own.")
            .setControl(o -> new SliderControl(o, 0, 100, 5, v -> v + "%"))
            .setBinding((c, v) -> prop(UpscaleConfig.CAT_MAIN, "sharpness").set(v), c -> UpscaleConfig.sharpness)
            .build();
        when(sharp, () -> up.upscaler.getValue() == UpscaleConfig.Upscaler.FSR1);

        OptionImpl<Configuration, Preset> preset = OptionImpl.createBuilder(Preset.class, STORE)
            .setName("DLSS model")
            .setTooltip(
                "Which DLSS AI model (\"preset\") to use. DLSS only.\n"
                    + "K: NVIDIA's recommended model, best overall.\n"
                    + "J: a little less ghosting behind moving things, a little more flicker.\n"
                    + "Driver: let the NVIDIA driver choose. On RTX 30 cards it may pick the heavy M/L models.\n"
                    + "M / L: newer DLSS 4.5 models, sharper at Performance / Ultra Performance, but much slower on RTX 30. "
                    + "Measured on an RTX 3070 at 3440x1440 (Complementary): M / L cost +10.5 / +14.0 ms per frame at DLAA, "
                    + "+4.3 / +5.8 ms at Quality, +2.9 / +3.9 ms at Performance, and more video memory. Need DLSS 310.5 or newer.\n"
                    + "Changing it rebuilds DLSS once (a short hitch).")
            .setControl(o -> new CyclingControl<>(o, Preset.class, PRESET_LABELS))
            .setBinding(
                (c, v) -> prop(UpscaleConfig.CAT_DLSS, "dlssPreset").set(v.name()),
                c -> preset(UpscaleConfig.dlssPreset))
            .build();
        when(preset, up::dlss);

        groups.add(
            OptionGroup.createBuilder()
                .add(
                    header(
                        "Upscaling",
                        "Draws the world smaller and rebuilds a full-size picture: the main FPS lever with shaders.\n"
                            + "Status shows what is running right now (render size -> screen size).",
                        PerfPlusPage::upscalingStatus))
                .add(up.upscaler)
                .add(quality)
                .add(custom)
                .add(sharp)
                .add(preset)
                .build());
        return up;
    }

    static Configuration cfg() {
        return UpscaleConfig.config();
    }

    static net.minecraftforge.common.config.Property prop(String cat, String key) {
        return cfg().getCategory(cat)
            .get(key);
    }

    static Quality quality(String q) {
        for (Quality v : Quality.values()) if (v.name()
            .equalsIgnoreCase(q)) return v;
        return Quality.Native;
    }

    static Preset preset(int p) {
        switch (p) {
            case 10:
                return Preset.J;
            case 0:
                return Preset.Default;
            case 12:
                return Preset.L;
            case 13:
                return Preset.M;
            default:
                return Preset.K;
        }
    }

    static String size(int w, int h) {
        return w + "x" + h;
    }

    static String upscalingStatus() {
        Minecraft mc = mc();
        String screen = size(mc.displayWidth, mc.displayHeight);
        if (RenderScale.disabled()) return "Off after an error (native)";
        if (UpscaleConfig.upscaler == UpscaleConfig.Upscaler.DLSS) {
            // The "DLSS" setting runs whichever temporal backend is chosen (DLSS on RTX, AMD FSR otherwise / forced).
            String name = backendName();
            String problem = VulkanBridge.failed() ? VulkanBridge.shortReason
                : "FSR".equals(name) ? dev.whalestorm.nhupscale.bridge.FsrBackend.shortProblem
                    : VulkanBridge.dlssProblem();
            if (!Dlss.active()) {
                String fallback = UpscaleConfig.renderScale < 100 ? ", FSR 1 used" : "";
                return problem != null ? name + " off: " + shorten(problem, 34) + fallback
                    : name + " off (error, see log)" + fallback;
            }
            // "FSR 3.1.4" / "FSR 4.1.2": which FSR actually runs (Linux may have fallen back from FSR 4 to 3.1).
            if ("FSR".equals(name)) name = dev.whalestorm.nhupscale.bridge.FsrBackend.shortName();
            int w = RenderScale.lastCurW > 0 ? RenderScale.lastCurW : RenderScale.lastScaledW;
            int h = RenderScale.lastCurH > 0 ? RenderScale.lastCurH : RenderScale.lastScaledH;
            if (UpscaleConfig.renderScale >= 100 && !DynamicRes.enabled())
                return ("DLSS".equals(name) ? "DLAA" : name + " native AA") + " active at " + screen;
            if (w <= 0) return name + " on (no frame drawn yet)";
            return name + " active: " + size(w, h) + " -> " + screen;
        }
        if (UpscaleConfig.renderScale == 100) return "Off (native " + screen + ")";
        int w = RenderScale.lastScaledW, h = RenderScale.lastScaledH;
        String name = UpscaleConfig.upscaler == UpscaleConfig.Upscaler.FSR1 ? "FSR 1" : "Bilinear";
        if (w <= 0) return name + " " + UpscaleConfig.renderScale + "%";
        return name + ": " + size(w, h) + " -> " + screen;
    }

    /** "DLSS" or "FSR" (the backend the DLSS setting runs; FSR when forced or on a non-RTX GPU). */
    static String backendName() {
        try {
            return dev.whalestorm.nhupscale.bridge.Backends.isFsr() ? "FSR" : "DLSS";
        } catch (Throwable t) {
            return "DLSS";
        }
    }

    /**
     * A folded module switched off in nhupscale.cfg (modules category, applies on restart): its mixins were not
     * applied, so its settings change nothing. False when this build has no such module (soft lookups then decide).
     */
    static boolean moduleOff(String field) {
        try {
            return !Class.forName("dev.whalestorm.nhupscale.fold.FoldModules")
                .getField(field)
                .getBoolean(null);
        } catch (Throwable t) {
            return false;
        }
    }

    static String moduleOffText(String key) {
        return "Off in nhupscale.cfg (modules." + key + "=false, restart)";
    }

    static String shorten(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n - 3) + "...";
    }

    // ---------------------------------------------------------------- Dynamic resolution

    private static void dynamicResolution(List<OptionGroup> groups, Up up) {
        OptionImpl<Configuration, Boolean> on = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("Dynamic resolution")
            .setTooltip(
                "Changes the DLSS render size every few frames to hold the target FPS: sharper when the scene is light, "
                    + "smaller when it is heavy.\nNeeds DLSS (greyed out otherwise) and a shader pack (without one the fixed Quality is used; the status says so).\n"
                    + "Applies on the next frame.")
            .setControl(TickBoxControl::new)
            .setBinding(
                (c, v) -> prop(UpscaleConfig.CAT_DLSS, "dynamicResolution").set(v),
                c -> UpscaleConfig.dynamicResolution)
            .build();
        when(on, up::dlss);

        OptionImpl<Configuration, Integer> target = OptionImpl.createBuilder(int.class, STORE)
            .setName("Target FPS")
            .setTooltip(
                "Frame rate dynamic resolution aims for. Set it a little below what you usually get, or to your monitor's refresh rate.")
            .setControl(o -> new SliderControl(o, 20, 360, 1, v -> v + " FPS"))
            .setBinding((c, v) -> prop(UpscaleConfig.CAT_DLSS, "dynTargetFps").set(v), c -> UpscaleConfig.dynTargetFps)
            .build();
        // Lowest never above Highest (QA2 UI-Lowestscale-100: 100% was accepted, silently clamped to Highest, and the
        // row kept
        // showing 100%). Same 33-99 range; the binding stores min(lowest, highest being applied).
        final int[] maxPending = { Math.round(UpscaleConfig.dynMaxScale * 100f) };
        OptionImpl<Configuration, Integer> min = OptionImpl.createBuilder(int.class, STORE)
            .setName("Lowest scale")
            .setTooltip(
                "Smallest render size it may drop to (percent per side). Lower holds FPS better but looks softer in heavy scenes. "
                    + "Never above Highest scale.")
            .setControl(o -> new SliderControl(o, 33, 99, 1, v -> v + "%"))
            .setBinding((c, v) -> {
                pendingMinPct = v;
                prop(UpscaleConfig.CAT_DLSS, "dynMinScale").set(Math.min(v, maxPending[0]) / 100.0);
            },
                // read the stored properties (UpscaleConfig fields only update on the next sync): the row shows what
                // was
                // applied, clamped to Highest
                c -> (int) Math.round(
                    100 * Math.min(
                        prop(UpscaleConfig.CAT_DLSS, "dynMinScale").getDouble(),
                        prop(UpscaleConfig.CAT_DLSS, "dynMaxScale").getDouble())))
            .build();
        OptionImpl<Configuration, Integer> max = OptionImpl.createBuilder(int.class, STORE)
            .setName("Highest scale")
            .setTooltip(
                "Largest render size (percent per side). It also picks the DLSS quality tier (the one whose size range "
                    + "contains it) and the memory DLSS reserves, so raising it costs video memory even when the scale is lower. "
                    + "Each tier has a smallest size: if Lowest scale is below it, it is raised (the status shows the floor). "
                    + "Changing it rebuilds DLSS once.")
            .setControl(o -> new SliderControl(o, 33, 99, 1, v -> v + "%"))
            .setBinding((c, v) -> {
                maxPending[0] = v;
                prop(UpscaleConfig.CAT_DLSS, "dynMaxScale").set(v / 100.0);
            }, c -> Math.round(UpscaleConfig.dynMaxScale * 100f))
            .build();
        final Knob pinK = Knob.nh("pinTargets");
        final boolean pinModuleOff = moduleOff("dynresPinning");
        OptionImpl<Configuration, Boolean> pin = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("Keep buffer size")
            .setTooltip(
                "EXPERIMENTAL (\"pinning\"). The shader pack's buffers stay at the Highest-scale size and only the drawn "
                    + "area moves, so a scale step costs no buffer re-creation (a stutter of tens of ms each, otherwise).\n"
                    + "Measured on an RTX 3070: 0 re-creations over 60 s of scale steps with Complementary and Solas "
                    + "(image matches the fixed scale); about 4% more GPU time at the same size (Complementary 6.89 vs 6.62 ms).\n"
                    + "Not used with Eclipse: its image comes out washed out when pinned (known issue); there the buffers "
                    + "follow the scale as without this option.\n"
                    + "Applies at the next shader reload or pack change."
                    + (pinModuleOff ? "\n\nUnavailable: " + moduleOffText("dynresPinning") + "." : ""))
            .setControl(TickBoxControl::new)
            .setBinding((c, v) -> pinK.set(v), c -> pinK.getBool(false))
            .setEnabled(!pinModuleOff && pinK.present())
            .build();
        REFRESH_AFTER_SAVE.clear(); // the page is rebuilt each time it opens
        REFRESH_AFTER_SAVE.add(min);
        BooleanSupplier live = () -> up.dlss() && on.getValue();
        when(target, live);
        when(min, live);
        when(max, live);
        when(pin, () -> live.getAsBoolean() && !pinModuleOff && pinK.present());

        groups.add(
            OptionGroup.createBuilder()
                .add(
                    header(
                        "Dynamic Resolution",
                        "Live: the current scale and render size, or why it is not running.",
                        PerfPlusPage::dynResStatus))
                .add(on)
                .add(target)
                .add(min)
                .add(max)
                .add(pin)
                .build());
    }

    static String dynResStatus() {
        if (!UpscaleConfig.dynamicResolution) return "Off";
        if (UpscaleConfig.upscaler != UpscaleConfig.Upscaler.DLSS) return "Waiting: needs DLSS";
        if (!Dlss.active()) return "Waiting: DLSS is off";
        if (!shaderPackInUse()) return "Waiting: needs a shader pack";
        if (!DynamicRes.enabled() || DynamicRes.scale() < 0) return "On (starts with the world)";
        int q = dev.whalestorm.nhupscale.bridge.DlssBackend.INSTANCE.plannedQuality();
        boolean dlssTier = q >= 0 && !dev.whalestorm.nhupscale.bridge.Backends.isFsr();
        return String.format(
            Locale.ROOT,
            "Scale %.2f (%s)%s",
            DynamicRes.scale(),
            size(RenderScale.lastCurW, RenderScale.lastCurH),
            dlssTier ? String.format(
                Locale.ROOT,
                ", %s, floor %.2f",
                dev.whalestorm.nhupscale.bridge.DlssBackend.qualityName(q),
                DynamicRes.minScale()) : "");
    }

    // ---------------------------------------------------------------- Frame generation (framegen builds only)

    static Field fgField(String name) {
        try {
            return Class.forName("dev.whalestorm.nhupscale.bridge.FrameGen")
                .getField(name);
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean frameGenPresent() {
        try {
            UpscaleConfig.class.getField("frameGeneration");
            return Knob.findProp("frameGeneration") != null && fgField("status") != null;
        } catch (Throwable t) {
            return false;
        }
    }

    static void frameGenSettingsChanged() {
        try {
            Method m = Class.forName("dev.whalestorm.nhupscale.bridge.FrameGen")
                .getMethod("settingsChanged");
            m.invoke(null);
        } catch (Throwable ignored) {
            // not a framegen build
        }
    }

    static boolean windows() {
        return System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT)
            .contains("win");
    }

    private static void frameGeneration(List<OptionGroup> groups, Up up) {
        final boolean present = frameGenPresent();
        final Knob fg = Knob.nh("frameGeneration");
        String tip = "AMD FSR 3.1 frame generation: shows a generated picture between every two real frames "
            + "(up to about 2x the frames on screen). Adds a little input delay; fast motion can show smearing at edges.\n"
            + "Needs DLSS, Windows, and the NH Upscale frame-generation build. Only generates while the real FPS is below half "
            + "your refresh rate (above that it would add delay for nothing).";
        if (!present) tip += "\n\nUnavailable: this NH Upscale build has no frame generation.";
        final String issue = frameGenKnownIssue();
        if (present && issue != null) tip += "\n\nKnown issue (greyed out): " + issue;
        OptionImpl<Configuration, Boolean> on = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("Frame generation")
            .setTooltip(tip)
            .setControl(TickBoxControl::new)
            .setBinding((c, v) -> { if (present) fg.set(v); }, c -> present && fg.getBool(false))
            .build();
        when(on, () -> present && issue == null && up.dlss() && windows());

        groups.add(
            OptionGroup.createBuilder()
                .add(
                    header(
                        "Frame Generation",
                        "Live: whether generated frames are being shown, and the real vs on-screen frame rate.",
                        () -> frameGenStatus(present)))
                .add(on)
                .build());
    }

    /** FrameGen.KNOWN_ISSUE: why frame generation is greyed out in this build (null = usable). */
    static String frameGenKnownIssue() {
        try {
            Object v = fgField("KNOWN_ISSUE").get(null);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            return null;
        }
    }

    static String frameGenStatus(boolean present) {
        if (!present) return GREY + "Unavailable (needs framegen build)";
        if (frameGenKnownIssue() != null && !Knob.nh("frameGeneration")
            .getBool(false)) return GREY + "Off: known issue (see tooltip)";
        if (!windows()) return "Unavailable: Windows only";
        if (!Knob.nh("frameGeneration")
            .getBool(false)) return "Off";
        if (UpscaleConfig.upscaler != UpscaleConfig.Upscaler.DLSS) return "Waiting: needs DLSS";
        try {
            // FrameGen.status is the native presenter's long technical line (for the log); say it in short words.
            String st = String.valueOf(fgField("status").get(null));
            if (st.startsWith("FAILED")) return "Off after an error (see log)";
            double real = fgField("realFps").getDouble(null), shown = fgField("displayedFps").getDouble(null);
            boolean generating = true;
            try {
                generating = (Boolean) Class.forName("dev.whalestorm.nhupscale.bridge.FrameGen")
                    .getMethod("gateIsOn")
                    .invoke(null);
            } catch (Throwable ignored) {}
            if (shown <= 0) return "On (starting)";
            // realFps/displayedFps are the presenter's last 5 s window and freeze while OpenGL presents (gate closed):
            // the idle status shows the gate's live measurement instead (QA2 UI-Framegeneration-status: "40 FPS" at
            // 130).
            if (!generating) return String
                .format(Locale.ROOT, "Idle, FPS high enough: %.0f FPS", fgField("gateBaseFps").getDouble(null));
            return String.format(Locale.ROOT, "Generating: %.0f -> %.0f FPS", real, shown);
        } catch (Throwable t) {
            return "On";
        }
    }

    // ---------------------------------------------------------------- Shadows

    private static void shadows(List<OptionGroup> groups) {
        final Knob k = Knob.of(
            "shadowUpdateInterval",
            new String[] { "shadowUpdateInterval" },
            ANGELICA,
            "shadowUpdateInterval",
            Knob.SAVE_ANGELICA);
        String tip = "How often the shader pack's shadow map is redrawn. Every frame = default, no change.\n"
            + "Every 2nd-8th frame saves GPU time (the shadow pass is one of a shader pack's most expensive parts), but "
            + "shadows of moving things (mobs, players, the sun's angle) update less often and may look a little jumpy.\n"
            + "Only does something with a shader pack. Applies on the next frame.";
        final boolean off = moduleOff("shadowThrottle");
        if (!k.present()) tip += "\n\nUnavailable: needs the shadow-throttle build (NH Upscale or Angelica fork).";
        else if (off) tip += "\n\nUnavailable: " + moduleOffText("shadowThrottle") + ".";
        OptionImpl<Configuration, Integer> interval = OptionImpl.createBuilder(int.class, STORE)
            .setName("Shadow updates")
            .setTooltip(tip)
            .setControl(o -> new SliderControl(o, 1, 8, 1, v -> v == 1 ? "Every frame" : "Every " + v + nth(v)))
            .setBinding((c, v) -> k.set(v), c -> Math.max(1, Math.min(8, k.getInt(1))))
            .setEnabled(k.present() && !off)
            .build();
        groups.add(
            OptionGroup.createBuilder()
                .add(header("Shadows", "Shader-pack shadow map refresh rate.", () -> {
                    if (!k.present()) return GREY + "Unavailable in this build";
                    if (off) return GREY + moduleOffText("shadowThrottle");
                    if (!shaderPackInUse()) return "No effect: no shader pack";
                    int n = Math.max(1, Math.min(8, k.getInt(1)));
                    return n == 1 ? "Redrawn every frame" : "Redrawn every " + n + nth(n) + " frame";
                }))
                .add(interval)
                .build());
    }

    static String nth(int n) {
        return n == 2 ? "nd" : n == 3 ? "rd" : "th";
    }

    // ---------------------------------------------------------------- Performance tweaks (perf2)

    private static void perfTweaks(List<OptionGroup> groups) {
        final String cat = dev.whalestorm.nhupscale.perf.PerfTweaks.CAT;
        final boolean tesrOff = moduleOff("tesrThrottle"), dhOff = moduleOff("dhPrefill");
        String tesrTip = "Skips block entities (tanks, pipes, ...) whose special renderer drew nothing last time, and checks "
            + "them again every few frames. At bases with many tank walls this saves CPU time every frame.\n"
            + "Risk: a block entity that starts drawing (a tank filled or formed) can show up a few frames late. "
            + "Block entities near you are never skipped. Off = exactly as before. Applies immediately.";
        if (tesrOff) tesrTip += "\n\nUnavailable: " + moduleOffText("tesrThrottle") + ".";
        OptionImpl<Configuration, Boolean> tesr = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("Skip empty block entities")
            .setTooltip(tesrTip)
            .setControl(TickBoxControl::new)
            .setBinding(
                (c, v) -> prop(cat, "tesrThrottle").set(v),
                c -> dev.whalestorm.nhupscale.perf.PerfTweaks.tesrThrottle)
            .setEnabled(!tesrOff)
            .build();
        OptionImpl<Configuration, Integer> tesrDist = OptionImpl.createBuilder(int.class, STORE)
            .setName("Never skip within")
            .setTooltip("Block entities closer than this are always drawn every frame.")
            .setControl(o -> new SliderControl(o, 0, 64, 4, v -> v == 0 ? "0 (skip all)" : v + " blocks"))
            .setBinding(
                (c, v) -> prop(cat, "tesrThrottleDistance").set(v),
                c -> Math.max(0, Math.min(64, dev.whalestorm.nhupscale.perf.PerfTweaks.tesrThrottleDistance)))
            .setEnabled(!tesrOff)
            .build();
        OptionImpl<Configuration, Integer> tesrIv = OptionImpl.createBuilder(int.class, STORE)
            .setName("Re-check skipped every")
            .setTooltip(
                "How many frames a skipped block entity waits before it is drawn again to see if it still draws "
                    + "nothing. Lower = changes show up sooner, less saved.")
            .setControl(o -> new SliderControl(o, 5, 60, 5, v -> v + " frames"))
            .setBinding(
                (c, v) -> prop(cat, "tesrThrottleInterval").set(v),
                c -> Math.max(5, Math.min(60, dev.whalestorm.nhupscale.perf.PerfTweaks.tesrThrottleInterval)))
            .setEnabled(!tesrOff)
            .build();
        String dhTip = "Distant Horizons with a shader pack: the far (LOD) terrain is drawn after the normal terrain, and "
            + "LOD pixels hidden behind normal terrain are skipped instead of being shaded and then covered.\n"
            + "Picture: the same, except LOD terrain can no longer poke through nearby terrain. Never lowers Distant "
            + "Horizons' quality or distance. Applies immediately.";
        if (dhOff) dhTip += "\n\nUnavailable: " + moduleOffText("dhPrefill") + ".";
        OptionImpl<Configuration, Boolean> dh = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("Skip hidden LOD pixels")
            .setTooltip(dhTip)
            .setControl(TickBoxControl::new)
            .setBinding(
                (c, v) -> prop(cat, "dhDepthPrefill").set(v),
                c -> dev.whalestorm.nhupscale.perf.PerfTweaks.dhDepthPrefill)
            .setEnabled(!dhOff)
            .build();
        final boolean flushOff = moduleOff("earlyFlush");
        String flushTip = "Hands the terrain's drawing work to the graphics card right after the terrain is drawn, instead of "
            + "letting the driver hold it while the game prepares entities and block entities (the card sat idle "
            + "meanwhile). Same picture. Measured +8-16% FPS at the user's base. Applies immediately.";
        if (flushOff) flushTip += "\n\nUnavailable: " + moduleOffText("earlyFlush") + ".";
        OptionImpl<Configuration, Boolean> flush = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("Send terrain to GPU early")
            .setTooltip(flushTip)
            .setControl(TickBoxControl::new)
            .setBinding(
                (c, v) -> prop(cat, "flushAfterTerrain").set(v),
                c -> dev.whalestorm.nhupscale.perf.PerfTweaks.flushAfterTerrain)
            .setEnabled(!flushOff)
            .build();
        groups.add(
            OptionGroup.createBuilder()
                .add(header("Performance tweaks", "Optional savings. Off = exactly as before.", () -> {
                    boolean t = dev.whalestorm.nhupscale.perf.PerfTweaks.tesrThrottle,
                        d = dev.whalestorm.nhupscale.perf.PerfTweaks.dhDepthPrefill;
                    boolean f = dev.whalestorm.nhupscale.perf.PerfTweaks.flushAfterTerrain;
                    java.util.List<String> on = new java.util.ArrayList<>();
                    if (f) on.add("early terrain send");
                    if (t) on.add("block entities skipped");
                    if (d) on.add("hidden LOD skipped");
                    return on.isEmpty() ? "All off" : String.join(", ", on);
                }))
                .add(flush)
                .add(tesr)
                .add(tesrDist)
                .add(tesrIv)
                .add(dh)
                .build());
    }

    // ---------------------------------------------------------------- VRS

    private static Boolean vrsSupported;

    /** GL_NV_shading_rate_image + GL 4.3 (asked once, on the render thread: the screen is built there). */
    static boolean vrsSupported() {
        if (vrsSupported == null) {
            boolean s = false;
            try {
                // The folded VRS module's own check (glGetStringi): GL.getCapabilities() is rewritten by Angelica's
                // redirector outside its lwjgl3 package and reads the extension as missing on an RTX 3070.
                vrsSupported = (Boolean) Class.forName("dev.whalestorm.nhupscale.lwjgl3.VrsNative")
                    .getMethod("isSupported")
                    .invoke(null);
                return vrsSupported;
            } catch (Throwable ignored) {
                // no VRS module in this build: the fork's way below
            }
            try {
                Class<?> c = Class.forName("org.lwjgl.opengl.GL");
                Object caps = c.getMethod("getCapabilities")
                    .invoke(null);
                s = caps.getClass()
                    .getField("GL_NV_shading_rate_image")
                    .getBoolean(caps)
                    && caps.getClass()
                        .getField("OpenGL43")
                        .getBoolean(caps);
            } catch (Throwable t) {
                s = false; // LWJGL 2 or no capabilities: no VRS
            }
            vrsSupported = s;
        }
        return vrsSupported;
    }

    private static void vrs(List<OptionGroup> groups) {
        final Knob en = Knob
            .of("enableVRS", new String[] { "enableVRS", "vrs" }, ANGELICA, "enableVRS", Knob.SAVE_ANGELICA);
        final Knob rate = Knob
            .of("vrsMaxRate", new String[] { "vrsMaxRate" }, ANGELICA, "vrsMaxRate", Knob.SAVE_ANGELICA);
        final Knob scaled = Knob
            .of("vrsScaledPasses", new String[] { "vrsScaledPasses" }, ANGELICA, "vrsScaledPasses", Knob.SAVE_ANGELICA);
        final Knob edge = Knob.of(
            "vrsColorEdgeThreshold",
            new String[] { "vrsColorEdgeThreshold" },
            ANGELICA,
            "vrsColorEdgeThreshold",
            Knob.SAVE_ANGELICA);
        Knob passesK = Knob
            .of("vrsPrograms", new String[] { "vrsPrograms", "vrsPasses" }, ANGELICA, "vrsPrograms", null);
        if (!passesK.present()) passesK = Knob.of("vrsPasses", new String[0], ANGELICA, "vrsPasses", null);
        final Knob passes = passesK;
        final boolean hw = vrsSupported();
        final boolean off = moduleOff("vrs");
        final boolean usable = hw && en.present() && !off;
        final String why = !en.present() ? "Unavailable: needs the VRS build (NH Upscale or Angelica fork)."
            : off ? "Unavailable: " + moduleOffText("vrs") + "."
                : !hw ? "Unavailable: needs an NVIDIA RTX 20-series or newer GPU (GL_NV_shading_rate_image)." : "";

        OptionImpl<Configuration, Boolean> on = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("Variable rate shading")
            .setTooltip(
                "EXPERIMENTAL. Shades smooth areas of selected shader-pack post-processing passes (blur, bloom, fog) once per "
                    + "2x2 or 4x4 pixel block instead of per pixel, to save GPU time. Edges, the hand and the HUD always stay full detail.\n"
                    + "May show blocky shading in those passes. Only does something with a shader pack and a pass list (below).\n"
                    + "Applies on the next frame."
                    + (why.isEmpty() ? "" : "\n\n" + why))
            .setControl(TickBoxControl::new)
            .setBinding((c, v) -> en.set(v), c -> en.getBool(false))
            .setEnabled(usable)
            .build();
        OptionImpl<Configuration, Rate> r = OptionImpl.createBuilder(Rate.class, STORE)
            .setName("Coarsest block")
            .setTooltip("Largest block VRS may shade as one. 4x4 saves more but blockiness is easier to see.")
            .setControl(o -> new CyclingControl<>(o, Rate.class, new String[] { "2x2", "4x4" }))
            .setBinding(
                (c, v) -> rate.set(v == Rate.R4 ? "4x4" : "2x2"),
                c -> "4x4".equals(rate.getString("2x2")) ? Rate.R4 : Rate.R2)
            .build();
        OptionImpl<Configuration, Boolean> sc = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("Also downscaled passes")
            .setTooltip(
                "Also apply VRS to any deferred/composite pass the shader pack already draws below full resolution. "
                    + "Those passes are blurry by design, so this is usually invisible.")
            .setControl(TickBoxControl::new)
            .setBinding((c, v) -> scaled.set(v), c -> scaled.getBool(false))
            .build();
        OptionImpl<Configuration, Integer> ed = OptionImpl.createBuilder(int.class, STORE)
            .setName("Edge sensitivity")
            .setTooltip(
                "How much colour error coarse shading may make in a block before it stays at full detail (each pixel "
                    + "against the pixel that would shade its block). Lower = stricter (fewer blocks coarsened, fewer "
                    + "artifacts). Default 0.004. Measured on Complementary: 0.004 coarsens 0.3% of tiles, 0.02 about 10%, "
                    + "0.08 about 25%, none of them gained FPS.")
            .setControl(o -> new SliderControl(o, 0, 40, 1, v -> String.format(Locale.ROOT, "%.3f", v / 1000.0)))
            .setBinding(
                (c, v) -> edge.set(v / 1000.0),
                c -> (int) Math.max(0, Math.min(40, Math.round(edge.getDouble(0.004) * 1000.0))))
            .build();
        OptionImpl<Configuration, PassPreset> pl = OptionImpl.createBuilder(PassPreset.class, STORE)
            .setName("Pass list")
            .setTooltip(
                "Which shader-pack passes VRS may coarsen. Pick the list for your pack; Custom keeps what is in "
                    + passes.where()
                    + " (vrsPrograms).\nComplementary: composite1, composite2, deferred1. Eclipse: composite3, 7, 8, 9, 10. "
                    + "Solas: composite1, composite13.\nMeasured on an RTX 3070 (3440x1440, DLSS Quality): Complementary and "
                    + "Solas gain nothing (at most 0.7% of tiles can be coarsened at the default sensitivity); a pass that "
                    + "coarsens under 1% of its tiles is skipped, so it costs nothing either.")
            .setControl(
                o -> new CyclingControl<>(
                    o,
                    PassPreset.class,
                    new String[] { "Custom", "None", "Complementary", "Eclipse", "Solas" }))
            .setBinding(
                (c, v) -> {
                    if (v != PassPreset.CUSTOM) passes.set(v.list.isEmpty() ? new String[0] : v.list.split(","));
                },
                c -> PassPreset.of(passes.getList()))
            .build();
        BooleanSupplier sub = () -> usable && on.getValue();
        when(pl, () -> sub.getAsBoolean() && passes.present());
        when(r, () -> sub.getAsBoolean() && rate.present());
        when(sc, () -> sub.getAsBoolean() && scaled.present());
        when(ed, () -> sub.getAsBoolean() && edge.present());

        groups.add(
            OptionGroup.createBuilder()
                .add(
                    header(
                        "Variable Rate Shading",
                        "Experimental. Live: on/off and how many passes it touches.",
                        () -> {
                            if (!en.present()) return GREY + "Unavailable in this build";
                            if (off) return GREY + moduleOffText("vrs");
                            if (!hw) return GREY + "Unavailable: needs RTX 20+";
                            if (!en.getBool(false)) return "Off";
                            int n = count(passes.getList());
                            if (n == 0 && !scaled.getBool(false)) return "On, but no passes listed";
                            if (!shaderPackInUse()) return "No effect: no shader pack";
                            String what = n == 0 ? "downscaled passes only"
                                : n + " pass" + (n == 1 ? "" : "es") + (scaled.getBool(false) ? " + downscaled" : "");
                            return "On: " + what + ", up to " + rate.getString("2x2");
                        }))
                .add(on)
                .add(pl)
                .add(r)
                .add(sc)
                .add(ed)
                .add(
                    info(
                        "Passes",
                        "Shader-pack passes VRS may coarsen, by program name (e.g. composite1, deferred3). Pack-specific: "
                            + "list only blur/bloom/fog passes. Edit vrsPrograms in "
                            + passes.where()
                            + " (config folder). Empty = VRS changes nothing.",
                        () -> passList(passes)))
                .build());
    }

    static int count(String[] a) {
        int n = 0;
        for (String s : a) if (s != null && !s.trim()
            .isEmpty()) n++;
        return n;
    }

    static String passList(Knob passes) {
        if (!passes.present()) return GREY + "n/a";
        StringBuilder sb = new StringBuilder();
        for (String s : passes.getList()) {
            if (s == null || s.trim()
                .isEmpty()) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(s.trim());
        }
        return sb.length() == 0 ? "none (edit in config)" : shorten(sb.toString(), 34);
    }

    // ---------------------------------------------------------------- Diagnostics (frameprobe + overlay)

    static boolean readBool(Field f) {
        try {
            return f.getBoolean(null);
        } catch (Throwable t) {
            return false;
        }
    }

    static Class<?> probeClass() {
        for (String n : PROBE) {
            try {
                return Class.forName(n, false, PerfPlusPage.class.getClassLoader());
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static void diagnostics(List<OptionGroup> groups) {
        final Class<?> probe = probeClass();
        // A live probe class (folded module or standalone frameprobe) is switched through its setEnabled +
        // frameprobe.cfg. nhupscale.cfg's modules.frameProbe is the restart-only switch that decides whether the
        // probe's hooks exist at all; it is never this toggle.
        final boolean probeOff = moduleOff("frameProbe");
        final Knob nhProbe = probe != null ? Knob.of("frameprobe", new String[0], null, null, null)
            : Knob.of("frameprobe", new String[] { "enableFrameProbe", "frameprobeEnable" }, null, null, null);
        Method setEn = null;
        Field enField = null;
        if (probe != null) {
            try {
                setEn = probe.getMethod("setEnabled", boolean.class);
            } catch (Throwable ignored) {}
            try {
                enField = probe.getField("ENABLED");
            } catch (Throwable ignored) {}
        }
        final Method setEnabled = setEn;
        final Field enabledField = enField;
        final boolean present = (nhProbe.present() || enabledField != null) && !probeOff;
        final boolean live = setEnabled != null;

        String tip = "Frame profiler: times every part of each frame on the CPU and GPU and logs slow frames (\"spikes\") "
            + "to logs/frameprobe/. Costs a fraction of a millisecond per frame. Needed for the overlay's GPU pass list.";
        if (probeOff) tip += "\n\nUnavailable: " + moduleOffText("frameProbe") + ".";
        else if (!present) tip += "\n\nUnavailable: frameprobe is not installed.";
        else if (!live) tip += "\n\nApplies on restart.";
        OptionImpl<Configuration, Boolean> on = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("Frame profiler")
            .setTooltip(tip)
            .setControl(TickBoxControl::new)
            .setBinding((c, v) -> {
                if (nhProbe.present()) nhProbe.set(v);
                else if (enabledField != null) {
                    Knob.writeFrameprobeCfg("enable", String.valueOf(v));
                    try {
                        if (setEnabled != null) setEnabled.invoke(null, v);
                    } catch (Throwable t) {
                        NHUpscale.LOG.warn("Performance+: frameprobe setEnabled failed: {}", t.toString());
                    }
                }
            }, c -> {
                if (nhProbe.present()) return nhProbe.getBool(false);
                try {
                    return enabledField != null && enabledField.getBoolean(null);
                } catch (Throwable t) {
                    return false;
                }
            })
            .setEnabled(present)
            .setFlags(
                live || nhProbe.present() ? new OptionFlag[0] : new OptionFlag[] { OptionFlag.REQUIRES_GAME_RESTART })
            .build();

        OptionImpl<Configuration, Boolean> overlay = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("FPS overlay")
            .setTooltip(
                "Small text in the top-left corner: FPS, frame time in ms, and (with the frame profiler on) the 3 slowest "
                    + "GPU parts of the frame. Free when off. Applies immediately.")
            .setControl(TickBoxControl::new)
            .setBinding((c, v) -> prop(UpscaleConfig.CAT_DEBUG, "perfOverlay").set(v), c -> UpscaleConfig.perfOverlay)
            .build();

        groups.add(
            OptionGroup.createBuilder()
                .add(header("Diagnostics", "Measuring tools. Leave off for normal play.", () -> {
                    if (probeOff) return GREY + "Profiler module off (restart)";
                    if (!present) return GREY + "frameprobe not installed";
                    boolean e = nhProbe.present() ? nhProbe.getBool(false)
                        : enabledField != null && readBool(enabledField);
                    return (e ? "Profiler recording" : "Profiler off")
                        + (UpscaleConfig.perfOverlay ? ", overlay on" : "");
                }))
                .add(on)
                .add(overlay)
                .build());
    }

    // ---------------------------------------------------------------- Diagnostics / feature toggles

    /** One tick box per Features switch (nhupscale.cfg, category features) plus the master switch. */
    private static void featureToggles(List<OptionGroup> groups) {
        final String cat = dev.whalestorm.nhupscale.Features.CATEGORY;
        final String masterKey = dev.whalestorm.nhupscale.fold.ModuleSwitches.MASTER;
        if (!cfg().hasCategory(cat)) return;
        OptionGroup.Builder g = OptionGroup.createBuilder()
            .add(
                header(
                    "Feature toggles",
                    "Absolute on/off switches to find what costs FPS: untick a part and NH Upscale's code for it does "
                        + "nothing at all from the next frame (no hooks doing work, no GL or Vulkan work, its memory given "
                        + "back). Your settings above are kept and apply again when you tick it back.\n"
                        + "Off when the game STARTS = its hooks are not even loaded (closest to not installed); ticking it "
                        + "again then needs a restart (the row says so).\nEvery change writes one line to the log "
                        + "(\"Feature X: off\").",
                    PerfPlusPage::featureStatus));
        OptionImpl<Configuration, Boolean> master = OptionImpl.createBuilder(boolean.class, STORE)
            .setName("NH Upscale (all)")
            .setTooltip(
                "Master switch. Untick = NH Upscale: everything off. The world is drawn exactly as by Angelica alone: "
                    + "no framebuffer swap, no upscaler, no Vulkan, no frame generation, VRS, shadow throttle, fixes, "
                    + "profiler or overlay; every hook returns at its first line. Only this page stays.\n"
                    + "Live (next frame). Restart with it unticked and no NH Upscale hook is loaded at all "
                    + "(then ticking it needs a restart).")
            .setControl(TickBoxControl::new)
            .setBinding((c, v) -> prop(cat, masterKey).set(v), c -> prop(cat, masterKey).getBoolean())
            .setFlags(
                dev.whalestorm.nhupscale.fold.ModuleSwitches.featureAtStartup(null) ? new OptionFlag[0]
                    : new OptionFlag[] { OptionFlag.REQUIRES_GAME_RESTART })
            .build();
        g.add(master);
        for (int i = 0; i < dev.whalestorm.nhupscale.Features.N; i++) {
            final int f = i;
            final String key = dev.whalestorm.nhupscale.Features.KEY[i];
            boolean hooks = dev.whalestorm.nhupscale.Features.hooksApplied(f);
            String noEffect = dev.whalestorm.nhupscale.Features.noEffectReason(f);
            String need = dev.whalestorm.nhupscale.Features.needs(f);
            String tip = "Off = " + dev.whalestorm.nhupscale.Features.WHAT[i]
                + "\nLive (next frame)."
                + (dev.whalestorm.nhupscale.Features.startupOnly(f)
                    ? " Off when the game starts = its hooks are not loaded at all (restart to turn it back on)."
                    : "")
                + (need == null ? "" : "\nNeeds: " + need + " (goes off with it).")
                + "\nnhupscale.cfg: features."
                + key;
            if (!hooks) tip += "\n\nRestart required to turn it on: it was off when the game started, so its hooks "
                + "were not loaded.";
            else if (noEffect != null && !noEffect.contains("features."))
                tip += "\n\nNo effect in this game either way: " + noEffect + ".";
            OptionImpl<Configuration, Boolean> row = OptionImpl.createBuilder(boolean.class, STORE)
                .setName(dev.whalestorm.nhupscale.Features.NAME[i])
                .setTooltip(tip)
                .setControl(TickBoxControl::new)
                .setBinding((c, v) -> prop(cat, key).set(v), c -> prop(cat, key).getBoolean())
                .setFlags(hooks ? new OptionFlag[0] : new OptionFlag[] { OptionFlag.REQUIRES_GAME_RESTART })
                .build();
            g.add(row);
        }
        groups.add(g.build());
    }

    static String featureStatus() {
        if (!dev.whalestorm.nhupscale.Features.master) return "§cEverything OFF";
        List<String> off = new ArrayList<>();
        for (int i = 0; i < dev.whalestorm.nhupscale.Features.N; i++)
            if (!dev.whalestorm.nhupscale.Features.on(i)) off.add(dev.whalestorm.nhupscale.Features.NAME[i]);
        if (off.isEmpty()) return "All on";
        return shorten("Off: " + String.join(", ", off), 40);
    }
}
