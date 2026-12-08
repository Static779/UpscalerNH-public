package dev.whalestorm.nhupscale.fold;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import dev.whalestorm.nhupscale.lwjgl3.VrsNative;

/**
 * Variable Rate Shading driver (GL_NV_shading_rate_image) for Iris fullscreen passes.
 *
 * <ul>
 * <li>Only passes named in {@link FoldConfig#vrsPrograms} (Iris program names such as {@code composite1}) are
 * touched, plus, when {@link FoldConfig#vrsScaledPasses} is set, deferred/composite passes drawn below full
 * resolution. The default list is empty, so VRS does nothing until a pack's low-frequency passes are listed.</li>
 * <li>The final pass, the HUD, the hand and world geometry are never touched: there is no hook in any of them, and
 * the {@code final} name is refused even if listed.</li>
 * <li>The rate image is rebuilt right before each VRS pass from the current frame (depth creases/discontinuities,
 * hand pixels, and colour edges in the buffer the pass reads), so it cannot lag or feed back.</li>
 * </ul>
 */
public final class VrsManager {

    private static final Logger LOGGER = LogManager.getLogger("NH Upscale/VRS");
    private static final long LOG_INTERVAL_NS = 10_000_000_000L;

    private static boolean probed, available, failed, active, announced;
    private static Set<String> allow = new HashSet<>();
    private static String[] allowSource;
    private static long lastLog;
    private static int frames;
    private static boolean statsDue, handDepthCopied;
    private static final Map<String, int[]> stats = new HashMap<>();
    private static final Map<String, Integer> uses = new HashMap<>(), skipped = new HashMap<>();
    /** Programs whose last check coarsened less than {@link #MIN_GAIN_PCT}% of the tiles: not dispatched. */
    private static final Set<String> idle = new HashSet<>();
    private static final int MIN_GAIN_PCT = 1;

    private VrsManager() {}

    private static boolean enabled() {
        if (failed || !FoldConfig.enableVRS) return false;
        if (!probed) {
            probed = true;
            String why = "";
            try {
                available = VrsNative.isSupported();
                why = VrsNative.describeSupport();
            } catch (Throwable t) {
                available = false;
                why = "probe threw " + t;
            }
            if (!available) {
                LOGGER.info(
                    "VRS: enableVRS is set but GL_NV_shading_rate_image / GL 4.3 is not available (needs an NVIDIA Turing+ GPU and LWJGL3); VRS disabled ({})",
                    why);
            } else {
                LOGGER.info("VRS: GL_NV_shading_rate_image available ({})", why);
            }
        }
        return available;
    }

    /** Cheap pre-check for the composite hook (no GL work): VRS switched on and not failed. */
    public static boolean configured() {
        return FoldConfig.enableVRS && !failed;
    }

    private static boolean listed(String program) {
        if (allowSource != FoldConfig.vrsPrograms) {
            allowSource = FoldConfig.vrsPrograms;
            allow = new HashSet<>();
            if (allowSource != null) {
                for (String s : allowSource) {
                    final String n = s.trim()
                        .toLowerCase(Locale.ROOT);
                    if (!n.isEmpty()) allow.add(n);
                }
            }
        }
        return allow.contains(program);
    }

    /** Strips the "iris_" prefix Iris puts on composite pass names. */
    public static String programName(String passName) {
        final String n = passName.toLowerCase(Locale.ROOT);
        return n.startsWith("iris_") ? n.substring(5) : n;
    }

