package dev.whalestorm.nhupscale;

import dev.whalestorm.nhupscale.bridge.Dlss;

/**
 * Frame-time driven dynamic resolution for DLSS. The DLSS feature, the shared images and the world
 * framebuffer are all created for the MAX render size; only the render rectangle inside them moves.
 *
 * <p>
 * Controller (QA2 DT-CH-122 redesign, 2026-12-01; the old one judged a 6-frame EMA sample with no dwell and hunted
 * 0.50 <-> 0.52 at a target above the refresh rate, 97 Iris reallocations in 10 s):
 * <ul>
 * <li><b>Effective target</b> = min(dynTargetFps, refresh x 0.97) (refresh / 2 while frame generation generates): the
 * game can never be faster than the display paces it, so a target at or above refresh is unreachable and was chased
 * forever.</li>
 * <li><b>Dwell</b>: every decision is made on one whole window of {@code dynHoldMs} (default 2 s) that starts at the
 * last decision; at most one change per window.</li>
 * <li><b>Deadband</b>: down only when BOTH the window average and the smoothed rate at its end are below target -5%;
 * up only when both are above +10%. Inside the band: hold. Down steps are proportional (pixel count ~ scale^2), at
 * least {@link #STEP}, at most {@link #MAX_DOWN}, so a real FPS drop still settles within a few windows.</li>
 * <li><b>vsync probe</b>: at the display cap there is no "faster" signal; when the window meets the target (>= -2%)
 * and the last change is {@code probeInterval} old, one step up is tried. The next window judges it: if it fell
 * below -2% the step is undone and the interval doubles (4 s -> 64 s); if it held, the interval goes back to 4 s.</li>
 * </ul>
 * {@link #decide} is the pure decision (checked offline); {@link #update} feeds it.
 */
public final class DynamicRes {

    static final float STEP = 0.02f, MAX_DOWN = 0.08f;
    static final double BAND_LOW = 0.95, BAND_HIGH = 1.10, PROBE_MEET = 0.98, REFRESH_MARGIN = 0.97;
    static final long PROBE_FIRST_MS = 4000, PROBE_MAX_MS = 64000, LOG_MS = 10000;

    private static float scale = -1; // current scale, between min and max
    private static double emaMs;
    private static long lastNs, lastChangeMs, probeIntervalMs = PROBE_FIRST_MS, lastLogMs, windowStartMs;
    private static int windowFrames;
    private static double windowMsSum;
    private static boolean probing;
    private static float probeFrom;
    private static long logFrames, logChanges, logProbes, logProbesFailed;
    private static double logMsSum;
    private static long logCreatesStart = -1;
    private static boolean wasOn;
    private static int refreshHz;
    private static double loggedEffTarget = -1;

    private DynamicRes() {}

    /**
     * Dynamic resolution applies this frame (DLSS running, nothing disabled, a shader pack in use).
     *
     * <p>
     * Shaders off is not supported: Angelica's no-shader path (Fancy translucency layers and friends) draws with
     * full-buffer quads/viewports instead of the render rectangle, so at any scale below max the opaque world ends
     * up in a corner and translucents at full-screen positions (measured 2026-12-01, scale 0.50: opaque in the
     * lower-left 56% of the screen). Without a pack the fixed render scale is used instead.
     */
    public static boolean enabled() {
        return UpscaleConfig.dynamicResolution && Features.dynres
            && shaderPackOn
            && Dlss.active()
            && !RenderScale.disabled();
    }

    private static boolean shaderPackOn, shaderQueryFailed, loggedNoShader;
    private static java.lang.reflect.Method irisGet, irisInUse;

    /** Once per frame, before anything asks enabled(). */
    private static void refreshShaderPackState() {
        boolean on = false;
        if (!shaderQueryFailed) {
            try {
                if (irisGet == null) {
                    Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                    irisGet = api.getMethod("getInstance");
                    irisInUse = api.getMethod("isShaderPackInUse");
                }
                on = (Boolean) irisInUse.invoke(irisGet.invoke(null));
            } catch (Throwable t) {
                shaderQueryFailed = true;
                NHUpscale.LOG.warn(
                    "DynRes: cannot tell whether a shader pack is in use ({}); dynamic resolution stays off",
                    t.toString());
            }
        }
        if (UpscaleConfig.dynamicResolution && !on && !loggedNoShader) {
            loggedNoShader = true;
            NHUpscale.LOG
                .info("DynRes: no shader pack in use - dynamic resolution needs one, using the fixed render scale");
        }
        if (on) loggedNoShader = false;
        shaderPackOn = on;
    }

    private static float floorScale, loggedFloor = -1;

