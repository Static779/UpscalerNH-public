package dev.whalestorm.nhupscale.bridge;

import net.minecraft.client.Minecraft;
import net.minecraft.client.shader.Framebuffer;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import dev.whalestorm.nhupscale.ChatWarn;
import dev.whalestorm.nhupscale.FrameState;
import dev.whalestorm.nhupscale.MotionVectors;
import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.Recovery;
import dev.whalestorm.nhupscale.RenderScale;
import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * The temporal upscaler front end ("DLSS" in the settings): DLSS on NVIDIA RTX cards, AMD FSR elsewhere, see
 * {@link Backends}. Per frame, after the world (and the motion-vector pass): copy color / depth / motion into the
 * shared images, let the {@link UpscalerBackend} evaluate, copy the result into the target framebuffer. Render size
 * = the source framebuffer (100% = DLAA / native AA). Any failure turns it off (Recovery may turn it back on) and the
 * caller falls back to FSR 1.
 */
public final class Dlss {

    private static boolean failed, doneThisFrame, resetNext = true, evaluatedThisFrame;
    /**
     * Good evaluations still needed before "DLSS on" is said in chat (0 = said). A feature that fails on its first
     * frames
     * (QA2 FC2-dlssfail: every retry printed "DLSS on" right before failing again) never announces itself.
     */
    private static int announceIn = -1;
    private static final int ANNOUNCE_AFTER = 30;
    private static int renderW = -1, renderH = -1, outW = -1, outH = -1;
    private static long featureKey = Long.MIN_VALUE;
    private static UpscalerBackend featureBackend;
    private static int prepareFbo, outputFbo;
    private static int program, vao, uColor, uDepth, uMotion;
    private static long lastNs;
    public static long evaluated;
    /** Upscaler features created (dynamic resolution must keep this flat). */
    public static long creates;
    /** Render rectangle of the last evaluation (dynamic resolution: a corner of the max-size inputs). */
    public static int lastCurW, lastCurH;
    public static String status = "off";

    private Dlss() {}

    /**
     * DLSS will run this frame. Not while motion vectors are off: DLSS can't run without them, and camera
     * jitter and the DLSS mip bias (both keyed on this) must not stay on while FSR 1 or nothing draws.
     */
    public static boolean active() {
        return dev.whalestorm.nhupscale.Features.temporal && UpscaleConfig.upscaler == UpscaleConfig.Upscaler.DLSS
            && !failed
            && !VulkanBridge.failed()
            && !MotionVectors.failed();
    }

    public static boolean failed() {
        return failed;
    }

    /** What the player gets while DLSS is off (RenderScale.upscale falls back to FSR 1 below 100%). */
    public static String fallbackText() {
        boolean scaled = UpscaleConfig.renderScale < 100 && !RenderScale.disabled();
        return scaled ? "Using FSR 1 instead." : "Drawing without DLSS meanwhile.";
    }

    /**
     * The bridge context is gone (or about to be replaced): forget the DLSS feature and every size cached
     * for it, so the next frame re-creates it. Render thread.
     */
    public static void forgetFeature() {
        renderW = renderH = outW = outH = -1;
        featureKey = Long.MIN_VALUE;
        featureBackend = null;
        prepareFbo = outputFbo = 0;
        DlssBackend.INSTANCE.forget();
        FsrBackend.INSTANCE.forget();
        lastNs = 0;
        resetNext = true;
    }

    /** Recovery (render thread): DLSS may run again; the feature is re-created on the next frame. */
    public static void resetFailure() {
        if (!failed) return;
        failed = false;
        forgetFeature();
        status = "retrying";
        NHUpscale.LOG.info(
            "{}: trying again",
            Backends.current()
                .name());
    }

