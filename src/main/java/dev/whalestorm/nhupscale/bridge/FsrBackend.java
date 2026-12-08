package dev.whalestorm.nhupscale.bridge;

import net.minecraft.client.Minecraft;

import dev.whalestorm.nhupscale.ChatWarn;
import dev.whalestorm.nhupscale.DhCompat;
import dev.whalestorm.nhupscale.DynamicRes;
import dev.whalestorm.nhupscale.FrameState;
import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * AMD FSR upscaling through the FSR SDK 2.4 loader (amd_fidelityfx_loader_vk.dll + amd_fidelityfx_upscaler_vk.dll)
 * on the shared Vulkan images. The API picks the newest version this GPU can run (FSR 4 on Radeon RX 6000 and newer,
 * FSR 3.1 or 2.3 elsewhere) unless {@code fsrVersion} pins one.
 *
 * <p>
 * Linux (AMD ships no Linux FSR binaries): the libraries are tried in this order, each failure logged with its reason
 * and the next one tried: (1) the player's own FSR 4 library (config {@code fsrLibraryDir}, then environment variables
 * {@code NHUPSCALE_FSR_DIR}, {@code RX_FSR4_DIR}, then {@code <game>/nhupscale/fsr/}), (2) the FSR 4 provider bundled
 * in
 * this jar (fsr4-vk, third-party, GPL-3.0), (3) our FSR 3.1 build of AMD's open FidelityFX SDK 1.1.4 source. If none
 * works the front end falls back to FSR 1 and says why.
 *
 * <p>
 * Input conventions (same images as DLSS): colour = the pack's tonemapped LDR image (non-linear colour space flag),
 * depth = GL window depth, not inverted (infinite far plane with Distant Horizons), motion vectors = render pixels,
 * current -> previous, no jitter. GL images are bottom-up; colour, depth, motion and jitter are all flipped the same
 * way, so jitter and motion keep DLSS's signs (+1, +1) and scale 1.
 */
public final class FsrBackend implements UpscalerBackend {

    public static final FsrBackend INSTANCE = new FsrBackend();

    /** Native fsr::CREATE_* flags. */
    private static final int CREATE_DEPTH_INFINITE = 1, CREATE_DEBUG_VIEW = 2, CREATE_DEBUG_CHECKING = 4,
        CREATE_DYNAMIC_RES = 8;
    private static final int DISPATCH_DEBUG_VIEW = 1;

    private long loadedFor;
    private String problem;
    /** The FSR libraries tried on the current context (Linux: several; Windows: AMD's loader). */
    private FsrLibraries.Chain chain;
    /** Plain-language name of the loaded library ("FSR 3.1 (bundled build of AMD's source)"), for the status line. */
    public static String librarySource = "";
    /** A few words on why FSR is off, for the Performance+ status (null = no known reason). */
    public static String shortProblem;
    private long cachedKey = -1, cachedSize;
    private int lastQuality = -1;
    private final float[] values = new float[12];
    private long frames;
    /** Last create's provider line (version, hardware path), for the self-test / log. */
    public static String lastInfo = "";

    private FsrBackend() {}

    @Override
    public String name() {
        return "FSR";
    }

    /**
     * Bridge context started with this backend: load an FSR library into it (the first of
     * {@link FsrLibraries#candidates} that loads and offers an upscaler). Returns false (with problem() set) when none
     * does.
     */
    boolean attach(long ctx) {
        // A context still set up for DLSS (the backend was just switched; Dlss.beginFrame restarts it): don't load
        // AMD's library into it.
        if (!VulkanBridge.upscalerSupport) return false;
        if (loadedFor == ctx) return problem == null;
        loadedFor = ctx;
        cachedKey = -1;
        String platform = NativeBridge.platform();
        chain = new FsrLibraries.Chain(
            FsrLibraries.candidates(
                platform,
                Minecraft.getMinecraft().mcDataDir,
                UpscaleConfig.fsrLibraryDir,
                System.getenv(),
                NativeBridge.extracted(NativeBridge.LINUX_FSR4),
                NativeBridge.extracted(NativeBridge.LINUX_FSR3),
                NativeBridge.fsrLoader(),
                FsrLibraries.fsr4Blocker(NativeBridge.vendorId(ctx), NativeBridge.info(ctx))),
            "linux".equals(platform));
        return loadNext(ctx, null);
    }

