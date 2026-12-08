package dev.whalestorm.nhupscale.bridge;

import java.io.File;
import java.lang.reflect.Field;

import net.minecraft.client.Minecraft;
import net.minecraft.client.shader.Framebuffer;

import dev.whalestorm.nhupscale.ChatWarn;
import dev.whalestorm.nhupscale.DhCompat;
import dev.whalestorm.nhupscale.FrameState;
import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * Presentation through a Vulkan swapchain on the game window, optionally AMD FSR 3.1's frame-generation swapchain
 * (Windows only).
 *
 * <p>
 * OpenGL still draws everything. At the end of the frame (Minecraft.func_147120_f = Display.update) the finished
 * back buffer (world + HUD) is copied into a shared image and shown by Vulkan; lwjgl3ify's SDL_GL_SwapWindow is
 * skipped for that one call by clearing its Display.hasGLContext flag (event pumping and resize handling still run).
 * With frame generation, the HUD-less DLSS output (captured right after the world), DLSS's depth and motion vectors
 * and the camera are handed to FSR, which inserts a generated frame between real ones.
 *
 * <p>
 * Both options off (the default): nothing here runs, GL presents as before, and the Vulkan device is created
 * without the presentation extras.
 */
public final class FrameGen {

    private static boolean started, failed, suppressed, hudlessThisFrame, resetThisFrame;
    private static long startedContext;
    private static long lastPresentNs;
    private static final float[] cam = new float[20];
    private static Field hasGlContext;
    private static boolean reflectionFailed;
    public static String status = "off";
    /**
     * Why frame generation is greyed out in Performance+ (null = usable). Measured 2026-12-01 (RTX 3070, 3440x1440,
     * 120 Hz, fg-perf boots b1-b3): the Vulkan swapchain (child window or popup, any present mode) is paced at the
     * refresh rate, so with 2x generation the game runs at refresh/2 (60 real FPS) instead of ~175-200, and generation
     * adds ~3.8 ms GPU per real frame. Still selectable in nhupscale.cfg (frameGeneration=true).
     */
    public static final String KNOWN_ISSUE = "the frame-generation picture can only be shown 120 times a second on "
        + "this screen, so it only helps while the game runs below 60 FPS (measured: 50 -> 100 FPS). Above that it would "
        + "halve the real frame rate, so it switches itself off (measured: 150 FPS stays 150). In normal play here the game "
        + "runs well above 60, so it does nothing useful. To try it anyway: frameGeneration=true in config/nhupscale.cfg.";

    // stats (logged every 5 s while presenting)
    private static long statNs, statFrames, statPresents, statGenerated, frames, presentNsSum, presentNsMax;
    /** Real frames presented through Vulkan / frames with frame-generation inputs, since start. */
    public static long presentedFrames, generatedInputs;
    /** Last stats window: real frames per second, frames on screen per second (real + generated). */
    public static volatile double realFps, displayedFps, generatedFps;

    private FrameGen() {}

    /** Presentation through Vulkan is wanted (frame generation or the debug option). */
    public static boolean wanted() {
        return dev.whalestorm.nhupscale.Features.frameGen
            && (UpscaleConfig.frameGeneration || UpscaleConfig.vulkanPresent || UpscaleConfig.fsrSwapchain);
    }

    /**
     * The per-frame hooks (present, after-world capture) have anything to do: presentation is wanted (feature on and
     * frame generation / a Vulkan presentation option set), a presenter is still running and must be stopped, or the
     * FgTest driver is armed. False = the hooks return at their first line (the default: frame generation off).
     */
    public static boolean hookNeeded() {
        return started || wanted() || (dev.whalestorm.nhupscale.Features.frameGen && FgTest.armed());
    }

    /** Feature switched off (render thread, between frames): stop the presenter now; OpenGL presents again. */
    public static void featureOff() {
        if (started) contextGone();
        hudlessThisFrame = false;
        resetThisFrame = false;
    }

    private static boolean windows() {
        return "windows".equals(NativeBridge.platform());
    }