    /** Lowest scale the upscaler accepts for the current max size (0 = no limit). RenderScale, every frame. */
    public static void setFloorScale(float s) {
        floorScale = s;
    }

    /** Lowest scale in use now (dynMinScale, raised to the DLSS tier's minimum when needed). */
    public static float minScale() {
        return Math.max(
            Math.min(UpscaleConfig.dynMinScale, UpscaleConfig.dynMaxScale),
            Math.min(UpscaleConfig.dynMaxScale, floorScale));
    }

    /** Max scale in percent: this fixes the shared-image size; the DLSS tier is the one whose range contains it. */
    public static int maxPct() {
        return Math.max(33, Math.min(99, Math.round(UpscaleConfig.dynMaxScale * 100f)));
    }

    public static float scale() {
        return scale;
    }

    /** Display refresh rate (Hz), read once; 0 = unknown. */
    private static int refreshHz() {
        if (refreshHz == 0) {
            try {
                refreshHz = org.lwjgl.opengl.Display.getDesktopDisplayMode()
                    .getFrequency();
            } catch (Throwable t) {
                refreshHz = -1;
            }
            if (refreshHz <= 0) refreshHz = -1;
        }
        return Math.max(0, refreshHz);
    }

    /** The frame rate the controller aims for: the setting, never above what the display lets the game reach. */
    static double effectiveTarget(int setting, int refresh, boolean frameGenGenerating) {
        double t = Math.max(20, setting);
        if (refresh > 0) {
            double cap = (frameGenGenerating ? refresh * 0.5 : refresh) * REFRESH_MARGIN;
            t = Math.min(t, cap);
        }
        return t;
    }

    /** Result of one window: the new scale and what happened. */
    static final class Decision {

        float scale;
        /** 0 hold, -1 down, +1 up, +2 probe up, -2 probe failed (undone). */
        int action;
    }

    /**
     * One decision at the end of a dwell window. fpsWindow = frames / seconds of the window, fpsEma = the smoothed rate
     * at its end. probingNow = the window just measured follows a probe step up from probeFrom.
     */
    static Decision decide(float scale, float min, float max, double target, double fpsWindow, double fpsEma,
        boolean probingNow, float probeFrom, boolean probeDue) {
        Decision d = new Decision();
        d.scale = scale;
        double lo = target * BAND_LOW, hi = target * BAND_HIGH;
        boolean below = fpsWindow < lo && fpsEma < lo;
        if (probingNow && (below || (fpsWindow < target * PROBE_MEET && fpsEma < target * PROBE_MEET))) {
            d.scale = Math.max(min, Math.min(scale, probeFrom));
            d.action = -2;
            return d;
        }
        if (below) {
            if (scale > min + 1e-4f) {
                // Pixel count ~ scale^2 ~ frame time: the scale that would just reach the target.
                float need = (float) (scale * Math.sqrt(Math.max(0.05, fpsWindow / target)));
                float step = Math.max(STEP, Math.min(MAX_DOWN, scale - need));
                d.scale = Math.max(min, scale - step);
                d.action = -1;
            }
            return d;
        }
        if (scale < max - 1e-4f) {
            if (fpsWindow > hi && fpsEma > hi) {
                d.scale = Math.min(max, scale + STEP);
                d.action = 1;
            } else if (probeDue && fpsWindow >= target * PROBE_MEET) {
                d.scale = Math.min(max, scale + STEP);
                d.action = 2;
            }
        }
        return d;
    }

    /** Feature off (or the upscaler off): start over at max scale when it comes back. */
    public static void reset() {
        if (wasOn) NHUpscale.LOG.info("DynRes: off");
        wasOn = false;
        lastNs = 0;
        scale = -1;
    }

