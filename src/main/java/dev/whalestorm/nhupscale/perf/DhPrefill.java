package dev.whalestorm.nhupscale.perf;

import java.lang.reflect.Method;
import java.util.Locale;

import net.coderbot.iris.rendertarget.IRenderTargetExt;
import net.coderbot.iris.shadows.ShadowRenderingState;
import net.minecraft.client.Minecraft;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import dev.whalestorm.nhupscale.DhCompat;
import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.RenderScale;
import dev.whalestorm.nhupscale.fold.FoldModules;

/**
 * perf.dhDepthPrefill: Distant Horizons LOD overdraw.
 *
 * <p>
 * With a shader pack, DH draws its opaque LODs at the HEAD of RenderGlobal.sortAndRender(pass 0), BEFORE the real
 * terrain, into Iris's gbuffers with its own depth buffer (which knows nothing of the real terrain). The real terrain
 * then overwrites every LOD pixel it covers (it writes a superset of the LOD program's draw buffers), so all LOD
 * fragments behind real terrain were shaded for nothing.
 *
 * <p>
 * When on: the HEAD call is cancelled and the same RenderHelper.renderLods() is made at the TAIL of that
 * sortAndRender (solid + cutout terrain are in the world depth buffer by then). Right before DH's opaque LOD draw
 * (after its depth clear) a fullscreen pass writes depth 0 into the LOD depth buffer wherever the world depth holds
 * terrain, so those LOD fragments fail the depth test before shading. After the opaque pass (before DH's cleanup) the
 * same pixels are set back to 1.0 ("no LOD"), so the pack's dhDepthTex / dhDepthTex1 reads (all "min(world, LOD)
 * distance" or "== 1.0" tests) see what they saw before. Only visible change: LOD terrain that used to poke through
 * nearby real terrain no longer does.
 *
 * <p>
 * Safety: deferral needs both hooks applied, Iris overriding DH, a shader pack, no shadow pass, the program, and the
 * world depth texture the same size as Iris's DH depth. If the prefill itself fails inside the deferred call, the
 * LOD depth is cleared to 0 for that frame (no LODs for one frame, never LODs over terrain) and the feature turns
 * itself off.
 */
public final class DhPrefill {

    public static final String TAIL_MIXIN = "MixinRenderGlobal_DhPrefill", LOD_MIXIN = "MixinLodRenderer_DhPrefill",
        HEAD_MIXIN = "MixinDhRenderHelper_DhPrefill";

    private static boolean deferredPending, inDeferredCall, prefilledThisPass, failed;
    private static int dhDepthThisPass;
    private static Method renderLods;
    private static int program, uDepth, uValue, vao, sampler, fbo, fboDepth;
    private static Boolean hooksOk;
    // statistics (logged every 10 s while on)
    public static long deferredCalls, prefills, unfills, notDeferred;
    public static String lastWhyNot = "";
    private static long lastLog;

    private DhPrefill() {}

    private static boolean hooksApplied() {
        if (hooksOk == null || !hooksOk) {
            hooksOk = FoldModules.APPLIED.containsKey(TAIL_MIXIN) && FoldModules.APPLIED.containsKey(LOD_MIXIN)
                && FoldModules.APPLIED.containsKey(HEAD_MIXIN);
        }
        return hooksOk;
    }

    /** Mixin: RenderHelper.renderLods HEAD. True = cancel this call (it is made again at the TAIL of sortAndRender). */
    public static boolean onRenderLodsHead() {
        if (inDeferredCall || !PerfTweaks.dhDepthPrefill || !dev.whalestorm.nhupscale.Features.master || failed)
            return false;
        String why = whyNot();
        if (why != null) {
            notDeferred++;
            lastWhyNot = why;
            return false;
        }
        deferredPending = true;
        return true;
    }

    private static String whyNot() {
        if (!hooksApplied()) return "hooks not applied";
        if (ShadowRenderingState.areShadowsCurrentlyBeingRendered()) return "shadow pass";
        if (!DhCompat.available()) return "DH compat unavailable";
        if (!DhCompat.irisOverridesDh()) return "no shader pack / pack without DH programs";
        if (!ensureProgram()) return "program not available";
        int vanilla = vanillaDepth();
        if (vanilla <= 0) return "no world depth texture";
        int[] iris = DhCompat.irisDhDepthTextures();
        if (iris[0] > 0 && !sameSize(vanilla, iris[0])) return "world depth and LOD depth sizes differ";
        return null;
    }

    /** Mixin: RenderGlobal.sortAndRender TAIL (any pass). Draws the LODs cancelled at HEAD, now after the terrain. */
    public static void onSortAndRenderTail(int pass) {
        if (pass != 0 || !deferredPending) return;
        deferredPending = false;
        inDeferredCall = true;
        prefilledThisPass = false;
        try {
            if (renderLods == null) renderLods = Class.forName("com.seibel.distanthorizons.forge17.RenderHelper")
                .getMethod("renderLods");
            renderLods.invoke(null);
            deferredCalls++;
        } catch (Throwable t) {
            fail("deferred DH call failed", t);
        } finally {
            inDeferredCall = false;
            prefilledThisPass = false;
        }
        logStats();
    }

