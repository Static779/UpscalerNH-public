package dev.whalestorm.nhupscale.bridge;

import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * NVIDIA DLSS (NGX) on the shared images. Each NGX quality tier accepts render sizes only inside its own [min, max]
 * range (NGX_DLSS_GET_OPTIMAL_SETTINGS); a size outside it fails at evaluate with 0xBAD00005. The tier is therefore
 * chosen from the render size, not the other way round, see {@link #optimalSize} and {@link #pick}.
 */
public final class DlssBackend implements UpscalerBackend {

    public static final DlssBackend INSTANCE = new DlssBackend();

    /** NVSDK_NGX_PerfQuality_Value, highest image quality first. UltraQuality (4) is only logged, never created. */
    private static final int[] TIERS = { 5, 4, 2, 1, 0, 3 };
    private static final int[] PRESET_PCTS = { 67, 59, 58, 50, 33 };

    /** NGX answers per output size: [quality][optW, optH, maxW, maxH, minW, minH, sharp*1000], null = no tier. */
    private int rangeOw = -1, rangeOh = -1;
    private int[][] ranges;

    /** The last plan (render size + tier); create() and featureKey() use it when the sizes match. */
    private int planOw = -1, planOh = -1, planPct, planDyn = -1, planMinPct, planPreset;
    private int planQ = -1, planW, planH, floorW, floorH;
    private String lastPlanLog = "";
    private int lastQuality = -1, createdMinW, createdMinH, createdMaxW = Integer.MAX_VALUE,
        createdMaxH = Integer.MAX_VALUE;
    private boolean loggedClamp;

    private DlssBackend() {}

    @Override
    public String name() {
        return "DLSS";
    }

    /**
     * The render size for this output and render scale (any scale, not only the preset ones): the size is moved
     * into the [min, max] range NGX allows for the tier it will be created with, so evaluate never sees a render
     * size the tier rejects (NGX 0xBAD00005). Dynamic resolution: also fixes the floor, see {@link #floor()}.
     */
    @Override
    public long optimalSize(long ctx, int ow, int oh, int pct) {
        if (pct == 100) return 0;
        boolean dyn = dev.whalestorm.nhupscale.DynamicRes.enabled();
        int minPct = dyn ? Math.round(Math.min(UpscaleConfig.dynMinScale, UpscaleConfig.dynMaxScale) * 100f) : pct;
        if (ow == planOw && oh == planOh
            && pct == planPct
            && (dyn ? 1 : 0) == planDyn
            && minPct == planMinPct
            && planPreset == UpscaleConfig.dlssPreset
            && planQ >= 0) return ((long) planW << 32) | planH;
        int[][] r = ranges(ctx, ow, oh);
        if (r == null) return 0;
        // Requested max size: NGX's own size for the preset scales (as before), else the plain percentage.
        int reqW = (ow * pct + 99) / 100, reqH = (oh * pct + 99) / 100;
        for (int p : PRESET_PCTS) {
            int[] t = p == pct ? r[legacyQualityFor(pct)] : null;
            if (t != null && t[0] > 0) {
                reqW = t[0];
                reqH = t[1];
            }
        }
        int reqMinW = dyn ? Math.min(reqW, Math.max(1, (ow * minPct + 99) / 100)) : reqW;
        int reqMinH = dyn ? Math.min(reqH, Math.max(1, (oh * minPct + 99) / 100)) : reqH;
        // The tier this scale always used (67 -> Quality, 52 -> Performance, ...) when its range covers the request;
        // else the range search.
        int legacy = legacyQualityFor(pct);
        int q = r[legacy] != null && contains(r[legacy], reqW, reqH) && contains(r[legacy], reqMinW, reqMinH) ? legacy
            : pick(r, reqW, reqH, reqMinW, reqMinH);
        if (q < 0) return 0;
        int[] t = r[q];
        planW = clamp(reqW, t[4], t[2]);
        planH = clamp(reqH, t[5], t[3]);
        floorW = Math.min(planW, Math.max(reqMinW, t[4]));
        floorH = Math.min(planH, Math.max(reqMinH, t[5]));
        planQ = q;
        planOw = ow;
        planOh = oh;
        planPct = pct;
        planDyn = dyn ? 1 : 0;
        planMinPct = minPct;
        planPreset = UpscaleConfig.dlssPreset;
        StringBuilder b = new StringBuilder(
            String.format(
                "DLSS: render scale %d%% of %dx%d -> tier %s (NGX range %dx%d..%dx%d), render %dx%d",
                pct,
                ow,
                oh,
                qualityName(q),
                t[4],
                t[5],
                t[2],
                t[3],
                planW,
                planH));
        if (planW != reqW || planH != reqH) b.append(String.format(" (clamped from %dx%d)", reqW, reqH));
        if (dyn) {
            b.append(String.format(", dynamic floor %dx%d", floorW, floorH));
            if (floorW != reqMinW || floorH != reqMinH) b.append(
                String.format(
                    " (lowest scale %.2f = %dx%d raised to the tier minimum)",
                    UpscaleConfig.dynMinScale,
                    reqMinW,
                    reqMinH));
        }
        String line = b.toString();
        if (!line.equals(lastPlanLog)) {
            lastPlanLog = line;
            NHUpscale.LOG.info(line);
        }
        return ((long) planW << 32) | planH;
    }

    /**
     * The tier for a requested max render size. A tier "contains" a size when NGX's [min, max] range holds it in both
     * axes. Preference: tiers containing the max size; among those the highest-quality one that also contains the
     * requested minimum (dynamic-resolution floor), else the one reaching lowest. If no tier contains the max size,
     * the tier closest to it (its size gets clamped into the range).
     */
    private static int pick(int[][] r, int reqW, int reqH, int reqMinW, int reqMinH) {
        int best = -1;
        for (int q : TIERS) {
            if (q == 4 || r[q] == null) continue;
            int[] t = r[q];
            if (!contains(t, reqW, reqH)) continue;
            if (contains(t, reqMinW, reqMinH)) return q;
            if (best < 0 || t[4] < r[best][4]) best = q;
        }
        if (best >= 0) return best;
        long bestDist = Long.MAX_VALUE;
        for (int q : TIERS) {
            if (q == 4 || r[q] == null) continue;
            int[] t = r[q];
            long d = Math.abs(reqW - clamp(reqW, t[4], t[2])) + Math.abs(reqH - clamp(reqH, t[5], t[3]));
            if (d < bestDist) {
                bestDist = d;
                best = q;
            }
        }
        return best;
    }

    private static boolean contains(int[] t, int w, int h) {
        return w >= t[4] && w <= t[2] && h >= t[5] && h <= t[3];
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** NGX's answers for every tier at this output size (logged once per size); null = NGX has none. */
    private int[][] ranges(long ctx, int ow, int oh) {
        if (ow == rangeOw && oh == rangeOh) return ranges;
        int[][] r = new int[6][];
        StringBuilder b = new StringBuilder("DLSS: NGX tier ranges for " + ow + "x" + oh + ":");
        boolean any = false;
        for (int q : TIERS) {
            int[] v = new int[7];
            int res = NativeBridge.dlssRange(ctx, ow, oh, q, v);
            boolean ok = res == 1 && v[0] > 0 && v[1] > 0;
            b.append(String.format(" | %s(%d) ", qualityName(q), q));
            if (!ok) {
                b.append(String.format("none (NGX 0x%08X, %dx%d)", res, v[0], v[1]));
                continue;
            }
            // Older DLLs leave min/max at the optimal size; 0 = no range reported.
            if (v[4] <= 0 || v[5] <= 0) {
                v[4] = v[0];
                v[5] = v[1];
            }
            if (v[2] <= 0 || v[3] <= 0) {
                v[2] = v[0];
                v[3] = v[1];
            }
            b.append(
                String.format(
                    "optimal %dx%d min %dx%d max %dx%d (%.1f%%..%.1f%%)",
                    v[0],
                    v[1],
                    v[4],
                    v[5],
                    v[2],
                    v[3],
                    100f * v[4] / ow,
                    100f * v[2] / ow));
            r[q] = v;
            if (q != 4) any = true;
        }
        NHUpscale.LOG.info(b.toString());
        rangeOw = ow;
        rangeOh = oh;
        ranges = any ? r : null;
        return ranges;
    }

    /** Dynamic resolution: the smallest render size the planned tier accepts ((w << 32) | h), 0 = none planned. */
    public long floor() {
        return planQ < 0 ? 0 : ((long) floorW << 32) | floorH;
    }

    /** Tier of the current plan, or -1. */
    public int plannedQuality() {
        return planQ;
    }

    /** The bridge context is gone: forget the NGX answers and the plan. */
    void forget() {
        rangeOw = rangeOh = -1;
        ranges = null;
        planOw = planOh = -1;
        planQ = -1;
        lastQuality = -1;
    }

    /** The tier for a feature of maxW x maxH: the plan's when it matches, else the tier whose range contains it. */
    private int tierFor(long ctx, int maxW, int maxH, int outW, int outH) {
        if (planQ >= 0 && maxW == planW && maxH == planH && outW == planOw && outH == planOh) return planQ;
        int[][] r = ranges(ctx, outW, outH);
        int q = r == null ? -1 : pick(r, maxW, maxH, maxW, maxH);
        return q >= 0 ? q : legacyQualityFor(Math.round(100f * maxW / outW));
    }

    @Override
    public long featureKey(long ctx, int maxW, int maxH, int outW, int outH) {
        return tierFor(ctx, maxW, maxH, outW, outH) * 1000L + UpscaleConfig.dlssPreset;
    }

    @Override
    public boolean create(long ctx, int maxW, int maxH, int outW, int outH) {
        lastQuality = tierFor(ctx, maxW, maxH, outW, outH);
        int[] t = ranges == null ? null : ranges[lastQuality];
        createdMinW = t == null ? 0 : t[4];
        createdMinH = t == null ? 0 : t[5];
        createdMaxW = t == null ? Integer.MAX_VALUE : t[2];
        createdMaxH = t == null ? Integer.MAX_VALUE : t[3];
        loggedClamp = false;
        if (t != null && !contains(t, maxW, maxH)) NHUpscale.LOG.warn(
            String.format(
                "DLSS: creating %s at %dx%d, outside its NGX range %dx%d..%dx%d",
                qualityName(lastQuality),
                maxW,
                maxH,
                t[4],
                t[5],
                t[2],
                t[3]));
        return NativeBridge.createDlss(ctx, lastQuality, UpscaleConfig.dlssPreset);
    }

    @Override
    public boolean evaluate(long ctx, float jitterX, float jitterY, float frameMs, boolean reset, int curW, int curH) {
        // Never hand NGX a subrect outside the created tier's range (0xBAD00005). RenderScale keeps the render size
        // inside it; this only catches a slip, once per feature in the log.
        int w = clamp(curW, createdMinW, createdMaxW), h = clamp(curH, createdMinH, createdMaxH);
        if ((w != curW || h != curH) && !loggedClamp) {
            loggedClamp = true;
            NHUpscale.LOG.warn(
                String.format(
                    "DLSS: render rectangle %dx%d is outside the %s range %dx%d..%dx%d, sent as %dx%d",
                    curW,
                    curH,
                    qualityName(lastQuality),
                    createdMinW,
                    createdMinH,
                    createdMaxW,
                    createdMaxH,
                    w,
                    h));
        }
        curW = w;
        curH = h;
        return NativeBridge.evaluate(
            ctx,
            jitterX * UpscaleConfig.dlssJitterSignX,
            jitterY * UpscaleConfig.dlssJitterSignY,
            frameMs,
            reset,
            curW,
            curH);
    }

    @Override
    public void release(long ctx) {
        // The NGX feature lives with the shared images (released by resize/destroy natively).
    }

    @Override
    public String qualityName(int maxW, int outW) {
        return qualityName(lastQuality >= 0 ? lastQuality : legacyQualityFor(Math.round(100f * maxW / outW)));
    }

    @Override
    public String describe(long ctx) {
        return "quality " + lastQuality + " preset " + UpscaleConfig.dlssPreset;
    }

    @Override
    public String problem() {
        return VulkanBridge.dlssProblem();
    }

    @Override
    public boolean problemFixable() {
        return VulkanBridge.dlssProblemFixable();
    }

    /**
     * NVSDK_NGX_PerfQuality_Value NGX recommends for a preset render scale in percent. Only used for the preset sizes
     * and when NGX reports no ranges; the created tier comes from {@link #pick}.
     */
    public static int legacyQualityFor(int pct) {
        if (pct >= 100) return 5; // DLAA
        if (pct >= 64) return 2; // Quality (1.5x)
        if (pct >= 56) return 1; // Balanced (1.72x)
        if (pct >= 45) return 0; // Performance (2x)
        return 3; // Ultra Performance (3x)
    }

    /** Name of an NVSDK_NGX_PerfQuality_Value for chat. */
    public static String qualityName(int q) {
        switch (q) {
            case 5:
                return "DLAA";
            case 2:
                return "Quality";
            case 1:
                return "Balanced";
            case 0:
                return "Performance";
            case 3:
                return "Ultra Performance";
            case 4:
                return "Ultra Quality";
            default:
                return "quality " + q;
        }
    }
}
