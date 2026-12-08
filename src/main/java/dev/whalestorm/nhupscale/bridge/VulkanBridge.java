package dev.whalestorm.nhupscale.bridge;

import java.io.File;

import net.minecraft.client.Minecraft;
import net.minecraft.client.shader.Framebuffer;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;

import dev.whalestorm.nhupscale.ChatWarn;
import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.Recovery;
import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * Phase 2: proves the OpenGL <-> Vulkan bridge in game, without DLSS.
 *
 * <p>
 * Each frame (after the world, before the HUD): the finished world image is copied into the shared
 * COLOR image; Vulkan clears the shared OUTPUT image to magenta and copies the left half of COLOR into
 * it; OpenGL waits for Vulkan and draws OUTPUT into a box in the upper middle of the screen. A box
 * that is half world, half magenta means data went both ways through shared memory and semaphores.
 *
 * <p>
 * All binds here go through normal LWJGL calls, which Angelica redirects through GLSM. The shared
 * objects themselves are created natively with calls that never bind anything.
 */
public final class VulkanBridge {

    private static long context;
    /** The current context was created with presentation support (FrameGen). */
    static boolean presentSupport;
    /** The current context was created for the FSR backend (Vulkan 1.3 + extra features). */
    static boolean upscalerSupport;
    private static boolean failed;
    private static int width = -1, height = -1;
    private static int prepareFbo, outputFbo;
    public static long bridgedFrames;
    /** Set by the self-test: read back box pixels (before HUD/menus draw) on the next bridged frame. */
    public static volatile boolean probeRequested;
    /** RGB of the box's right half (should be magenta) and left half (world), -1 until probed. */
    public static volatile int probeRight = -1, probeLeft = -1;
    private static final java.nio.ByteBuffer PIXEL = org.lwjgl.BufferUtils.createByteBuffer(16);
    public static String status = "not started";
    /** A few words on why the bridge is off (for the Performance+ status), null while it runs or before it starts. */
    public static String shortReason;
    /**
     * Plain-language reason DLSS itself can't run although the bridge works (no NVIDIA library, GPU or
     * driver without DLSS), or null. Set when the context starts.
     */
    private static String dlssProblem;
    private static boolean dlssProblemFixable;

    private VulkanBridge() {}

    /** The native context for other users of the bridge (DLSS); starts it if needed. 0 if unavailable. */
    public static long context(Minecraft mc) {
        if (failed) return 0;
        try {
            if (context == 0 && !start(mc)) return 0;
        } catch (Throwable t) {
            NHUpscale.LOG.error("Vulkan bridge: start failed", t);
            failThrowable(t);
            return 0;
        }
        return context;
    }

    public static String dlssProblem() {
        return dlssProblem;
    }

    /** True when {@link #dlssProblem()} is something the player can fix while playing (the missing NVIDIA file). */
    public static boolean dlssProblemFixable() {
        return dlssProblemFixable;
    }

    /** Someone else (DLSS) resized the shared images: the debug box must re-check its size. */
    public static void forgetSize() {
        width = height = -1;
    }

    public static boolean failed() {
        return failed;
    }

    /** Called right after the world (and the upscale) is drawn into the main framebuffer. */
    public static void debugFrame(Minecraft mc) {
        if (failed) return;
        try {
            if (context == 0 && !start(mc)) return;
            Framebuffer main = mc.getFramebuffer();
            int w = main.framebufferWidth, h = main.framebufferHeight;
            if (w < 64 || h < 32) return; // minimised
            // The upscaler front end (DLSS / FSR) owns the shared images while it has a feature on them: re-creating
            // them here destroyed that feature every frame ("DLSS disabled: evaluate: ", QA2 DBG-debugBridge). Use
            // its images as they are; the world is scaled into COLOR, the box shows OUTPUT's render-size corner.
            int[] owned = Dlss.sharedImageSizes();
            int colorW = w, colorH = h;
            if (owned != null) {
                colorW = owned[0];
                colorH = owned[1];
                int p = NativeBridge.glObject(context, 4), o = NativeBridge.glObject(context, 5);
                if (p != prepareFbo || o != outputFbo || width != -2) NHUpscale.LOG.info(
                    "Vulkan bridge: debug box uses the upscaler's shared images {}x{} -> {}x{} (not resized)",
                    owned[0],
                    owned[1],
                    owned[2],
                    owned[3]);
                prepareFbo = p;
                outputFbo = o;
                width = height = -2; // re-check the size once the upscaler lets go of the images
            } else if (w != width || h != height) {
                if (!NativeBridge.resize(context, w, h, w, h)) {
                    String err = NativeBridge.error(context);
                    fail(
                        "resize to " + w + "x" + h + " failed: " + err,
                        "The OpenGL-Vulkan bridge test could not resize its images (" + err + ").",
                        true);
                    return;
                }
                width = w;
                height = h;
                prepareFbo = NativeBridge.glObject(context, 4);
                outputFbo = NativeBridge.glObject(context, 5);
                NHUpscale.LOG.info(
                    "Vulkan bridge: shared images {}x{} (prepare FBO {}, output FBO {})",
                    w,
                    h,
                    prepareFbo,
                    outputFbo);
            }

            // 1. world image -> shared COLOR (the prepare FBO also has DEPTH and MOTION; they get a copy too).
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, main.framebufferObject);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prepareFbo);
            if (owned != null) {
                // Only COLOR: DEPTH and MOTION hold the upscaler's (and frame generation's) inputs for this frame.
                GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
                GL30.glBlitFramebuffer(0, 0, w, h, 0, 0, colorW, colorH, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR);
                java.nio.IntBuffer bufs = org.lwjgl.BufferUtils.createIntBuffer(3);
                bufs.put(GL30.GL_COLOR_ATTACHMENT0)
                    .put(GL30.GL_COLOR_ATTACHMENT0 + 1)
                    .put(GL30.GL_COLOR_ATTACHMENT0 + 2)
                    .flip();
                org.lwjgl.opengl.GL20.glDrawBuffers(bufs);
            } else {
                GL30.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
            }