    /** Once per frame, at the start of the world render. */
    public static void update() {
        // Off (setting or feature switch): nothing per frame, not even the shader-pack check (2 reflective calls).
        if (!UpscaleConfig.dynamicResolution || !Features.dynres) {
            if (wasOn || scale >= 0) reset();
            shaderPackOn = false;
            return;
        }
        Features.calls[Features.DYNRES]++;
        refreshShaderPackState();
        long nowNs = System.nanoTime();
        long nowMs = nowNs / 1_000_000L;
        boolean on = enabled();
        if (!on) {
            if (wasOn) NHUpscale.LOG.info("DynRes: off");
            wasOn = false;
            lastNs = 0;
            scale = -1;
            return;
        }
        float max = UpscaleConfig.dynMaxScale;
        float wanted = Math.min(UpscaleConfig.dynMinScale, max);
        // The DLSS tier's smallest render size (set by RenderScale from NGX's range): stepping below it fails.
        float min = Math.max(wanted, Math.min(max, floorScale));
        if (Math.abs(min - loggedFloor) > 1e-4f) {
            loggedFloor = min;
            if (min > wanted + 1e-4f) NHUpscale.LOG.info(
                String.format(
                    "DynRes: lowest scale %.2f raised to %.2f (smallest render size the DLSS tier accepts)",
                    wanted,
                    min));
        }
        long holdMs = Math.max(500, UpscaleConfig.dynHoldMs);
        if (!wasOn || scale < 0) {
            wasOn = true;
            scale = max;
            emaMs = 0;
            probing = false;
            probeIntervalMs = PROBE_FIRST_MS;
            lastChangeMs = lastLogMs = windowStartMs = nowMs;
            windowFrames = 0;
            windowMsSum = 0;
            logFrames = logChanges = logProbes = logProbesFailed = 0;
            logMsSum = 0;
            logCreatesStart = Dlss.creates + RenderScale.framebufferCreates;
        }
        if (lastNs != 0) {
            double ms = (nowNs - lastNs) / 1e6;
            if (ms < 500) { // ignore pauses, loading hitches
                emaMs = emaMs == 0 ? ms : emaMs + 0.1 * (ms - emaMs);
                logMsSum += ms;
                logFrames++;
                windowMsSum += ms;
                windowFrames++;
            }
        }
        lastNs = nowNs;

        boolean fgGenerating = UpscaleConfig.frameGeneration && dev.whalestorm.nhupscale.bridge.FrameGen.gateIsOn();
        double target = effectiveTarget(UpscaleConfig.dynTargetFps, refreshHz(), fgGenerating);
        if (Math.abs(target - loggedEffTarget) > 0.05) {
            loggedEffTarget = target;
            NHUpscale.LOG.info(
                String.format(
                    "DynRes: aiming for %.1f fps (setting %d, display %s Hz%s), hold %d ms, band -5%%/+10%%",
                    target,
                    UpscaleConfig.dynTargetFps,
                    refreshHz() > 0 ? String.valueOf(refreshHz()) : "unknown",
                    fgGenerating ? ", frame generation: refresh/2" : "",
                    holdMs));
        }
        if (nowMs - windowStartMs >= holdMs && windowFrames > 0 && emaMs > 0) {
            double fpsWindow = 1000.0 * windowFrames / windowMsSum;
            double fpsEma = 1000.0 / emaMs;
            boolean probeDue = nowMs - lastChangeMs >= Math.max(holdMs, probeIntervalMs);
            Decision d = decide(scale, min, max, target, fpsWindow, fpsEma, probing, probeFrom, probeDue);
            if (d.action == -2) {
                probeIntervalMs = Math.min(PROBE_MAX_MS, probeIntervalMs * 2);
                logProbesFailed++;
            } else if (d.action == 2) {
                probeFrom = scale;
                logProbes++;
            } else if (probing) {
                probeIntervalMs = PROBE_FIRST_MS; // the probe held: stay eager
            }
            probing = d.action == 2;
            if (Math.abs(d.scale - scale) > 1e-4f) {
                scale = d.scale;
                lastChangeMs = nowMs;
                logChanges++;
            }
            windowStartMs = nowMs;
            windowFrames = 0;
            windowMsSum = 0;
        }
        scale = Math.max(min, Math.min(max, scale));

        if (nowMs - lastLogMs >= LOG_MS && logFrames > 0) {
            double avg = logMsSum / logFrames;
            long creates = Dlss.creates + RenderScale.framebufferCreates - logCreatesStart;
            NHUpscale.LOG.info(
                String.format(
                    "DynRes: scale=%.2f render=%dx%d avgFrame=%.2fms (%.0f fps) target=%d fps (aiming %.1f) changes=%d probes=%d failed=%d nextProbe=%ds recreates=%d",
                    scale,
                    RenderScale.lastCurW,
                    RenderScale.lastCurH,
                    avg,
                    1000.0 / avg,
                    UpscaleConfig.dynTargetFps,
                    target,
                    logChanges,
                    logProbes,
                    logProbesFailed,
                    probeIntervalMs / 1000,
                    creates));
            lastLogMs = nowMs;
            logFrames = logChanges = logProbes = logProbesFailed = 0;
            logMsSum = 0;
        }
    }

    /** Render size inside the max-size buffers for the current scale (even numbers, never above max). */
    public static int cur(int max) {
        if (scale < 0) return max;
        float ratio = scale / UpscaleConfig.dynMaxScale;
        int v = Math.round(max * Math.min(1f, ratio));
        return Math.max(16, Math.min(max, v & ~1));
    }
}