    /** Mixin: LodRenderer, right before the opaque LOD terrain draw (after DH's/Iris's depth clear). */
    public static void beforeOpaqueLods() {
        if (!inDeferredCall || ShadowRenderingState.areShadowsCurrentlyBeingRendered()) return;
        prefilledThisPass = false;
        int dh = boundDepthAttachment();
        int vanilla = vanillaDepth();
        if (dh <= 0 || vanilla <= 0 || dh == vanilla) {
            emergencyClear("bound LOD depth " + dh + " / world depth " + vanilla);
            return;
        }
        // DH with a shader pack draws FORWARD_Z (GL_LESS): 0 = nearest. Anything else (REVERSE_Z) would invert it.
        int func = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        if (func != GL11.GL_LESS && func != GL11.GL_LEQUAL) {
            emergencyClear("LOD depth test is 0x" + Integer.toHexString(func) + ", not LESS/LEQUAL");
            return;
        }
        dev.whalestorm.nhupscale.probe.Probe.beginWrap("dh.prefill");
        try {
            fullscreen(vanilla, 0f, 0);
            dhDepthThisPass = dh;
            prefilledThisPass = true;
            prefills++;
        } catch (Throwable t) {
            emergencyClear("prefill pass failed: " + t);
        } finally {
            dev.whalestorm.nhupscale.probe.Probe.endWrap("dh.prefill");
        }
    }

    /** Mixin: LodRenderer, right before DH's render-pass cleanup: give the covered pixels "no LOD" (1.0) back. */
    public static void beforeLodCleanup() {
        if (!inDeferredCall || !prefilledThisPass) return;
        prefilledThisPass = false;
        int vanilla = vanillaDepth();
        dev.whalestorm.nhupscale.probe.Probe.beginWrap("dh.unfill");
        try {
            int bound = boundDepthAttachment();
            fullscreen(vanilla, 1f, bound == dhDepthThisPass ? 0 : dhDepthThisPass);
            unfills++;
        } catch (Throwable t) {
            fail("restore pass failed", t);
        } finally {
            dev.whalestorm.nhupscale.probe.Probe.endWrap("dh.unfill");
        }
    }

    /** Prefill could not run inside the deferred call: hide all LODs this frame (never LODs over terrain), turn off. */
    private static void emergencyClear(String why) {
        try {
            boolean mask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
            GL11.glDepthMask(true);
            GL11.glClearDepth(0.0);
            GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
            GL11.glClearDepth(1.0);
            GL11.glDepthMask(mask);
        } catch (Throwable ignored) {}
        fail(why, null);
    }

    private static void fail(String why, Throwable t) {
        failed = true;
        if (t != null) NHUpscale.LOG.warn("NH Upscale: DH depth prefill off: {}", why, t);
        else NHUpscale.LOG.warn("NH Upscale: DH depth prefill off: {}", why);
    }

    /** Test/driver: clear the failed latch (perf.dhDepthPrefill stays as configured). */
    public static String reset() {
        failed = false;
        hooksOk = null;
        return status();
    }

    public static String status() {
        return String.format(
            Locale.ROOT,
            "DHPREFILL on=%s failed=%s hooks=%s deferred=%d prefills=%d unfills=%d notDeferred=%d why='%s'",
            PerfTweaks.dhDepthPrefill,
            failed,
            hooksApplied(),
            deferredCalls,
            prefills,
            unfills,
            notDeferred,
            lastWhyNot);
    }

    private static void logStats() {
        long now = System.nanoTime();
        if (now - lastLog < 10_000_000_000L) return;
        lastLog = now;
        NHUpscale.LOG.info("NH Upscale: {}", status());
    }

    // ------------------------------------------------------------------ GL