    /** The bridge context is about to be destroyed (restart, shutdown): drop the presenter first. */
    static void contextGone() {
        if (started && startedContext != 0) {
            try {
                NativeBridge.presentShutdown(startedContext);
            } catch (Throwable t) {
                NHUpscale.LOG.error("FrameGen: shutdown failed", t);
            }
            NHUpscale.LOG.info("FrameGen: presenter stopped (bridge context closing); OpenGL presents again");
        }
        started = false;
        startedContext = 0;
        status = "off";
        resetInputWatch();
        // The last presenter window's numbers are not current any more (QA2 FC2-dlssfail-fg: 40/80 kept after FG off).
        realFps = displayedFps = generatedFps = 0;
    }

    /** The game is closing: stop presenting and free the Vulkan context it lived in (process exit hangs otherwise). */
    public static void gameClosing() {
        if (!started && !VulkanBridge.presentSupport) return; // presentation never used: the old path, unchanged
        long t0 = System.nanoTime();
        try {
            contextGone();
            VulkanBridge.shutdown();
        } catch (Throwable t) {
            NHUpscale.LOG.error("FrameGen: shutdown failed", t);
        }
        NHUpscale.LOG
            .info("FrameGen: presenter and Vulkan bridge closed for exit in {} ms", (System.nanoTime() - t0) / 1000000);
    }

    /** Settings changed (menu): a failed presenter may try again. */
    public static void settingsChanged() {
        failed = false;
    }

    /**
     * Right after the world (and its upscale) is in the main framebuffer, before the HUD. Captures the HUD-less
     * image and this frame's camera for frame generation.
     */
    public static void afterWorld(Minecraft mc) {
        hudlessThisFrame = false;
        if (started && UpscaleConfig.fgEarlyFlush) org.lwjgl.opengl.GL11.glFlush();
        if (!started || failed || !UpscaleConfig.frameGeneration || !Dlss.evaluatedThisFrame()) return;
        try {
            Framebuffer main = mc.getFramebuffer();
            int w = main.framebufferWidth, h = main.framebufferHeight;
            if (w != mc.displayWidth || h != mc.displayHeight) return;
            if (!NativeBridge.captureHudless(startedContext, main.framebufferObject, w, h)) {
                NHUpscale.LOG.warn("FrameGen: HUD-less capture failed: {}", NativeBridge.error(startedContext));
                return;
            }
            fillCamera();
            resetThisFrame = FrameState.reset;
            hudlessThisFrame = true;
        } catch (Throwable t) {
            NHUpscale.LOG.error("FrameGen: HUD-less capture", t);
        }
    }

    /**
     * cam[]: jitter (as given to DLSS), frame ms (filled later), near, far, fovY, position, up, right, forward, size.
     */
    private static void fillCamera() {
        float[] p = FrameState.projection;
        cam[0] = FrameState.jitterX * UpscaleConfig.dlssJitterSignX;
        cam[1] = FrameState.jitterY * UpscaleConfig.dlssJitterSignY;
        if (DhCompat.installed()) {
            // DLSS depth with DH installed: 1 - 0.2 / distance (infinite far plane, near 0.2), see motion.fsh.
            cam[3] = 0.2f;
            cam[4] = 1.0e6f;
        } else {
            // GL perspective: m10 = -(f+n)/(f-n), m14 = -2fn/(f-n).
            cam[3] = p[14] / (p[10] - 1f);
            cam[4] = p[14] / (p[10] + 1f);
        }
        cam[5] = (float) (2.0 * Math.atan(1.0 / p[5]));
        float[] inv = FrameState.invert(FrameState.modelView);
        // Minecraft draws camera-relative: world position = interpolated entity position + view translation.
        cam[6] = (float) (FrameState.cameraX() + inv[12]);
        cam[7] = (float) (FrameState.cameraY() + inv[13]);
        cam[8] = (float) (FrameState.cameraZ() + inv[14]);
        normalize(inv, 4, cam, 9); // up = column 1
        normalize(inv, 0, cam, 12); // right = column 0
        normalize(inv, 8, cam, 15); // back = column 2 -> forward = -back
        cam[15] = -cam[15];
        cam[16] = -cam[16];
        cam[17] = -cam[17];
        cam[18] = Dlss.lastCurW;
        cam[19] = Dlss.lastCurH;
    }

    private static void normalize(float[] m, int col, float[] out, int at) {
        float x = m[col], y = m[col + 1], z = m[col + 2];
        float l = (float) Math.sqrt(x * x + y * y + z * z);
        if (l < 1e-6f) l = 1f;
        out[at] = x / l;
        out[at + 1] = y / l;
        out[at + 2] = z / l;
    }