    private static final FsrLibraries.Log LOG = new FsrLibraries.Log() {

        @Override
        public void info(String message) {
            NHUpscale.LOG.info(message);
        }

        @Override
        public void warn(String message) {
            NHUpscale.LOG.warn(message);
        }
    };

    /** Gives up the current library (why; null at the start) and loads the next working one. */
    private boolean loadNext(long ctx, String why) {
        FsrLibraries.Candidate given = chain.current();
        boolean ok = chain.next(ctx, why, LOG);
        if (why != null && given != null) {
            ChatWarn.warn(
                "fsr.fallback",
                "FSR: " + given.label
                    + " did not work ("
                    + why
                    + ")."
                    + (ok ? " Using " + chain.label + " instead." : ""));
        }
        problem = chain.problem;
        shortProblem = chain.shortProblem;
        librarySource = chain.label;
        if (!ok) NHUpscale.LOG.error("FSR: {}", problem);
        return ok;
    }

    /** The bridge context is gone (its FSR state with it). */
    void forget() {
        loadedFor = 0;
        chain = null;
        cachedKey = -1;
        cachedSize = 0;
    }

    /** FfxApiUpscaleQualityMode for a render scale in percent. */
    public static int qualityFor(int pct) {
        if (pct >= 100) return 0; // Native AA
        if (pct >= 64) return 1; // Quality (1.5x)
        if (pct >= 56) return 2; // Balanced (1.7x)
        if (pct >= 45) return 3; // Performance (2x)
        return 4; // Ultra Performance (3x)
    }

    public static String qualityName(int q) {
        switch (q) {
            case 0:
                return "Native AA";
            case 1:
                return "Quality";
            case 2:
                return "Balanced";
            case 3:
                return "Performance";
            case 4:
                return "Ultra Performance";
            default:
                return "quality " + q;
        }
    }

    @Override
    public long optimalSize(long ctx, int ow, int oh, int pct) {
        if (pct != 67 && pct != 59 && pct != 58 && pct != 50 && pct != 33) return 0;
        if (!attach(ctx)) return 0;
        long key = ((long) ow << 40) ^ ((long) oh << 16) ^ pct;
        if (key == cachedKey) return cachedSize;
        long size = NativeBridge.fsrRenderSize(ctx, ow, oh, qualityFor(pct));
        cachedKey = key;
        cachedSize = size;
        if (size > 0) NHUpscale.LOG
            .info("FSR: render size for {}x{} at {}%: {}x{}", ow, oh, pct, size >>> 32, size & 0xffffffffL);
        return size;
    }

    private static int createFlags() {
        int f = 0;
        // Distant Horizons: depth is 1 - 0.2 / distance (infinite far plane), see motion.fsh.
        if (DhCompat.installed()) f |= CREATE_DEPTH_INFINITE;
        if (UpscaleConfig.fsrDebugView) f |= CREATE_DEBUG_VIEW;
        if (UpscaleConfig.fsrDebugChecking) f |= CREATE_DEBUG_CHECKING;
        if (DynamicRes.enabled()) f |= CREATE_DYNAMIC_RES;
        return f;
    }

    @Override
    public long featureKey(long ctx, int maxW, int maxH, int outW, int outH) {
        return qualityFor(Math.round(100f * maxW / outW)) * 1000L + createFlags() * 10L
            + (UpscaleConfig.fsrVersion.hashCode() & 0xffffL) * 1_000_000L;
    }

    @Override
    public boolean create(long ctx, int maxW, int maxH, int outW, int outH) {
        if (!attach(ctx)) return false;
        lastQuality = qualityFor(Math.round(100f * maxW / outW));
        boolean ok = NativeBridge.createFsr(ctx, createFlags(), UpscaleConfig.fsrVersion.trim());
        logMessages(ctx);
        // Linux: a library that loads but can't create a context on this GPU (e.g. an FSR 4 build for a GPU this is
        // not) gives way to the next one.
        while (!ok && chain != null && chain.hasNext()) {
            String err = NativeBridge.error(ctx);
            cachedKey = -1;
            if (!loadNext(ctx, "creating the upscaler failed: " + err)) return false;
            ok = NativeBridge.createFsr(ctx, createFlags(), UpscaleConfig.fsrVersion.trim());
            logMessages(ctx);
        }
        if (ok) {
            lastInfo = NativeBridge.fsrStatus(ctx) + (librarySource.isEmpty() ? "" : " | library: " + librarySource);
            // A pinned version this GPU does not offer: the native side fell back to the API's choice (QA2 FV-4).
            int pin = lastInfo.indexOf("pinned FSR version '");
            if (pin >= 0) {
                String why = lastInfo.substring(pin)
                    .split(" \\| ")[0];
                NHUpscale.LOG.info("FSR: {} -> running {}", why, shortName());
                ChatWarn.info(
                    "fsr.pin." + UpscaleConfig.fsrVersion.trim(),
                    "FSR version '" + UpscaleConfig.fsrVersion.trim()
                        + "' is not available on this graphics card. Using "
                        + shortName()
                        + " instead.");
            }
            NHUpscale.LOG.info(
                "FSR: context {}x{} -> {}x{} ({}): {}",
                maxW,
                maxH,
                outW,
                outH,
                qualityName(lastQuality),
                lastInfo);
        }
        return ok;
    }