    private static int vanillaDepth() {
        try {
            return ((IRenderTargetExt) Minecraft.getMinecraft()
                .getFramebuffer()).iris$getDepthTextureId();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int attFb = -1, attTex = -1, attVersion = -1;

    /** Depth texture of the bound draw framebuffer, cached per framebuffer id + world depth texture. */
    private static int boundDepthAttachment() {
        int fb = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (fb == 0) return -1;
        int v = vanillaDepth();
        if (fb == attFb && v == attVersion) return attTex;
        int type = GL30.glGetFramebufferAttachmentParameteri(
            GL30.GL_DRAW_FRAMEBUFFER,
            GL30.GL_DEPTH_ATTACHMENT,
            GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
        int tex = type != GL11.GL_TEXTURE ? -1
            : GL30.glGetFramebufferAttachmentParameteri(
                GL30.GL_DRAW_FRAMEBUFFER,
                GL30.GL_DEPTH_ATTACHMENT,
                GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        attFb = fb;
        attVersion = v;
        attTex = tex;
        return tex;
    }

    private static boolean sameSize(int a, int b) {
        long sa = size(a), sb = size(b);
        return sa == sb;
    }

    private static final java.nio.ByteBuffer MASK = org.lwjgl.BufferUtils.createByteBuffer(16);
    private static final java.util.HashMap<Integer, Long> SIZES = new java.util.HashMap<>();
    private static int sizesFb = -1;

    /** w << 32 | h, cached per texture id (cleared whenever the world framebuffer's depth texture changes). */
    private static long size(int tex) {
        int fbTex = vanillaDepth();
        if (fbTex != sizesFb) {
            SIZES.clear();
            sizesFb = fbTex;
        }
        Long c = SIZES.get(tex);
        if (c != null) return c;
        int prev = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        int w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
        int h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev);
        long v = ((long) w << 32) | (h & 0xffffffffL);
        SIZES.put(tex, v);
        return v;
    }

    private static boolean ensureProgram() {
        if (program > 0) return true;
        if (program < 0) return false;
        try {
            int prev = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            int vs = RenderScale.compileShader(GL20.GL_VERTEX_SHADER, RenderScale.shaderSource("fullscreen.vsh"));
            int fs = RenderScale.compileShader(GL20.GL_FRAGMENT_SHADER, RenderScale.shaderSource("dh_prefill.fsh"));
            int p = RenderScale.linkProgram(vs, fs);
            uDepth = GL20.glGetUniformLocation(p, "uDepth");
            uValue = GL20.glGetUniformLocation(p, "uValue");
            GL20.glUseProgram(p);
            GL20.glUniform1i(uDepth, UNIT);
            GL20.glUseProgram(prev);
            vao = GL30.glGenVertexArrays();
            sampler = GL33.glGenSamplers();
            GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL33.glSamplerParameteri(sampler, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL33.glSamplerParameteri(sampler, GL14.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);
            program = p;
            NHUpscale.LOG.info("NH Upscale: DH depth prefill program ready");
            return true;
        } catch (Throwable t) {
            program = -1;
            NHUpscale.LOG.warn("NH Upscale: DH depth prefill program failed", t);
            return false;
        }
    }

    private static final int UNIT = 15;

    /**
     * Fullscreen pass writing {@code value} into the depth buffer of the bound draw framebuffer (or of {@code ownDepth}
     * through our own framebuffer when non-zero) wherever the world depth holds terrain. Colour writes off. Every bit
     * of state it touches is put back.
     */
    private static void fullscreen(int worldDepth, float value, int ownDepth) {
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        int prevFb = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + UNIT);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int prevSampler = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
        boolean depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        int depthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        boolean depthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean alpha = GL11.glIsEnabled(GL11.GL_ALPHA_TEST);
        boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        boolean stencil = GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
        MASK.clear();
        GL11.glGetBoolean(GL11.GL_COLOR_WRITEMASK, MASK);
        boolean mr = MASK.get(0) != 0, mg = MASK.get(1) != 0, mb = MASK.get(2) != 0, ma = MASK.get(3) != 0;
        try {
            if (ownDepth > 0) bindOwnFbo(ownDepth);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, worldDepth);
            GL33.glBindSampler(UNIT, sampler);
            GL20.glUseProgram(program);
            GL20.glUniform1f(uValue, value);
            GL30.glBindVertexArray(vao);
            GL11.glColorMask(false, false, false, false);
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(GL11.GL_ALWAYS);
            GL11.glDepthMask(true);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glDisable(GL11.GL_STENCIL_TEST);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        } finally {
            GL11.glColorMask(mr, mg, mb, ma);
            if (stencil) GL11.glEnable(GL11.GL_STENCIL_TEST);
            if (scissor) GL11.glEnable(GL11.GL_SCISSOR_TEST);
            if (alpha) GL11.glEnable(GL11.GL_ALPHA_TEST);
            if (cull) GL11.glEnable(GL11.GL_CULL_FACE);
            if (blend) GL11.glEnable(GL11.GL_BLEND);
            GL11.glDepthMask(depthMask);
            GL11.glDepthFunc(depthFunc);
            if (!depthTest) GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL30.glBindVertexArray(prevVao);
            GL20.glUseProgram(prevProgram);
            GL33.glBindSampler(UNIT, prevSampler);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            GL13.glActiveTexture(prevActive);
            if (ownDepth > 0) GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevFb);
        }
    }

    private static void bindOwnFbo(int depth) {
        if (fbo == 0) fbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
        if (fboDepth != depth) {
            GL30.glFramebufferTexture2D(
                GL30.GL_DRAW_FRAMEBUFFER,
                GL30.GL_DEPTH_ATTACHMENT,
                GL11.GL_TEXTURE_2D,
                depth,
                0);
            GL11.glDrawBuffer(GL11.GL_NONE);
            fboDepth = depth;
        }
    }
}