    /**
     * HEAD of Minecraft.func_147120_f (Display.update + resize check). Presents the back buffer through Vulkan; on
     * success the GL swap of this update is skipped.
     */
    public static void beforeDisplayUpdate(Minecraft mc) {
        FgTest.frame(mc);
        totalFrames++;
        long presentedBefore = presentedFrames;
        try {
            beforeDisplayUpdate0(mc);
        } finally {
            if (presentedFrames == presentedBefore) {
                shownTotal++; // shown by OpenGL (or nothing new presented through Vulkan)
                lastPresentCount = -1;
            } else if (startedContext != 0) {
                long pc = NativeBridge.presentCount(startedContext);
                shownTotal += lastPresentCount < 0 || pc < lastPresentCount ? 1 : pc - lastPresentCount;
                lastPresentCount = pc;
            }
        }
    }

    private static long totalFrames, shownTotal, lastPresentCount = -1;
    /** CPU ms spent in the last present call (0 when OpenGL presented). */
    public static double lastPresentCallMs;

    /** Frames rendered by the game (every Display.update). */
    public static long realFrames() {
        return totalFrames;
    }

    /** Frames shown: Vulkan/FSR presents (real + generated) while presenting through Vulkan, else one per GL swap. */
    public static long shownFrames() {
        return shownTotal;
    }

    public static boolean gateIsOn() {
        return gateOn;
    }

    /** Test: native presentation timings since the last call ("n/a" when not presenting). */
    static String timings() {
        return started && startedContext != 0 ? NativeBridge.presentTimings(startedContext) : "n/a";
    }

    /** Test: start (true) or stop and return (false) the threaded-presentation per-frame trace. */
    static String trace(boolean on) {
        return started && startedContext != 0 ? NativeBridge.presentTrace(startedContext, on) : "";
    }

    /** Test: read back the next presented frame (and HUD-less image) to screenshots/nhfg-<label>-*.png. */
    public static void requestCapture(String label) {
        if (!started || startedContext == 0 || captureLabel != null) return;
        captureLabel = label;
        captureWait = 0;
        NativeBridge.presentCaptureRequest(startedContext, UpscaleConfig.frameGeneration ? 2 : 1);
    }