    /**
     * A deferred/composite pass is about to draw a fullscreen quad of passW x passH at the framebuffer origin.
     * Rebuilds the rate image for it and turns VRS on if the pass is eligible.
     *
     * @param stage    Iris stage (begin, prepare, deferred, composite)
     * @param passName Iris pass name ("iris_composite1")
     * @param scale    viewport scale of the pass
     * @param offset   true if the viewport does not start at the framebuffer origin
     * @param depthTex current depthtex0
     * @param handTex  depth copied before the hand was drawn, or 0 if not available this frame
     * @param colorTex the side of colortex0 this pass reads
     */
    public static void beginFullscreenPass(String stage, String passName, float scale, boolean offset, int fullW,
        int fullH, int passW, int passH, int depthTex, int handTex, int colorTex) {
        if (!enabled() || active) return;
        final String program = programName(passName);
        if (program.startsWith("final")) return;
        final boolean scaled = scale < 0.999f;
        final boolean fullscreenStage = "deferred".equals(stage) || "composite".equals(stage);
        if (!listed(program) && !(FoldConfig.vrsScaledPasses && scaled && fullscreenStage)) return;
        if (offset || passW <= 0 || passH <= 0 || depthTex == 0 || colorTex == 0) return;
        // A pass whose last check coarsened (almost) nothing is not worth the rate-image dispatch: skip it until the
        // next 10 s check frame (QA2 VR-CP-on / VR-SO-on: 0% coarsened still cost 1.5-4% FPS).
        if (idle.contains(program) && !statsDue) {
            skipped.merge(program, 1, Integer::sum);
            return;
        }
        try {
            final int maxRate = "4x4".equals(FoldConfig.vrsMaxRate) ? VrsNative.RATE_4X4 : VrsNative.RATE_2X2;
            VrsNative.update(
                depthTex,
                handTex,
                colorTex,
                fullW,
                fullH,
                passW,
                passH,
                (float) FoldConfig.vrsColorEdgeThreshold,
                0.25f,
                2.5e-7f,
                maxRate);
            if (!announced) {
                announced = true;
                LOGGER.info(
                    "VRS: active, programs={}, scaledPasses={}, maxRate={}, colorEdge={}, tile {}x{}",
                    Arrays.toString(FoldConfig.vrsPrograms),
                    FoldConfig.vrsScaledPasses,
                    FoldConfig.vrsMaxRate,
                    FoldConfig.vrsColorEdgeThreshold,
                    VrsNative.tileWidth(),
                    VrsNative.tileHeight());
            }
            if (statsDue) {
                final int[] c = VrsNative.readStats(passW, passH);
                stats.put(program + "@" + passW + "x" + passH, c);
                final long total = Math.max(1, (long) c[0] + c[1] + c[2] + (c.length > 3 ? c[3] : 0));
                final boolean gain = (c[1] + c[2]) * 100L >= total * MIN_GAIN_PCT;
                if (!gain && idle.add(program)) LOGGER.info(
                    "VRS: {} coarsens under {}% of its tiles - skipped (no rate-image cost) until the next 10 s check",
                    program,
                    MIN_GAIN_PCT);
                else if (gain && idle.remove(program)) LOGGER.info("VRS: {} coarsens tiles again - running", program);
            }
            uses.merge(program, 1, Integer::sum);
            VrsNative.enable();
            active = true;
        } catch (Throwable t) {
            fail("pass " + program, t);
        }
    }

    /** True when VRS could run this frame, so the pipeline should copy the pre-hand depth for the hand mask. */
    public static boolean wantsHandDepth() {
        if (!enabled()) return false;
        if (FoldConfig.vrsScaledPasses) return true;
        listed("");
        return !allow.isEmpty();
    }

    public static void markHandDepthCopied() {
        handDepthCopied = true;
    }

    public static boolean handDepthCopied() {
        return handDepthCopied;
    }

    /** Always safe to call: turns VRS off if it is on. */
    public static void endPass() {
        if (!active) return;
        active = false;
        try {
            VrsNative.disable();
        } catch (Throwable t) {
            fail("disable", t);
        }
    }

    /** Called once per frame after the final pass: VRS is off from here on (HUD, GUI), and the summary is logged. */
    public static void endFrame() {
        endPass();
        handDepthCopied = false;
        if (!enabled()) return;
        frames++;
        final long now = System.nanoTime();
        if (lastLog == 0) lastLog = now;
        if (statsDue) {
            final StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, int[]> e : stats.entrySet()) {
                final int[] c = e.getValue();
                final int edge = c.length > 3 ? c[3] : 0;
                final long total = Math.max(1, (long) c[0] + c[1] + c[2] + edge);
                sb.append(' ')
                    .append(e.getKey())
                    .append(" 1x1=")
                    .append(pct(c[0] + edge, total))
                    .append("% (edge ")
                    .append(pct(edge, total))
                    .append("%, colour ")
                    .append(pct(c[0], total))
                    .append("%) 2x2=")
                    .append(pct(c[1], total))
                    .append("% 4x4=")
                    .append(pct(c[2], total))
                    .append('%');
            }
            LOGGER.info(
                "VRS: frames={}, passUses={}, skipped={}, tiles:{}",
                frames,
                uses,
                skipped,
                sb.length() == 0 ? " (no VRS pass ran)" : sb);
            stats.clear();
            uses.clear();
            skipped.clear();
            frames = 0;
            lastLog = now;
            statsDue = false;
        } else if (now - lastLog >= LOG_INTERVAL_NS) {
            statsDue = true; // sample the rate images of the next frame
        }
    }

    private static String pct(int v, long total) {
        return String.format(Locale.ROOT, "%.1f", 100.0 * v / total);
    }

    /** Feature switched off (between frames): shading rate off now, statistics start over when it comes back. */
    public static void featureOff() {
        endPass();
        handDepthCopied = false;
        statsDue = false;
        lastLog = 0;
        frames = 0;
        onPipelineDestroy();
    }

    /** Pipeline destroyed (shader reload, pack switch, world exit): make sure nothing is left enabled. */
    public static void onPipelineDestroy() {
        endPass();
        // A new pipeline (reload, pack switch) has other programs: start the counters and the skip list over
        // (QA2 VR-SO-on: the first line after a switch still listed the previous pack's programs).
        stats.clear();
        uses.clear();
        skipped.clear();
        idle.clear();
    }

    private static void fail(String what, Throwable t) {
        failed = true;
        active = false;
        LOGGER.error("VRS: {} failed, disabling VRS for this session", what, t);
        try {
            VrsNative.disable();
        } catch (Throwable ignored) {
            // nothing more to do
        }
    }
}
