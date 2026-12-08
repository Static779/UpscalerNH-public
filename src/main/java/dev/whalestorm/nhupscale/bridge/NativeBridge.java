package dev.whalestorm.nhupscale.bridge;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * JNI bindings to native/src/nhupscale_native.cpp. Every call must happen on the render thread.
 * The native library (and NVIDIA's DLSS library, when bundled) are extracted from the jar to
 * {@code <game dir>/nhupscale/natives/<hash>/} and loaded from there. Windows x64 and Linux x86_64.
 * A build without NVIDIA files can still use DLSS if the player puts NVIDIA's library into
 * {@code <game dir>/nhupscale/dlss/}.
 */
public final class NativeBridge {

    private NativeBridge() {}

    private static boolean loaded;
    private static File directory;

    /** "windows" or "linux" on x86_64, null elsewhere. */
    public static String platform() {
        String os = System.getProperty("os.name", "")
            .toLowerCase(java.util.Locale.ROOT);
        String arch = System.getProperty("os.arch", "")
            .toLowerCase(java.util.Locale.ROOT);
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        if (!x64) return null;
        if (os.startsWith("windows")) return "windows";
        if (os.startsWith("linux")) return "linux";
        return null;
    }

    public static String libraryName() {
        return "windows".equals(platform()) ? "nhupscale_native.dll" : "libnhupscale_native.so";
    }

    /** File name NGX looks for (the version must match the SDK the bridge was built with). */
    public static String dlssLibraryName() {
        return "windows".equals(platform()) ? "nvngx_dlss.dll" : "libnvidia-ngx-dlss.so.310.9.16";
    }

    /** Extracts and loads the native library once. Returns the folder it was extracted to. */
    public static synchronized File load(File gameDir) throws Exception {
        if (loaded) return directory;
        String platform = platform();
        if (platform == null) {
            throw new IllegalStateException(
                "the DLSS bridge supports Windows x64 and Linux x86_64 only (this is " + System.getProperty("os.name")
                    + " "
                    + System.getProperty("os.arch")
                    + ")");
        }
        String res = "/natives/" + platform + "-x86_64/";
        String[] files = { libraryName(), "rel/" + dlssLibraryName(), "dev/" + dlssLibraryName(), FFX_LIBRARY,
            FSR_LOADER, FSR_UPSCALER, LINUX_FSR4, LINUX_FSR4_FG, LINUX_FSR3 };
        long tag = 0;
        try (InputStream in = NativeBridge.class.getResourceAsStream(res + files[0])) {
            if (in == null) throw new IllegalStateException(
                files[0] + " is not in this jar (built without " + platform + " support)");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0;) {
                for (int i = 0; i < n; i++) tag = tag * 31 + buf[i];
            }
        }
        directory = new File(gameDir, "nhupscale/natives/" + Long.toHexString(tag));
        Files.createDirectories(directory.toPath());
        for (String name : files) {
            File out = new File(directory, name);
            if (out.isFile()) continue;
            try (InputStream in = NativeBridge.class.getResourceAsStream(res + name)) {
                if (in == null) continue; // NVIDIA's library is optional (share builds leave it out)
                Files.createDirectories(
                    out.getParentFile()
                        .toPath());
                File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
                Files.copy(in, tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
                Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.ATOMIC_MOVE);
            }
        }
        System.load(new File(directory, files[0]).getAbsolutePath());
        loaded = true;
        return directory;
    }

    /**
     * Folder NGX should search for the DLSS library: the bundled release (or dev) copy, else the
     * player's own copy in {@code <game dir>/nhupscale/dlss/}. Null if there is none.
     */
    public static File dlssFolder(File gameDir, boolean dev) {
        File bundled = new File(directory, dev ? "dev" : "rel");
        if (new File(bundled, dlssLibraryName()).isFile()) return bundled;
        File own = new File(gameDir, "nhupscale/dlss");
        if (new File(own, dlssLibraryName()).isFile()) return own;
        return null;
    }

    /** AMD FidelityFX (FSR 3.1 frame generation), Windows only; optional. */
    public static final String FFX_LIBRARY = "amd_fidelityfx_vk.dll";

    /**
     * AMD FSR SDK 2.4 upscaling (Windows): the loader and the upscaler DLL it looks up next to itself (MIT, signed).
     * In their own folder so nothing else named like them is picked up.
     */
    public static final String FSR_LOADER = "fsr/amd_fidelityfx_loader_vk.dll",
        FSR_UPSCALER = "fsr/amd_fidelityfx_upscaler_vk.dll";

    /**
     * Linux: the bundled FSR 4 provider (fsr4-vk, built from source, GPL-3.0; speaks the SDK 2.4 ffx API) and its frame
     * generation library (bundled, not used yet), and our own FSR 3.1 build of AMD's FidelityFX SDK 1.1.4 source (MIT,
     * SDK 1.1 ffx API). Each is optional: a jar may have none of them.
     */
    public static final String LINUX_FSR4 = "fsr/amd_fidelityfx_upscaler_vk.so",
        LINUX_FSR4_FG = "fsr/amd_fidelityfx_framegeneration_vk.so", LINUX_FSR3 = "fsr3/libnhupscale_fsr3.so";

    /** The extracted FSR loader (with the upscaler DLL beside it), or null if this jar has none. */
    public static File fsrLoader() {
        if (directory == null) return null;
        File loader = new File(directory, FSR_LOADER), upscaler = new File(directory, FSR_UPSCALER);
        return loader.isFile() && upscaler.isFile() ? loader : null;
    }

    /** An extracted file of this jar's natives (e.g. {@link #LINUX_FSR3}), or null if the jar has none. */
    public static File extracted(String name) {
        File f = directory == null ? null : new File(directory, name);
        return f != null && f.isFile() ? f : null;
    }

    /** The extracted FidelityFX library, or null if this jar has none. */
    public static File ffxLibrary() {
        File f = directory == null ? null : new File(directory, FFX_LIBRARY);
        return f != null && f.isFile() ? f : null;
    }

    public static native long create(String dataPath);

    public static native String error(long context);

    public static native String info(long context);

    public static native String ngxStatus(long context);

    public static native boolean resize(long context, int renderWidth, int renderHeight, int outputWidth,
        int outputHeight);

    /** 0..3 shared textures (color, depth, motion, output), 4 prepare FBO, 5 output FBO. */
    public static native int glObject(long context, int which);

    public static native boolean debugRoundTrip(long context, float r, float g, float b, float a);

    public static native long frames(long context);

    /** NGX render size for an output size and quality; (w << 32) | h, or 0 on failure. */
    public static native long optimalRenderSize(long context, int outputWidth, int outputHeight, int quality);

    /**
     * Everything NGX_DLSS_GET_OPTIMAL_SETTINGS answers for one tier: out (7 ints) = optimal w, h, max w, h, min w, h,
     * sharpness * 1000. [min, max] is the render-size range the tier accepts at evaluate. Returns the NGX result
     * (1 = success).
     */
    public static native int dlssRange(long context, int outputWidth, int outputHeight, int quality, int[] out);

    /** Times the native evaluate had to move the render subrect into the created tier's range (should stay 0). */
    public static native long dlssSubrectClamps(long context);

    /**
     * quality: NVSDK_NGX_PerfQuality_Value (0 MaxPerf, 1 Balanced, 2 MaxQuality, 3 UltraPerf, 5 DLAA); preset 11 = K.
     */
    public static native boolean createDlss(long context, int quality, int preset);

    /**
     * curW/curH = InRenderSubrectDimensions (dynamic resolution): the rectangle at the origin of the max-size
     * input images that holds this frame's render. Equal to the resize() render size when not scaling dynamically.
     */
    public static native boolean evaluate(long context, float jitterX, float jitterY, float frameMs, boolean reset,
        int curW, int curH);

    public static native void destroy(long context);

    // ---- AMD FSR upscaler backend (Windows, FSR SDK 2.4)

    /** Before create(): give the next context Vulkan 1.3 and the optional features the FSR upscaler may use. */
    public static native void upscalerSupport(boolean on);

    /** PCI vendor id of the Vulkan device (0x10DE NVIDIA, 0x1002 AMD, 0x8086 Intel). */
    public static native int vendorId(long context);

    public static native boolean fsrLoad(long context, String libraryPath, boolean legacyApi);

    /** Unloads the FSR library (and its context) so another one can be tried. */
    public static native void fsrUnload(long context);

    /** Load status, offered versions and (after createFsr) the chosen provider and hardware path. */
    public static native String fsrStatus(long context);

    /** Errors / warnings from FSR's runtime since the last call. */
    public static native String fsrMessages(long context);

    /**
     * flags: 1 infinite-far depth, 2 debug view allowed, 4 debug checking, 8 dynamic resolution. version: "" = auto.
     */
    public static native boolean createFsr(long context, int flags, String version);

    public static native void destroyFsr(long context);

    /** quality: 0 NativeAA, 1 Quality, 2 Balanced, 3 Performance, 4 Ultra Performance. (w << 32) | h or 0. */
    public static native long fsrRenderSize(long context, int outputWidth, int outputHeight, int quality);

    /**
     * values (12): jitterX, jitterY, frameMs, reset, curW, curH, near, far, fovY, sharpness (<0 off), flags (1 debug
     * view), motion-vector scale.
     */
    public static native boolean evaluateFsr(long context, float[] values);

    // ---- presentation through a Vulkan swapchain (Windows), optionally AMD FSR 3.1 frame generation

    /** Before create(): give the next context the Vulkan swapchain extensions and extra queues (presentation). */
    public static native void presentSupport(boolean on);

    public static native long generatedCount(long context);

    public static native String presentTimings(long context);

    /**
     * FSR swapchain pacing tuning (safety margin ms, variance factor, hybrid spin, spin time, wait on fence object).
     */
    public static native void presentTuning(long context, float safetyMs, float variance, boolean hybridSpin,
        int spinTime, boolean waitObject);

    /** Threaded-presentation per-frame trace: true starts (clears), false stops and returns CSV. */
    public static native String presentTrace(long context, boolean on);

    public static native void presentCaptureRequest(long context, int which);

    public static native byte[] presentCaptureFetch(long context);

    public static native boolean presentInit(long context, String ffxDllPath);

    public static native boolean captureHudless(long context, int srcFbo, int width, int height);

    /**
     * flags: 1 vsync, 2 FSR swapchain, 4 generate, 8 debug mirror, 16 reset, 32 child window, 64 FSR debug view, 128
     * FSR debug lines, 256 infinite-far depth. camera: 20 floats (see FrameGen).
     */
    public static native boolean present(long context, int srcFbo, int width, int height, int flags, float[] camera);

    public static native long presentCount(long context);

    public static native String presentStatus(long context);

    public static native void presentShutdown(long context);
}