    private static void beforeDisplayUpdate0(Minecraft mc) {
        lastPresentCallMs = 0;
        suppressed = false;
        boolean want = wanted() && windows() && !failed;
        // Gate closed: OpenGL presents (the FSR swapchain would still cap real frames at the refresh rate, measured
        // 120 vs ~190 FPS), and the gate measures the game's real rate there. Debug presentation options keep Vulkan.
        if (want && UpscaleConfig.frameGeneration
            && UpscaleConfig.fgGate
            && !UpscaleConfig.vulkanPresent
            && !UpscaleConfig.fsrSwapchain
            && mc.theWorld != null
            && !gateOpen(System.nanoTime(), mc.gameSettings.enableVsync)) want = false;
        if (!want) {
            if (started) {
                long ctx = startedContext;
                contextGone();
                // The device keeps its presentation extras until the next game start (restarting the bridge here
                // stalled
                // ~12 s: new device, NGX, DLSS feature). A game started with frame generation off never gets them.
            }
            return;
        }
        try {
            long ctx = VulkanBridge.context(mc);
            if (ctx == 0) return;
            if (!VulkanBridge.presentSupport) {
                // Turned on while the bridge already ran without the presentation extras: start it again with them.
                NHUpscale.LOG.info("FrameGen: restarting the Vulkan bridge with presentation support");
                VulkanBridge.restart(mc);
                return;
            }
            if (!started || startedContext != ctx) {
                File ffx = NativeBridge.ffxLibrary();
                if (!NativeBridge.presentInit(ctx, ffx == null ? "" : ffx.getAbsolutePath())) {
                    fail("presentInit: " + NativeBridge.error(ctx));
                    return;
                }
                started = true;
                startedContext = ctx;
                statNs = 0;
                resetInputWatch();
                NHUpscale.LOG.info(
                    "FrameGen: presenter ready (FidelityFX library {}, bridge {})",
                    ffx == null ? "MISSING" : ffx,
                    NativeBridge.info(ctx));
            }
            int w = mc.displayWidth, h = mc.displayHeight;
            if (w < 1 || h < 1) return;
            boolean fg = UpscaleConfig.frameGeneration;
            long now = System.nanoTime();
            int flags = (mc.gameSettings.enableVsync ? 1 : 0) | (fg || UpscaleConfig.fsrSwapchain ? 2 : 0)
                | (fg && hudlessThisFrame && (!UpscaleConfig.fgGate || gateOn) ? 4 : 0)
                | (UpscaleConfig.presentMirror ? 8 : 0)
                | (resetThisFrame ? 16 : 0)
                | (UpscaleConfig.presentOnGameWindow ? 32 : 0)
                | (UpscaleConfig.fgDebugView ? 64 : 0)
                | (UpscaleConfig.fgDebugLines ? 128 : 0)
                | (DhCompat.installed() ? 256 : 0)
                | ((UpscaleConfig.presentMode & 3) << 9)
                | (UpscaleConfig.fgAsync ? 2048 : 0)
                | (UpscaleConfig.fgOnlyGenerated ? 4096 : 0)
                | ((UpscaleConfig.fgImages & 7) << 13)
                | (UpscaleConfig.fgThreaded ? 65536 : 0)
                | ((UpscaleConfig.fgQueueDepth & 7) << 17)
                | (UpscaleConfig.fgComputeQueue ? 1 << 20 : 0)
                | (UpscaleConfig.fgPopup ? 1 << 21 : 0);
            NativeBridge
                .presentTuning(ctx, UpscaleConfig.fgPaceSafetyMs, UpscaleConfig.fgPaceVariance, false, 2, false);
            cam[2] = lastPresentNs == 0 ? 16.7f : Math.min(250f, (now - lastPresentNs) / 1e6f);
            lastPresentNs = now;
            boolean generate = (flags & 4) != 0;
            hudlessThisFrame = false;
            resetThisFrame = false;
            long t0 = System.nanoTime();
            boolean presented = NativeBridge.present(ctx, 0, w, h, flags, cam);
            long dt = System.nanoTime() - t0;
            presentNsSum += dt;
            presentNsMax = Math.max(presentNsMax, dt);
            lastPresentCallMs = dt / 1e6;
            gatePresentMs = lastPresentCallMs; // read by the next frame's gate (lastPresentCallMs is reset first)
            if (!presented) {
                String err = NativeBridge.error(ctx);
                if (err.contains("zero size")) {
                    suppressed = suppressSwap(); // minimised: nothing to show, nothing to swap
                    return;
                }
                fail("present: " + err);
                return;
            }
            suppressed = suppressSwap();
            presentedFrames++;
            if (generate) generatedInputs++;
            String st = NativeBridge.presentStatus(ctx);
            if (!st.equals(status)) {
                status = st;
                NHUpscale.LOG.info("FrameGen: {}", st);
            }
            stats(ctx, now);
            checkInputs(mc, ctx, fg, now);
            capture(mc, ctx);
        } catch (Throwable t) {
            NHUpscale.LOG.error("FrameGen exception", t);
            fail(t.toString());
        }
    }

    private static long noInputSinceNs, lastGenerated = -1;

    /**
     * A presenter starts or stops: the no-input watch starts over. Without this, a watch begun in an earlier presenter
     * session (gate open for a moment, then closed, so checkInputs stopped running) kept its old start time, and the
     * next session was switched off on its FIRST frame as "3 s without inputs" (QA2 FG-CH-DLSS-lim40: presenter ready
     * and the WARN in the same second, while DLSS ran). The new presenter's counter also restarts at 0.
     */
    private static void resetInputWatch() {
        noInputSinceNs = 0;
        lastGenerated = -1;
    }