            // 2. Vulkan: clear OUTPUT magenta, copy left half of COLOR into it. Semaphores both ways.
            if (!NativeBridge.debugRoundTrip(context, 1f, 0f, 1f, 1f)) {
                String err = NativeBridge.error(context);
                main.bindFramebuffer(true);
                fail("round trip failed: " + err, "The OpenGL-Vulkan bridge test failed (" + err + ").", true);
                return;
            }

            // 3. OUTPUT -> a box in the upper middle of the screen (screen x 30-60%, y 30-55% from top).
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, outputFbo);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, main.framebufferObject);
            GL30.glBlitFramebuffer(
                0,
                0,
                colorW,
                colorH,
                (int) (w * 0.30),
                (int) (h * 0.45),
                (int) (w * 0.60),
                (int) (h * 0.70),
                GL11.GL_COLOR_BUFFER_BIT,
                GL11.GL_LINEAR);
            main.bindFramebuffer(true);
            if (probeRequested) {
                // GL y is from the bottom: box spans y 45-70%. Sample at 58% (= 42% from the top).
                probeRight = readPixel((int) (w * 0.55), (int) (h * 0.58));
                probeLeft = readPixel((int) (w * 0.35), (int) (h * 0.58));
                probeRequested = false;
            }
            bridgedFrames++;
        } catch (Throwable t) {
            NHUpscale.LOG.error("Vulkan bridge exception", t);
            try {
                mc.getFramebuffer()
                    .bindFramebuffer(true);
            } catch (Throwable ignored) {}
            failThrowable(t);
        }
    }

    private static int readPixel(int x, int y) {
        PIXEL.clear();
        GL11.glReadPixels(x, y, 1, 1, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, PIXEL);
        return ((PIXEL.get(0) & 255) << 16) | ((PIXEL.get(1) & 255) << 8) | (PIXEL.get(2) & 255);
    }

    private static boolean start(Minecraft mc) throws Exception {
        File dir = NativeBridge.load(mc.mcDataDir);
        // NGX looks for nvngx_dlss.dll in this folder: the release DLL, or the development one (watermark + hotkeys).
        java.io.File ngxDir = NativeBridge.dlssFolder(mc.mcDataDir, UpscaleConfig.dlssDevDll);
        if (ngxDir == null && UpscaleConfig.dlssDevDll) {
            // The dev DLL option is on, but this build only has the release DLL (the dev one needs -PwithDevDll):
            // use that rather than telling the player a file is missing.
            java.io.File rel = NativeBridge.dlssFolder(mc.mcDataDir, false);
            if (rel != null) {
                NHUpscale.LOG.warn(
                    "Vulkan bridge: dlssDevDll is on, but this build has no NVIDIA development DLL - using {}",
                    rel);
                ChatWarn.warn(
                    "dlss.nodev",
                    "The 'NVIDIA dev DLL' option is on, but this NH Upscale build has no development DLL, so the normal DLSS DLL is used. Turn the option off (Mod Options > NH Upscale > DLSS) to hide this.");
                ngxDir = rel;
            }
        }
        String problem = null;
        if (ngxDir == null) {
            java.io.File own = new java.io.File(mc.mcDataDir, "nhupscale/dlss");
            NHUpscale.LOG.warn(
                "Vulkan bridge: no DLSS library. To use DLSS, put NVIDIA's {} into {}",
                NativeBridge.dlssLibraryName(),
                own.getAbsolutePath());
            problem = "NVIDIA's " + NativeBridge.dlssLibraryName()
                + " is missing. Put it into "
                + own.getAbsolutePath()
                + ".";
            ngxDir = dir;
        }
        // Presentation (frame generation) needs extra Vulkan extensions and queues on the device. Only asked for
        // when it is turned on, so the default device is exactly the one DLSS always used.
        boolean present = FrameGen.wanted() && "windows".equals(NativeBridge.platform());
        NativeBridge.presentSupport(present);
        presentSupport = present;
        // The FSR backend asks for Vulkan 1.3 and extra device features; DLSS gets exactly the device it always had.
        UpscalerBackend backend = Backends.current();
        upscalerSupport = backend == FsrBackend.INSTANCE;
        NativeBridge.upscalerSupport(upscalerSupport);
        context = NativeBridge.create(ngxDir.getAbsolutePath());
        NHUpscale.LOG.info(
            "Vulkan bridge: {} on {}, DLSS library folder {}",
            NativeBridge.libraryName(),
            NativeBridge.platform(),
            ngxDir);
        String err = NativeBridge.error(context);
        String info = NativeBridge.info(context);
        String ngx = NativeBridge.ngxStatus(context);
        NHUpscale.LOG.info("Vulkan bridge: {}", info);
        NHUpscale.LOG.info("Vulkan bridge: NGX: {}", ngx);
        if (!err.isEmpty()) {
            // The native side fails on the first missing GL function, before it writes the info line, so the
            // error text is checked too.
            boolean noSharing = info != null && (info.contains("memory_object=NO") || info.contains("semaphore=NO"))
                || err.contains("cannot share memory/semaphores")
                || missingSharingFunction(err);
            boolean noDsa = !noSharing
                && (info != null && info.contains("dsa=NO") || err.contains("direct state access is required")
                    || missingDsaFunction(err));
            String what = Backends.isFsr() ? "FSR" : "DLSS";
            String chat = noSharing
                ? "Your graphics driver can't share images between OpenGL and Vulkan, so " + what
                    + " can't run. A graphics driver update may help."
                : noDsa
                    ? "Your graphics driver has no OpenGL 4.5, so " + what
                        + " can't run. A graphics driver update may help."
                    : "The OpenGL-Vulkan bridge for " + what + " could not start (" + err + ").";
            shortReason = noSharing ? "driver can't share GL/Vulkan"
                : noDsa ? "driver has no OpenGL 4.5" : "bridge failed (see log)";
            fail("create failed: " + err, chat, !noSharing && !noDsa);
            NativeBridge.destroy(context);
            context = 0;
            return false;
        }
        dlssProblemFixable = problem != null; // the missing file can be added while the game runs
        if (problem == null) problem = ngxProblem(ngx);
        dlssProblem = problem;
        status = "running";
        NHUpscale.LOG.info(
            "Vulkan bridge: upscaler backend {} ({}), Vulkan vendor 0x{}",
            backend.name(),
            Backends.reason,
            Integer.toHexString(NativeBridge.vendorId(context)));
        if (upscalerSupport) FsrBackend.INSTANCE.attach(context);
        return true;
    }

    private static final String MISSING_GL = "OpenGL function missing: ";
    /** OpenGL 4.5 direct-state-access entry points the native side loads (the rest it loads are core or EXT). */
    private static final java.util.Set<String> DSA_FUNCTIONS = new java.util.HashSet<>(
        java.util.Arrays.asList(
            "glCreateTextures",
            "glTextureParameteri",
            "glCreateFramebuffers",
            "glNamedFramebufferTexture",
            "glNamedFramebufferDrawBuffers",
            "glCheckNamedFramebufferStatus"));

    /** A missing GL_EXT_memory_object / GL_EXT_semaphore (+ _win32 / _fd) function: every one of them ends in EXT. */
    private static boolean missingSharingFunction(String err) {
        return err.startsWith(MISSING_GL) && err.trim()
            .endsWith("EXT");
    }

    private static boolean missingDsaFunction(String err) {
        return err.startsWith(MISSING_GL) && DSA_FUNCTIONS.contains(
            err.substring(MISSING_GL.length())
                .trim());
    }

    /** Plain-language reason from NGX's status line, or null if NGX says DLSS is available. */
    private static String ngxProblem(String ngx) {
        if (ngx == null) return null;
        if (ngx.contains("needsNewerDriver=1"))
            return "your NVIDIA driver is too old for DLSS. Update the graphics driver.";
        if (ngx.startsWith("NGX skipped"))
            return "this is not an NVIDIA GPU, so DLSS can't run (FSR can: set backend to Auto or FSR).";
        if (ngx.contains("available=0") || ngx.startsWith("NGX init failed") || ngx.startsWith("NGX capability")) {
            return "this GPU/driver can't run DLSS (needs an NVIDIA RTX card and a recent driver).";
        }
        return null;
    }

    /** A start or frame threw: say why in plain words where we can tell. */
    private static void failThrowable(Throwable t) {
        String os = System.getProperty("os.name") + " " + System.getProperty("os.arch");
        String msg = String.valueOf(t.getMessage());
        if (NativeBridge.platform() == null) {
            shortReason = "unsupported OS";
            fail(
                t.toString(),
                "DLSS isn't available here: NH Upscale's DLSS bridge runs on Windows x64 and Linux x86_64 only (this is "
                    + os
                    + ").",
                false);
        } else if (msg.contains("is not in this jar")) {
            shortReason = "no " + NativeBridge.platform() + " bridge in this jar";
            fail(
                t.toString(),
                "DLSS and FSR 3/4 aren't available here: this NH Upscale build has no upscaling bridge (" + NativeBridge
                    .libraryName() + ") for " + os + ".",
                false);
        } else if (t instanceof UnsatisfiedLinkError) {
            shortReason = "bridge library won't load";
            fail(
                t.toString(),
                "The upscaling bridge library (" + NativeBridge.libraryName()
                    + ") could not be loaded ("
                    + ChatWarn.brief(t)
                    + ").",
                true);
        } else {
            shortReason = "bridge stopped (see log)";
            fail(t.toString(), "The OpenGL-Vulkan bridge for DLSS stopped (" + ChatWarn.brief(t) + ").", true);
        }
    }

    /**
     * @param chat      plain-language reason for chat (what happens to DLSS is added here)
     * @param retryable false when trying again can't help (OS, driver features); chat then carries the hint
     */
    private static void fail(String why, String chat, boolean retryable) {
        failed = true;
        status = "FAILED: " + why;
        NHUpscale.LOG.error("NH Upscale: Vulkan bridge disabled: {}", why);
        if (UpscaleConfig.upscaler == UpscaleConfig.Upscaler.DLSS) chat += " " + Dlss.fallbackText();
        Recovery.failed(Recovery.Part.BRIDGE, chat, retryable);
    }

    /**
     * Recovery (render thread, between frames): throw away the current context, if any, so the next use
     * starts a fresh one (which also looks for the NVIDIA library again). The native library itself stays
     * loaded (once per process). DLSS forgets its feature, which lived in the old context.
     */
    public static void restart(Minecraft mc) {
        FrameGen.contextGone();
        if (context != 0) {
            try {
                NativeBridge.destroy(context);
            } catch (Throwable t) {
                NHUpscale.LOG.error("Vulkan bridge: destroy failed", t);
            }
            context = 0;
            // The destroyed FBO ids may be handed out again: leave a live framebuffer bound through GLSM so
            // its cache never points at them.
            try {
                mc.getFramebuffer()
                    .bindFramebuffer(true);
            } catch (Throwable ignored) {}
        }
        width = height = -1;
        prepareFbo = outputFbo = 0;
        failed = false;
        shortReason = null;
        dlssProblem = null;
        dlssProblemFixable = false;
        status = "not started";
        Dlss.forgetFeature();
        NHUpscale.LOG.info("Vulkan bridge: will start again on next use");
    }

    /** A bridge context exists (the upscaler feature releases it when switched off). */
    public static boolean running() {
        return context != 0;
    }

    /** Frees everything (render thread). */
    public static void shutdown() {
        FrameGen.contextGone();
        if (context != 0) {
            NativeBridge.destroy(context);
            context = 0;
            width = height = -1;
        }
    }

    /** A context is running that was set up for the other backend (DLSS vs FSR device): it must restart. */
    public static boolean builtForOtherBackend() {
        return context != 0 && !failed && upscalerSupport != Backends.isFsr();
    }

    /** The running context, or 0 (does not start one). */
    static long currentContext() {
        return failed ? 0 : context;
    }

    public static long nativeFrames() {
        return context == 0 ? 0 : NativeBridge.frames(context);
    }

    public static String ngxStatus() {
        return context == 0 ? "no context" : NativeBridge.ngxStatus(context);
    }
}