    public static void beginFrame() {
        // The backend setting changed (DLSS <-> FSR need differently set-up Vulkan devices): start the bridge again
        // here, before anything uses it this frame. The feature is re-created on the next evaluation.
        if (UpscaleConfig.upscaler == UpscaleConfig.Upscaler.DLSS && VulkanBridge.builtForOtherBackend()) {
            NHUpscale.LOG.info(
                "Upscaler backend changed to {}: restarting the Vulkan bridge",
                Backends.current()
                    .name());
            VulkanBridge.restart(Minecraft.getMinecraft());
        }
        // A frame without a DLSS evaluation (waiting for motion vectors, a failure and its retry, minimised...)
        // breaks the history: the next evaluation starts fresh, with a normal frame time.
        if (!evaluatedThisFrame) {
            resetNext = true;
            lastNs = 0;
        }
        evaluatedThisFrame = false;
        doneThisFrame = false;
    }

    /** DLSS produced an output this frame (its depth / motion images hold this frame's data). */
    public static boolean evaluatedThisFrame() {
        return evaluatedThisFrame;
    }

    public static boolean doneThisFrame() {
        return doneThisFrame;
    }

    /**
     * The shared images were sized by this front end for its upscaler feature ({@code {renderW, renderH, outW, outH}}),
     * or null when it has none. Anything else using the bridge (the debugBridge box) must work inside these images:
     * re-creating them destroys the DLSS feature that lives on them (QA2 DBG-debugBridge: every frame with the box on
     * then failed with "evaluate: " and fell back to FSR 1).
     */
    public static int[] sharedImageSizes() {
        if (featureBackend == null || renderW <= 0 || renderH <= 0 || outW <= 0 || outH <= 0) return null;
        return new int[] { renderW, renderH, outW, outH };
    }

    /** The backend's render size for this output and render-scale preset ((w << 32) | h), 0 = plain percentage. */
    public static long optimalSize(Minecraft mc, int ow, int oh, int pct) {
        UpscalerBackend backend = Backends.current();
        // DLSS answers every scale (the size is kept inside the NGX tier's range); FSR only its preset scales.
        if (backend != DlssBackend.INSTANCE && pct != 67 && pct != 59 && pct != 58 && pct != 50 && pct != 33) return 0;
        long ctx = VulkanBridge.context(mc);
        if (ctx == 0) return 0;
        return backend.optimalSize(ctx, ow, oh, pct);
    }

    /**
     * Smallest render size the upscaler accepts for the size last returned by {@link #optimalSize} ((w << 32) | h),
     * 0 = no limit. DLSS: the NGX tier's minimum (dynamic resolution may not go below it).
     */
    public static long minSize() {
        return Backends.current() == DlssBackend.INSTANCE ? DlssBackend.INSTANCE.floor() : 0;
    }

    private static int seenMinW = Integer.MAX_VALUE, seenMaxW, seenMinH = Integer.MAX_VALUE, seenMaxH;
    private static long seenEvals;

    /**
     * Test hook (claudetest "call"): the render rectangles evaluated since the last call, the feature and its tier,
     * failures and how often the native evaluate had to fix a rectangle outside the tier range. Resets the range.
     */
    public static String rangeReport() {
        long ctx = VulkanBridge.context(Minecraft.getMinecraft());
        String r = String.format(
            "backend=%s feature=%dx%d->%dx%d tier=%s evals=%d cur=[%dx%d..%dx%d] creates=%d failed=%s nativeClamps=%d status=%s",
            Backends.current()
                .name(),
            renderW,
            renderH,
            outW,
            outH,
            featureBackend == null ? "none" : featureBackend.qualityName(renderW, outW),
            seenEvals,
            seenEvals == 0 ? 0 : seenMinW,
            seenEvals == 0 ? 0 : seenMinH,
            seenMaxW,
            seenMaxH,
            creates,
            failed,
            ctx == 0 ? -1 : NativeBridge.dlssSubrectClamps(ctx),
            status);
        seenMinW = seenMinH = Integer.MAX_VALUE;
        seenMaxW = seenMaxH = 0;
        seenEvals = 0;
        return r;
    }

    /** Returns true when DLSS wrote the target this frame. */
    public static boolean frame(Minecraft mc, Framebuffer source, Framebuffer target) {
        return frame(
            mc,
            source,
            target,
            source.framebufferWidth,
            source.framebufferHeight,
            source.framebufferWidth,
            source.framebufferHeight);
    }