    /**
     * Frame generation needs DLSS's depth, motion vectors and HUD-less image every frame. If the upscaler does not
     * run (DLSS fell back, e.g. NGX refused a render size, or another backend is active) FSR would only present real
     * frames through its swapchain at extra cost. After 3 s in a world with no frame-generation inputs while the gate
     * is open, frame generation is turned off for this session with a log line and a chat note.
     */
    private static void checkInputs(Minecraft mc, long ctx, boolean fg, long now) {
        boolean expect = fg && mc.theWorld != null && mc.currentScreen == null && (!UpscaleConfig.fgGate || gateOn);
        long gen = NativeBridge.generatedCount(ctx);
        if (!expect || gen != lastGenerated) {
            lastGenerated = gen;
            noInputSinceNs = 0;
            return;
        }
        if (noInputSinceNs == 0) {
            noInputSinceNs = now;
            return;
        }
        if (now - noInputSinceNs < 3_000_000_000L) return;
        noInputSinceNs = 0;
        String why = "no frame-generation inputs for 3 s (upscaler " + UpscaleConfig.upscaler
            + ", DLSS evaluated this frame="
            + Dlss.evaluatedThisFrame()
            + ", backend "
            + (Backends.isFsr() ? "FSR" : "DLSS")
            + ")";
        NHUpscale.LOG
            .warn("FrameGen: {} - frame generation turned off (the upscaler is not producing depth/motion)", why);
        ChatWarn.warn("framegen.noinputs", "Frame generation turned off: " + noInputsReason() + ".");
        UpscaleConfig.frameGeneration = false; // runtime only; the saved setting is untouched
    }

    /**
     * Why frame generation had nothing to work from, in the player's words. It used to say "DLSS is not running"
     * whatever the cause, also with the FSR backend running (QA2 FG-CH-FSRbackend).
     */
    static String noInputsReason() {
        String backend = Backends.isFsr() ? "FSR" : "DLSS";
        if (UpscaleConfig.upscaler != UpscaleConfig.Upscaler.DLSS)
            return "it needs the DLSS/FSR upscaler, and the upscaler is set to " + UpscaleConfig.upscaler;
        if (!Dlss.active()) return backend + " is not running (" + Dlss.status + ")";
        if (!Dlss.evaluatedThisFrame()) return backend + " did not produce a frame (" + Dlss.status + ")";
        return backend + " runs, but its frames did not reach frame generation";
    }

    private static String captureLabel;
    private static int captureWait;

    /**
     * Evidence capture that no window can cover: when {@code <game>/nhupscale/capture.req} appears (content = label),
     * the next presented image (exactly what goes to the swapchain / FSR, world + HUD) and, with frame generation,
     * the HUD-less image are read back and written to {@code screenshots/nhfg-<label>-presented.png} / -hudless.png.
     */
    private static void capture(Minecraft mc, long ctx) {
        try {
            if (captureLabel != null) {
                byte[] d = NativeBridge.presentCaptureFetch(ctx);
                if (d == null) {
                    if (++captureWait > 30) {
                        NHUpscale.LOG.warn("NHFG capture {}: no pixels after 30 frames", captureLabel);
                        captureLabel = null;
                    }
                    return;
                }
                java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(d)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                int w = b.getInt(0), h = b.getInt(4), n = b.getInt(8);
                File dir = new File(mc.mcDataDir, "screenshots");
                dir.mkdirs();
                for (int k = 0; k < n; k++) {
                    java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(
                        w,
                        h,
                        java.awt.image.BufferedImage.TYPE_INT_RGB);
                    int base = 12 + k * w * h * 4;
                    int[] row = new int[w];
                    for (int y = 0; y < h; y++) {
                        for (int x = 0; x < w; x++) {
                            int i = base + (y * w + x) * 4;
                            row[x] = ((d[i] & 255) << 16) | ((d[i + 1] & 255) << 8) | (d[i + 2] & 255);
                        }
                        img.setRGB(0, y, w, 1, row, 0, w);
                    }
                    File out = new File(dir, "nhfg-" + captureLabel + (k == 0 ? "-presented" : "-hudless") + ".png");
                    javax.imageio.ImageIO.write(img, "png", out);
                    NHUpscale.LOG.info("NHFG capture: wrote {} ({}x{}) mode={}", out, w, h, status);
                }
                captureLabel = null;
                return;
            }
            if (frames % 20 != 0) return;
            File req = new File(mc.mcDataDir, "nhupscale/capture.req");
            if (!req.isFile()) return;
            String label = new String(java.nio.file.Files.readAllBytes(req.toPath()), "UTF-8").trim()
                .replaceAll("[^A-Za-z0-9_.-]", "_");
            req.delete();
            captureLabel = label.isEmpty() ? "capture" : label;
            captureWait = 0;
            NativeBridge.presentCaptureRequest(ctx, UpscaleConfig.frameGeneration ? 2 : 1);
        } catch (Throwable t) {
            NHUpscale.LOG.error("NHFG capture failed", t);
            captureLabel = null;
        }
    }