    @Override
    public boolean evaluate(long ctx, float jitterX, float jitterY, float frameMs, boolean reset, int curW, int curH) {
        float[] v = values;
        v[0] = jitterX * UpscaleConfig.fsrJitterSignX;
        v[1] = jitterY * UpscaleConfig.fsrJitterSignY;
        v[2] = frameMs;
        v[3] = reset ? 1f : 0f;
        v[4] = curW;
        v[5] = curH;
        camera(v);
        v[9] = UpscaleConfig.fsrSharpness <= 0 ? -1f : UpscaleConfig.fsrSharpness / 100f;
        v[10] = UpscaleConfig.fsrDebugView ? DISPATCH_DEBUG_VIEW : 0;
        v[11] = 1f;
        boolean ok = NativeBridge.evaluateFsr(ctx, v);
        // Runtime messages (debug checker, warnings): logged as they come, at most every 300 frames.
        if (!ok || ++frames % 300 == 0) logMessages(ctx);
        return ok;
    }

    /** near, far, vertical FOV into v[6..8], from the unjittered projection (as FrameGen does). */
    private static void camera(float[] v) {
        float[] p = FrameState.projection;
        if (DhCompat.installed()) {
            v[6] = 0.2f;
            v[7] = 1.0e6f;
        } else {
            // GL perspective: m10 = -(f+n)/(f-n), m14 = -2fn/(f-n).
            v[6] = p[14] / (p[10] - 1f);
            v[7] = p[14] / (p[10] + 1f);
        }
        v[8] = p[5] == 0 ? 1.2f : (float) (2.0 * Math.atan(1.0 / p[5]));
        if (!(v[6] > 0) || !(v[7] > v[6])) {
            v[6] = 0.05f;
            v[7] = 1000f;
        }
    }

    private static void logMessages(long ctx) {
        String m = NativeBridge.fsrMessages(ctx);
        if (m == null) return;
        // One message per line. "asked for an unavailable Vulkan function: vk...AMD" (vkCmdWriteBufferMarkerAMD on an
        // NVIDIA card) is an optional vendor extension FSR probes for: expected, logged at INFO. Everything else stays
        // a warning (QA 2026-12-01).
        for (String line : m.split("\\r?\\n")) {
            String l = line.trim();
            if (l.isEmpty()) continue;
            boolean vendorProbe = l.contains("unavailable Vulkan function")
                && (l.endsWith("AMD") || l.endsWith("NV") || l.endsWith("INTEL"));
            if (vendorProbe) NHUpscale.LOG.info("FSR runtime says (optional vendor function, expected): {}", l);
            else NHUpscale.LOG.warn("FSR runtime says: {}", l);
        }
    }

    @Override
    public void release(long ctx) {
        if (ctx != 0) NativeBridge.destroyFsr(ctx);
    }

    @Override
    public String qualityName(int maxW, int outW) {
        return qualityName(qualityFor(Math.round(100f * maxW / outW)));
    }

    /** "FSR " + the running provider's version name ("FSR 3.1.4"), or "FSR" before a context exists. */
    public static String shortName() {
        int i = lastInfo.indexOf("provider=");
        if (i < 0) return "FSR";
        String v = lastInfo.substring(i + 9)
            .split(" ")[0];
        return !v.isEmpty() && Character.isDigit(v.charAt(0)) ? "FSR " + v : "FSR";
    }

    @Override
    public String describe(long ctx) {
        return qualityName(lastQuality) + " " + lastInfo;
    }

    @Override
    public String problem() {
        return problem;
    }

    @Override
    public boolean problemFixable() {
        return false;
    }
}