    /**
     * maxW/maxH = size the feature and shared images are created for; curW/curH = the render rectangle
     * actually drawn this frame (bottom-left corner of the source; dynamic resolution moves only this).
     */
    public static boolean frame(Minecraft mc, Framebuffer source, Framebuffer target, int maxW, int maxH, int curW,
        int curH) {
        doneThisFrame = true;
        if (!active()) return false;
        if (MotionVectors.failed() || !MotionVectors.ranThisFrame() || MotionVectors.motionTexture() == 0) {
            status = "waiting for motion vectors";
            return false;
        }
        try {
            long ctx = VulkanBridge.context(mc);
            if (ctx == 0) {
                // Only happens when the bridge has just turned itself off (it said why in chat and has its own
                // retry). DLSS itself is not broken: active() is false until the bridge is back, and the bridge
                // restart makes DLSS set itself up fresh.
                status = "bridge not available: " + VulkanBridge.status;
                NHUpscale.LOG.warn("DLSS: {}", status);
                return false;
            }
            UpscalerBackend backend = Backends.current();
            int rw = maxW, rh = maxH;
            curW = Math.max(1, Math.min(curW, rw));
            curH = Math.max(1, Math.min(curH, rh));
            int ow = target.framebufferWidth, oh = target.framebufferHeight;
            if (ow < 64 || oh < 32) return false;
            long key = backend.featureKey(ctx, rw, rh, ow, oh);
            if (rw != renderW || rh != renderH
                || ow != outW
                || oh != outH
                || key != featureKey
                || backend != featureBackend) {
                if (!NativeBridge.resize(ctx, rw, rh, ow, oh)) {
                    String err = NativeBridge.error(ctx);
                    fail(
                        "shared images " + rw + "x" + rh + " -> " + ow + "x" + oh + ": " + err,
                        backend.name()
                            + " turned off: its shared images could not be created (out of graphics memory?).");
                    return false;
                }
                VulkanBridge.forgetSize();
                if (!backend.create(ctx, rw, rh, ow, oh)) {
                    String err = NativeBridge.error(ctx);
                    fail(
                        "create " + backend.name() + " (" + backend.qualityName(rw, ow) + "): " + err,
                        backend == DlssBackend.INSTANCE
                            ? "DLSS turned off: NVIDIA's DLSS could not be started (" + err + ")."
                            : "FSR turned off: AMD's FSR could not be started (" + err + ").");
                    return false;
                }
                announceIn = ANNOUNCE_AFTER;
                creates++;
                prepareFbo = NativeBridge.glObject(ctx, 4);
                outputFbo = NativeBridge.glObject(ctx, 5);
                renderW = rw;
                renderH = rh;
                outW = ow;
                outH = oh;
                featureKey = key;
                featureBackend = backend;
                resetNext = true;
                status = "running " + rw + "x" + rh + " -> " + ow + "x" + oh + " " + backend.describe(ctx);
                NHUpscale.LOG.info("{}: {}", backend.name(), status);
            }
            if (program == 0) initProgram();

            // 1. inputs -> shared images
            int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            int[] prevTex = new int[3];
            for (int i = 0; i < 3; i++) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
                prevTex[i] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            }
            boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST), blend = GL11.glIsEnabled(GL11.GL_BLEND);
            boolean alpha = GL11.glIsEnabled(GL11.GL_ALPHA_TEST), cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
            boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            boolean depthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glDepthMask(false);

            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prepareFbo);
            GL11.glViewport(0, 0, curW, curH);
            GL20.glUseProgram(program);
            GL30.glBindVertexArray(vao);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, source.framebufferTexture);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, MotionVectors.depthTextureCopy());
            GL13.glActiveTexture(GL13.GL_TEXTURE2);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, MotionVectors.motionTexture());
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

            // 2. the backend (DLSS / FSR)
            long now = System.nanoTime();
            float frameMs = lastNs == 0 ? 16.7f : (now - lastNs) / 1e6f;
            lastNs = now;
            boolean reset = resetNext || FrameState.reset;
            resetNext = false;
            dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.TEMPORAL]++;
            boolean ok = backend.evaluate(ctx, FrameState.jitterX, FrameState.jitterY, frameMs, reset, curW, curH);

            // 3. output -> target
            if (ok) {
                evaluatedThisFrame = true;
                lastCurW = curW;
                lastCurH = curH;
                if (curW < seenMinW) seenMinW = curW;
                if (curW > seenMaxW) seenMaxW = curW;
                if (curH < seenMinH) seenMinH = curH;
                if (curH > seenMaxH) seenMaxH = curH;
                seenEvals++;
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, outputFbo);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, target.framebufferObject);
                GL30.glBlitFramebuffer(0, 0, ow, oh, 0, 0, ow, oh, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
                evaluated++;
                if (announceIn > 0 && --announceIn == 0) {
                    // Once per (re)created feature, after ANNOUNCE_AFTER good frames; the key keeps window resizes from
                    // repeating it.

                    String qn = backend.qualityName(rw, ow);
                    ChatWarn.info(
                        backend.name()
                            .toLowerCase() + ".on."
                            + qn,
                        backend.name() + " on: " + rw + "x" + rh + " -> " + ow + "x" + oh + ", " + qn);
                }
            }

            for (int i = 2; i >= 0; i--) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex[i]);
            }
            GL13.glActiveTexture(prevActive);
            GL20.glUseProgram(prevProgram);
            GL30.glBindVertexArray(prevVao);
            GL11.glDepthMask(depthMask);
            set(GL11.GL_DEPTH_TEST, depth);
            set(GL11.GL_BLEND, blend);
            set(GL11.GL_ALPHA_TEST, alpha);
            set(GL11.GL_CULL_FACE, cull);
            set(GL11.GL_SCISSOR_TEST, scissor);
            target.bindFramebuffer(true);
            if (!ok) {
                String err = NativeBridge.error(ctx);
                if (err == null || err.trim()
                    .isEmpty()) err = "the native bridge gave no reason";
                fail(
                    "evaluate: " + err,
                    backend.name() + " turned off: a " + backend.name() + " frame failed (" + err + ").");
                return false;
            }
            return true;
        } catch (Throwable t) {
            NHUpscale.LOG.error("DLSS exception", t);
            target.bindFramebuffer(true);
            fail(
                t.toString(),
                Backends.current()
                    .name() + " turned off: unexpected error ("
                    + ChatWarn.brief(t)
                    + ").");
            return false;
        }
    }

    private static void initProgram() throws Exception {
        int prev = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        vao = GL30.glGenVertexArrays();
        int vert = ShaderUtil.compile(GL20.GL_VERTEX_SHADER, ShaderUtil.load("fullscreen.vsh"));
        program = ShaderUtil
            .link(vert, ShaderUtil.compile(GL20.GL_FRAGMENT_SHADER, ShaderUtil.load("dlss_prepare.fsh")));
        GL20.glUseProgram(program);
        GL20.glUniform1i(GL20.glGetUniformLocation(program, "uColor"), 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(program, "uDepth"), 1);
        GL20.glUniform1i(GL20.glGetUniformLocation(program, "uMotion"), 2);
        GL20.glUseProgram(prev);
    }

    private static void set(int cap, boolean on) {
        if (on) GL11.glEnable(cap);
        else GL11.glDisable(cap);
    }

    /**
     * @param chat plain-language reason, or null when another part already explained it in chat. When the
     *             bridge knows why DLSS can't run at all (no NVIDIA library, GPU without DLSS), that is said
     *             instead.
     */
    private static void fail(String why, String chat) {
        failed = true;
        announceIn = -1;
        status = "FAILED: " + why;
        UpscalerBackend backend = Backends.current();
        NHUpscale.LOG.error("NH Upscale: {} disabled: {}", backend.name(), why);
        String problem = backend.problem();
        if (chat != null && problem != null) chat = backend.name() + " can't start: " + problem;
        // A GPU or driver without DLSS/FSR won't change by itself: no automatic retry (a setting change still retries).
        boolean retryable = problem == null || backend.problemFixable();
        Recovery.failed(Recovery.Part.DLSS, chat == null ? null : chat + " " + fallbackText(), retryable);
    }
}