    private static double emaMs, waitEmaMs, gatePresentMs;
    private static long gateLastNs;
    private static boolean gateOn = true;
    private static long gateCondSinceNs, gateSwitchNs;
    private static int refreshHz;
    /** Real FPS the gate last measured (EMA of frame intervals). */
    public static volatile double gateBaseFps;

    /**
     * fgGate: generate only while it shows more frames without costing real ones. Both inputs are measured:
     * <ul>
     * <li>Gate off (real frames only): the real frame rate. Generation turns on when it is below refresh/2 / 0.9 * 0.95
     * (with 2x generation the screen can show at most refresh frames, so the real rate becomes at most refresh/2;
     * below this threshold that loses at most ~10%).</li>
     * <li>Gate on: the time the game waits for presentation per frame. When the display, not the game, sets the pace
     * (wait above 3 ms per frame and real FPS at refresh/2), generation is costing real frames: it turns off.</li>
     * </ul>
     * Each condition must hold 2 s; no switch within 3 s of the last one. (Measured 2026-12-01: the earlier
     * CPU+GPU-time estimate read ~60 FPS while the game alone ran 194, so the gate never turned off.)
     */
    private static boolean gateOpen(long now, boolean vsync) {
        if (gateLastNs != 0) {
            double ms = (now - gateLastNs) / 1e6;
            if (ms < 250) {
                emaMs = emaMs == 0 ? ms : emaMs * 0.95 + ms * 0.05;
                waitEmaMs = waitEmaMs * 0.95 + (started ? gatePresentMs : 0) * 0.05;
            }
        }
        gateLastNs = now;
        gateBaseFps = emaMs > 0 ? 1000.0 / emaMs : 0;
        if (!UpscaleConfig.fgGate) return true;
        if (refreshHz == 0) {
            try {
                refreshHz = org.lwjgl.opengl.Display.getDesktopDisplayMode()
                    .getFrequency();
            } catch (Throwable t) {
                refreshHz = -1;
            }
            if (refreshHz <= 0) refreshHz = 60;
            NHUpscale.LOG.info("FrameGen: gate uses display refresh {} Hz", refreshHz);
        }
        if (emaMs <= 0) return gateOn;
        double real = gateBaseFps, half = refreshHz * 0.5;
        double offEstimate = offRateEstimate(emaMs, waitEmaMs);
        boolean wantOn = gateWants(gateOn, real, waitEmaMs, offEstimate, refreshHz);
        if (wantOn == gateOn) gateCondSinceNs = 0;
        else if (gateCondSinceNs == 0) gateCondSinceNs = now;
        if (wantOn != gateOn && now - gateCondSinceNs > 2_000_000_000L && now - gateSwitchNs > 3_000_000_000L) {
            gateOn = wantOn;
            gateSwitchNs = now;
            gateCondSinceNs = 0;
            NHUpscale.LOG.info(
                "FrameGen: gate {} (real {} FPS, estimated without generation {} FPS, presentation wait {} ms/frame, refresh {} Hz, vsync {})",
                gateOn ? "ON - generating (the game is below refresh/2)"
                    : "OFF - the display caps presentation, generating would cost real frames",
                String.format("%.1f", real),
                String.format("%.1f", offEstimate),
                String.format("%.2f", waitEmaMs),
                refreshHz,
                vsync);
        }
        return gateOn;
    }

    /**
     * The real frame rate the game would reach without generation: its frame time minus the time it waits for the
     * presenter. While generating, presentation paces real frames (at most refresh/2, often lower: video clip 4b,
     * Complementary PERF uncapped, real 50-60 with a 13-15 ms wait per frame, 101 FPS with FG off), so the measured
     * real rate alone can never show that generation is not needed. A frame-rate cap's sleep is not presenter wait,
     * so a capped game keeps its low estimate and keeps generating.
     */
    static double offRateEstimate(double frameMs, double waitMs) {
        double own = frameMs - Math.max(0, waitMs);
        return own > 0.5 ? 1000.0 / own : 2000.0;
    }

    /**
     * Gate decision. On -> off: the old rule (presentation waits > 3 ms while real is already at refresh/2), OR the
     * game would run above refresh/2 by 5% over the turn-on threshold without generation (QA2 video 4b: the old rule
     * alone locked itself on, because generating holds real below refresh/2). Off -> on: real below refresh/2 / 0.9 x
     * 0.95 (unchanged). The 2 s hold and 3 s spacing in gateOpen still apply.
     */
    static boolean gateWants(boolean on, double real, double waitMs, double offEstimate, int refreshHz) {
        double half = refreshHz * 0.5, onBelow = half / 0.9 * 0.95;
        if (!on) return real < onBelow;
        boolean capped = waitMs > 3.0 && real >= half * 0.95;
        boolean wouldBeFast = waitMs > 1.0 && offEstimate > onBelow * 1.05 / 0.95;
        return !(capped || wouldBeFast);
    }

    /** RETURN of Minecraft.func_147120_f: give lwjgl3ify its GL flag back. */
    /** The GL swap was skipped this frame (afterDisplayUpdate must give Display its context flag back). */
    public static boolean swapSuppressed() {
        return suppressed;
    }

    public static void afterDisplayUpdate() {
        if (!suppressed) return;
        suppressed = false;
        try {
            hasGlContext.setBoolean(null, true);
        } catch (Throwable t) {
            NHUpscale.LOG.error("FrameGen: cannot restore Display.hasGLContext", t);
        }
    }

    private static boolean suppressSwap() {
        if (reflectionFailed) return false;
        try {
            if (hasGlContext == null) {
                Class<?> display;
                try {
                    display = Class.forName("org.lwjglx.opengl.Display");
                } catch (ClassNotFoundException e) {
                    display = Class.forName("org.lwjgl.opengl.Display");
                }
                Field f = display.getDeclaredField("hasGLContext");
                f.setAccessible(true);
                hasGlContext = f;
                NHUpscale.LOG.info("FrameGen: GL swap is skipped through {}.hasGLContext", display.getName());
            }
            hasGlContext.setBoolean(null, false);
            return true;
        } catch (Throwable t) {
            reflectionFailed = true;
            NHUpscale.LOG.error("FrameGen: cannot skip the OpenGL swap (lwjgl3ify changed?)", t);
            fail("cannot skip the OpenGL swap: " + t);
            return false;
        }
    }

    private static void stats(long ctx, long now) {
        frames++;
        if (statNs == 0) {
            statNs = now;
            statFrames = frames;
            statPresents = NativeBridge.presentCount(ctx);
            statGenerated = generatedInputs;
            return;
        }
        double s = (now - statNs) / 1e9;
        if (s < 5.0) return;
        long presents = NativeBridge.presentCount(ctx);
        realFps = (frames - statFrames) / s;
        displayedFps = (presents - statPresents) / s;
        generatedFps = (generatedInputs - statGenerated) / s;
        NHUpscale.LOG.info(
            "NHFG stats: realFps={} displayedFps={} fgInputsPerSec={} presentCallMs avg={} max={} [{}] presented={} fgInputs={} dlssRender={}x{} mode={}",
            String.format("%.1f", realFps),
            String.format("%.1f", displayedFps),
            String.format("%.1f", generatedFps),
            String.format("%.2f", presentNsSum / 1e6 / Math.max(1, frames - statFrames)),
            String.format("%.2f", presentNsMax / 1e6),
            FgTest.ownsTimings() ? "phase-timed" : NativeBridge.presentTimings(ctx),
            presentedFrames,
            generatedInputs,
            Dlss.lastCurW,
            Dlss.lastCurH,
            status);
        statNs = now;
        statFrames = frames;
        statPresents = presents;
        presentNsSum = 0;
        presentNsMax = 0;
        statGenerated = generatedInputs;
    }

    private static void fail(String why) {
        failed = true;
        status = "FAILED: " + why;
        realFps = displayedFps = generatedFps = 0;
        NHUpscale.LOG.error("NH Upscale: Vulkan presentation / frame generation off: {}", why);
        ChatWarn.warn(
            "framegen.fail",
            "Frame generation turned off: " + why + ". The game shows its frames through OpenGL as before.");
        long ctx = startedContext;
        if (started && ctx != 0) {
            try {
                NativeBridge.presentShutdown(ctx);
            } catch (Throwable t) {
                NHUpscale.LOG.error("FrameGen: shutdown failed", t);
            }
        }
        started = false;
        startedContext = 0;
    }
}
