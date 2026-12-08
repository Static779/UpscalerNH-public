package dev.whalestorm.nhupscale;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.shader.Framebuffer;

import org.apache.commons.io.IOUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import dev.whalestorm.nhupscale.mixins.early.MinecraftAccessor;

/**
 * Phase 1: render the world at a lower resolution, then scale it back up before the HUD draws.
 *
 * <p>
 * How it works (the trick from Angelica's closed FSR pull request #1929): for the duration of
 * renderWorld, Minecraft's main framebuffer is swapped for a smaller one and displayWidth/Height are
 * shrunk to match. Everything that sizes itself off those - vanilla rendering, every Iris/shader-pack
 * render target, the pack's viewWidth/viewHeight uniforms - then renders consistently at the small
 * size. Afterwards the real framebuffer and size are put back and the small image is upscaled into
 * it, so the HUD and chat draw on top at full resolution.
 *
 * <p>
 * All GL calls here are plain LWJGL calls. Angelica rewrites them at class-load time to go
 * through its GL state tracker (GLSM), so its state caches stay correct. Phase 4 replaces the
 * upscale step with DLSS; the swap logic stays.
 */
public final class RenderScale {

    private static Framebuffer scaledFb;
    private static Framebuffer savedMainFb;
    private static boolean active;
    private static int nativeW, nativeH, scaledW, scaledH;
    /** Allocated size of scaledFb (= max render size under dynamic resolution; scaledW/H is the current size). */
    private static int allocW, allocH;
    /**
     * Test (perf2): free the old scaled framebuffer before creating its replacement; forceRecreate = make a new one
     * next frame.
     */
    public static volatile boolean freeOldFirst, forceRecreate;
    private static int recreateCountdown;
    public static long recreatesAfterResize;
    public static int lastCurW, lastCurH;

    /** The scaled framebuffer is swapped in (inside renderWorld). Read by fold.DynresPin. */
    /** The scaled world framebuffer (null while none was made). Test aid. */
    public static Framebuffer scaledFramebuffer() {
        return scaledFb;
    }

    public static boolean swapActive() {
        return active;
    }

    public static int allocWidth() {
        return allocW;
    }

    public static int allocHeight() {
        return allocH;
    }

    /** Scaled framebuffers created (dynamic-resolution recreate counter). */
    public static long framebufferCreates;

    /** Diagnostics: frames that went through the upscale path, and the last small size used. */
    public static long upscaledFrames;
    public static int lastScaledW, lastScaledH;
    /** Diagnostics: GPU time (GL timestamps) and CPU time spent in world render + upscale. */
    public static long gpuNsTotal, gpuSamples, cpuNsTotal, cpuSamples;
    /** Frames that went through DLSS (any render scale). */
    public static long dlssFrames;

    // Angelica/Iris only re-attach the world depth texture when the main framebuffer's
    // "depth buffer version" changes (RenderTargets.resizeIfNeeded), not when the texture id changes.
    // A fresh Framebuffer starts at version 0, so a second scaled framebuffer looked "unchanged" and
    // the pack kept sampling the deleted depth texture of the previous one. Give every scaled
    // framebuffer its own version, far above anything the real main framebuffer will reach.
    private static int nextBufferVersion = 1 << 24;
    private static java.lang.reflect.Field depthVersionField, colorVersionField;
    private static boolean versionFieldsLookedUp;

    private static final int QUERY_RING = 4;
    private static int[] queryStart, queryEnd;
    private static int queryIdx;
    private static boolean[] queryPending;
    private static boolean queriesBroken;
    private static long cpuStartNs;

    // GPU resources for the upscale passes.
    private static boolean triedInit, available;
    private static int vao, easuProgram, rcasProgram, bilinearProgram;
    private static int uEasuCon0 = -1, uEasuInputMax = -1, uRcasSharpness = -1, uRcasInputMax = -1;
    private static int uBilinearScale = -1, uBilinearInputMax = -1;
    private static int midTex, midFbo, midW = -1, midH = -1;

    private RenderScale() {}

    private static boolean shouldRun(Minecraft mc) {
        return !disabled && (effectivePct() != 100 || DynamicRes.enabled())
            && mc.theWorld != null
            && OpenGlHelper.isFramebufferEnabled();
    }

    /**
     * A Framebuffer that deletes its half-made GL objects when Minecraft's completeness check (inside the
     * constructor) throws, so a failed attempt leaves nothing bound and leaks nothing.
     */
    private static final class ScaledFramebuffer extends Framebuffer {

        ScaledFramebuffer(int w, int h) {
            super(w, h, true);
        }

        @Override
        public void createBindFramebuffer(int w, int h) {
            try {
                super.createBindFramebuffer(w, h);
            } catch (RuntimeException e) {
                try {
                    deleteFramebuffer(); // unbinds (through GLSM) before deleting
                } catch (Throwable t) {
                    e.addSuppressed(t);
                }
                throw e;
            }
        }
    }

    /** beginWorldRender ran this frame (the mixin calls endWorldRender only then). */
    private static boolean frameOpen;

    public static boolean frameOpen() {
        return frameOpen;
    }

    /** Called right before EntityRenderer.renderWorld (only while the upscaler feature is on). */
    public static void beginWorldRender(Minecraft mc, float partialTicks) {
        frameOpen = true;
        if (mc.theWorld != null) {
            // Retries of parts that turned themselves off: here, on the render thread, before any of them runs.
            Recovery.tick(mc);
            if (Features.gpuTimers) {
                Features.calls[Features.GPU_TIMERS]++;
                cpuStartNs = System.nanoTime();
                timestamp(true);
            }
            DynamicRes.update();
            int scale = disabled ? 100 : effectivePct(); // turned off by a failure = native
            int pct = scale == 100 ? 100 : Math.max(33, Math.min(200, scale));
            int plannedW = plannedRenderWidth(mc, pct);
            boolean jit = Features.jitter && (UpscaleConfig.jitter || dev.whalestorm.nhupscale.bridge.Dlss.active());
            if (jit) Features.calls[Features.JITTER]++;
            FrameState.begin(mc, partialTicks, mc.displayWidth, Math.max(1, plannedW), jit);
            MotionVectors.beginFrame();
            if (Features.dhLod) {
                Features.calls[Features.DH_LOD]++;
                DhCompat.beginFrame();
            }
            dev.whalestorm.nhupscale.bridge.Dlss.beginFrame();
            if (Features.mipBias) {
                Features.calls[Features.MIP_BIAS]++;
                MipBias.apply(
                    mc,
                    MipBias.target(plannedW, mc.displayWidth, dev.whalestorm.nhupscale.bridge.Dlss.active()));
            } else if (MipBias.current != 0f) MipBias.apply(mc, 0f);
        }
        if (active || !shouldRun(mc)) return;

        nativeW = mc.displayWidth;
        nativeH = mc.displayHeight;
        // Below 100 = render small and upscale. Above 100 = supersample (render big, filter down).
        int pct = Math.max(33, Math.min(200, effectivePct()));
        scaledW = Math.max(1, (nativeW * pct + 99) / 100);
        scaledH = Math.max(1, (nativeH * pct + 99) / 100);
        if (dev.whalestorm.nhupscale.bridge.Dlss.active() && pct != 100) {
            // DLSS: NVIDIA's own render size for the preset scales (e.g. 67% -> Quality); any other scale is moved
            // into the render-size range of the NGX tier it will run on (outside it NGX fails with 0xBAD00005).
            long o = dev.whalestorm.nhupscale.bridge.Dlss.optimalSize(mc, nativeW, nativeH, pct);
            if (o > 0) {
                scaledW = (int) (o >>> 32);
                scaledH = (int) (o & 0xffffffffL);
            }
        }
        // Dynamic resolution: the buffers keep the max size (allocW/H); the world is drawn in the current rectangle.
        int wantAllocW = scaledW, wantAllocH = scaledH;
        if (DynamicRes.enabled()) {
            scaledW = DynamicRes.cur(wantAllocW);
            scaledH = DynamicRes.cur(wantAllocH);
            // Never below the smallest size the DLSS tier accepts (the controller is told the same floor).
            long floor = dev.whalestorm.nhupscale.bridge.Dlss.minSize();
            if (floor > 0) {
                int fw = Math.min(wantAllocW, (int) (floor >>> 32)),
                    fh = Math.min(wantAllocH, (int) (floor & 0xffffffffL));
                DynamicRes.setFloorScale(
                    UpscaleConfig.dynMaxScale * Math.max((float) fw / wantAllocW, (float) fh / wantAllocH));
                scaledW = Math.max(scaledW, fw);
                scaledH = Math.max(scaledH, fh);
            } else DynamicRes.setFloorScale(0);
        }
        if (scaledW == nativeW && scaledH == nativeH) return;

        try {
            if (recreateCountdown > 0 && --recreateCountdown == 0
                && dev.whalestorm.nhupscale.perf.PerfTweaks.recreateAfterResize) {
                forceRecreate = true;
                recreatesAfterResize++;
            }
            boolean sizeChange = scaledFb != null && (allocW != wantAllocW || allocH != wantAllocH);
            if (scaledFb == null || allocW != wantAllocW || allocH != wantAllocH || forceRecreate) {
                // perf.recreateAfterResize: a world framebuffer made at a size change sometimes renders the terrain
                // with ~3-4x the fragment-shader work (early depth rejection lost; measured with pipeline statistics,
                // boots b1/c1). Making it once more a few frames later, after Iris and DH have re-made their own
                // buffers, gave the normal state back (c1: 75.8 -> 99.0 FPS, 10.7M -> 3.6M fragment shader runs).
                if (sizeChange && !forceRecreate) recreateCountdown = 3;
                boolean forced = forceRecreate;
                forceRecreate = false;
                if (freeOldFirst && scaledFb != null) {
                    // Test (perf2 item 4): free the old world framebuffer before allocating the new one, so the
                    // driver can give the new depth buffer the on-chip depth-cull resources the old one held.
                    // Bind 0 first (through GLSM) so no cached binding points at a freed id.
                    GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
                    scaledFb.deleteFramebuffer();
                    scaledFb = null;
                }
                // Make the new framebuffer before deleting the old one, so GL can't hand back the
                // same object id that GLSM still thinks is bound (lesson from PR #1929). The new one only
                // replaces the old one once it is known to be complete; until then the old one stays alive
                // and tracked, so a retry never reuses a broken framebuffer.
                Framebuffer fresh = new ScaledFramebuffer(wantAllocW, wantAllocH);
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fresh.framebufferObject);
                int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
                if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                    fresh.deleteFramebuffer();
                    throw new IllegalStateException("scaled framebuffer incomplete: 0x" + Integer.toHexString(status));
                }
                giveUniqueBufferVersions(fresh);
                Framebuffer old = scaledFb;
                scaledFb = fresh;
                allocW = wantAllocW;
                allocH = wantAllocH;
                framebufferCreates++;
                if (old != null) old.deleteFramebuffer();
                NHUpscale.LOG.info(
                    "World render size {}x{} -> screen {}x{}{}",
                    allocW,
                    allocH,
                    nativeW,
                    nativeH,
                    forced ? " (re-made after a size change)" : "");
            }
            // Viewport / pack target size follow the current size; the textures stay at the allocated size.
            scaledFb.framebufferWidth = scaledW;
            scaledFb.framebufferHeight = scaledH;
        } catch (Exception e) {
            // No swap has happened yet: put the real main framebuffer back, not a half-made one.
            try {
                mc.getFramebuffer()
                    .bindFramebuffer(true);
            } catch (Throwable ignored) {}
            disable(
                "could not create the scaled framebuffer",
                e,
                "the smaller world image could not be created (" + ChatWarn.brief(e) + ")");
            return;
        }

        MinecraftAccessor acc = (MinecraftAccessor) mc;
        savedMainFb = acc.nhupscale$getMainFramebuffer();
        acc.nhupscale$setMainFramebuffer(scaledFb);
        mc.displayWidth = scaledW;
        mc.displayHeight = scaledH;
        scaledFb.bindFramebuffer(true);
        active = true;
    }

    /** Called right after EntityRenderer.renderWorld, before the HUD (only when beginWorldRender ran). */
    public static void endWorldRender(Minecraft mc) {
        frameOpen = false;
        boolean motion = mc.theWorld != null && (UpscaleConfig.debugMotion || MotionVectors.probeRequested
            || dev.whalestorm.nhupscale.bridge.Dlss.active());
        // Motion vectors normally ran just before the hand's depth clear (MixinEntityRenderer_Jitter); fall
        // back to now if that call site was skipped, then mark the vanilla hand. Render resolution:
        // mc.getFramebuffer() is still the swapped-in small framebuffer while scaling.
        if (motion) {
            MotionVectors.run(mc, mc.getFramebuffer(), false);
            MotionVectors.finishFrame(mc, mc.getFramebuffer());
        }
        try {
            endWorldRenderInner(mc);
            // No render-scale swap (100%): DLSS runs as DLAA on the real framebuffer.
            if (mc.theWorld != null && dev.whalestorm.nhupscale.bridge.Dlss.active()
                && !dev.whalestorm.nhupscale.bridge.Dlss.doneThisFrame()) {
                Framebuffer main = mc.getFramebuffer();
                if (dev.whalestorm.nhupscale.bridge.Dlss.frame(mc, main, main)) dlssFrames++;
            }
        } finally {
            if (motion && UpscaleConfig.debugMotion) MotionVectors.drawDebug(mc, mc.getFramebuffer());
            FrameState.end();
            if (UpscaleConfig.debugBridge && mc.theWorld != null) {
                dev.whalestorm.nhupscale.bridge.VulkanBridge.debugFrame(mc);
            }
            if (mc.theWorld != null && cpuStartNs != 0) {
                timestamp(false);
                cpuNsTotal += System.nanoTime() - cpuStartNs;
                cpuSamples++;
                cpuStartNs = 0;
            }
        }
    }

    private static void endWorldRenderInner(Minecraft mc) {
        if (!active) return;
        active = false;
        ((MinecraftAccessor) mc).nhupscale$setMainFramebuffer(savedMainFb);
        mc.displayWidth = nativeW;
        mc.displayHeight = nativeH;
        try {
            // DLSS replaces the FSR/bilinear pass when it is on and working (falls back to FSR otherwise).
            boolean dlss = dev.whalestorm.nhupscale.bridge.Dlss.active() && dev.whalestorm.nhupscale.bridge.Dlss
                .frame(mc, scaledFb, savedMainFb, allocW, allocH, scaledW, scaledH);
            if (dlss) dlssFrames++;
            else upscale();
            lastCurW = scaledW;
            lastCurH = scaledH;
            if (UpscaleConfig.renderScale != 100 || DynamicRes.enabled()) {
                upscaledFrames++;
                lastScaledW = scaledW;
                lastScaledH = scaledH;
            }
        } catch (Exception e) {
            disable("upscale pass failed", e, "the upscale step failed (" + ChatWarn.brief(e) + ")");
            savedMainFb.bindFramebuffer(true);
        }
        savedMainFb = null;
    }

    /** The width the world will be drawn at this frame (for jitter phases and mip bias). */
    private static int plannedRenderWidth(Minecraft mc, int pct) {
        if (pct == 100) return mc.displayWidth;
        int w = Math.max(1, (mc.displayWidth * pct + 99) / 100);
        if (dev.whalestorm.nhupscale.bridge.Dlss.active() && pct != 100) {
            long o = dev.whalestorm.nhupscale.bridge.Dlss.optimalSize(mc, mc.displayWidth, mc.displayHeight, pct);
            if (o > 0) w = (int) (o >>> 32);
        }
        if (!DynamicRes.enabled()) return w;
        long floor = dev.whalestorm.nhupscale.bridge.Dlss.minSize();
        return Math.max(DynamicRes.cur(w), floor > 0 ? Math.min(w, (int) (floor >>> 32)) : 0);
    }

    /** The render scale in percent for this frame: the dynamic-resolution max (fixed tier) or the chosen one. */
    private static int effectivePct() {
        if (DynamicRes.enabled()) return DynamicRes.maxPct();
        // FSR quality-mode override (only while the temporal upscaler runs on the FSR backend).
        int fsr = UpscaleConfig.fsrQualityScale();
        if (fsr > 0 && dev.whalestorm.nhupscale.bridge.Dlss.active()
            && dev.whalestorm.nhupscale.bridge.Backends.isFsr()) return fsr;
        return UpscaleConfig.renderScale;
    }

    private static void giveUniqueBufferVersions(Framebuffer fb) {
        if (!versionFieldsLookedUp) {
            versionFieldsLookedUp = true;
            for (java.lang.reflect.Field f : Framebuffer.class.getDeclaredFields()) {
                if (f.getType() != int.class) continue;
                if (f.getName()
                    .contains("depthBufferVersion")) depthVersionField = f;
                if (f.getName()
                    .contains("colorBufferVersion")) colorVersionField = f;
            }
            if (depthVersionField != null) depthVersionField.setAccessible(true);
            if (colorVersionField != null) colorVersionField.setAccessible(true);
            NHUpscale.LOG.info(
                "Framebuffer version fields: depth={} color={}",
                depthVersionField == null ? "MISSING" : depthVersionField.getName(),
                colorVersionField == null ? "MISSING" : colorVersionField.getName());
        }
        int v = nextBufferVersion++;
        try {
            if (depthVersionField != null) depthVersionField.setInt(fb, v);
            if (colorVersionField != null) colorVersionField.setInt(fb, v);
        } catch (IllegalAccessException e) {
            NHUpscale.LOG.warn("could not set framebuffer version; shader packs may glitch after a scale change", e);
        }
    }

    /** GPU timers switched back on: forget queries issued before they went off (their pairs may be incomplete). */
    public static void resetTimers() {
        if (queryPending != null) java.util.Arrays.fill(queryPending, false);
        cpuStartNs = 0;
    }

    /**
     * The upscaler feature was switched off (render thread, between frames): give back everything it holds, so the
     * game runs as without NH Upscale. The Vulkan bridge (shared images, DLSS/FSR feature, NGX, presenter) is
     * destroyed, the scaled framebuffer and the FSR intermediate are deleted, motion-vector textures freed, mip bias
     * set back to 0, Distant Horizons' own anti-aliasing setting given back. All of it is created again on the first
     * frame after the feature comes back on.
     */
    public static String releaseForFeatureOff(Minecraft mc) {
        List<String> done = new java.util.ArrayList<>();
        if (active) {
            // Cannot happen between frames; never leave the swapped framebuffer in place.
            endWorldRenderInner(mc);
        }
        frameOpen = false;
        try {
            if (dev.whalestorm.nhupscale.bridge.VulkanBridge.running()) {
                dev.whalestorm.nhupscale.bridge.VulkanBridge.restart(mc);
                done.add("Vulkan bridge + DLSS/FSR released");
            }
        } catch (Throwable t) {
            done.add("bridge release failed: " + t);
        }
        try {
            mc.getFramebuffer()
                .bindFramebuffer(true);
            if (scaledFb != null) {
                Framebuffer old = scaledFb;
                scaledFb = null;
                allocW = allocH = 0;
                old.deleteFramebuffer();
                done.add("scaled framebuffer deleted");
            }
            if (midFbo != 0 || midTex != 0) {
                if (midFbo != 0) GL30.glDeleteFramebuffers(midFbo);
                if (midTex != 0) GL11.glDeleteTextures(midTex);
                midFbo = midTex = 0;
                midW = midH = -1;
            }
            mc.getFramebuffer()
                .bindFramebuffer(true);
        } catch (Throwable t) {
            done.add("framebuffer release failed: " + t);
        }
        try {
            if (MotionVectors.release()) done.add("motion vectors freed");
        } catch (Throwable t) {
            done.add("motion vector release failed: " + t);
        }
        try {
            if (MipBias.current != 0f) done.add("mip bias " + MipBias.current + " -> 0");
            MipBias.apply(mc, 0f);
        } catch (Throwable t) {
            done.add("mip bias reset failed: " + t);
        }
        try {
            FrameState.featureOff();
            DhCompat.featureOff();
        } catch (Throwable t) {
            done.add("jitter/DH reset failed: " + t);
        }
        DynamicRes.reset();
        resetTimers();
        lastCurW = lastCurH = lastScaledW = lastScaledH = 0;
        return done.isEmpty() ? "nothing was allocated" : String.join(", ", done);
    }

    /** GL timestamp queries, read back a few frames later so they never stall. */
    private static void timestamp(boolean start) {
        if (queriesBroken) return;
        try {
            if (queryStart == null) {
                queryStart = new int[QUERY_RING];
                queryEnd = new int[QUERY_RING];
                queryPending = new boolean[QUERY_RING];
                for (int i = 0; i < QUERY_RING; i++) {
                    queryStart[i] = GL15.glGenQueries();
                    queryEnd[i] = GL15.glGenQueries();
                }
            }
            int i = queryIdx;
            if (start) {
                if (queryPending[i]) {
                    if (GL15.glGetQueryObjecti(queryEnd[i], GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                        long a = GL33.glGetQueryObjecti64(queryStart[i], GL15.GL_QUERY_RESULT);
                        long b = GL33.glGetQueryObjecti64(queryEnd[i], GL15.GL_QUERY_RESULT);
                        if (b > a) {
                            gpuNsTotal += b - a;
                            gpuSamples++;
                        }
                    }
                    queryPending[i] = false;
                }
                GL33.glQueryCounter(queryStart[i], GL33.GL_TIMESTAMP);
            } else {
                GL33.glQueryCounter(queryEnd[i], GL33.GL_TIMESTAMP);
                queryPending[i] = true;
                queryIdx = (queryIdx + 1) % QUERY_RING;
            }
        } catch (Throwable t) {
            queriesBroken = true;
            NHUpscale.LOG.warn("GPU timer queries unavailable, timing disabled", t);
        }
    }

    /** True while render scale is off because of a failure (Recovery turns it back on). */
    private static boolean disabled;

    public static boolean disabled() {
        return disabled;
    }

    /**
     * Render scale off until Recovery turns it back on. The chosen scale in {@link UpscaleConfig#renderScale}
     * is left alone (the world simply renders at native size while {@link #disabled}), so a retry never has
     * to guess which scale to go back to.
     */
    private static void disable(String why, Exception e, String plain) {
        if (e != null) NHUpscale.LOG.error("NH Upscale: {} - render scale turned off", why, e);
        else NHUpscale.LOG.error("NH Upscale: {} - render scale turned off", why);
        disabled = true;
        Recovery.failed(
            Recovery.Part.RENDER_SCALE,
            "Render scale turned off: " + plain + " - back to native resolution.",
            true);
    }

    /**
     * Recovery (render thread): render scale back on at whatever scale is chosen now, and let the upscale
     * shaders be set up again if that is what failed. Programs from a failed attempt are left alone (never
     * deleted, so no recycled id can alias GLSM's caches).
     */
    public static void resetFailure() {
        if (!disabled) return;
        disabled = false;
        if (triedInit && !available) triedInit = false;
        NHUpscale.LOG.info("NH Upscale: render scale back on ({}%)", UpscaleConfig.renderScale);
    }

    // ---------------------------------------------------------------- upscale passes

    private static void upscale() {
        if (!ensureResources()) {
            disable("upscale shaders unavailable", null, "the FSR/bilinear shaders could not be set up");
            savedMainFb.bindFramebuffer(true);
            return;
        }

        // Save what we touch. GLSM answers these from its cache.
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean blend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean alpha = GL11.glIsEnabled(GL11.GL_ALPHA_TEST);
        boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        boolean depthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);

        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_ALPHA_TEST);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDepthMask(false);
        GL30.glBindVertexArray(vao);

        // EASU only upscales; for supersampling the bilinear pass is a box filter at 2x. DLSS lands here only
        // when it could not run this frame: it falls back to FSR 1, as the chat line says.
        if (UpscaleConfig.upscaler != UpscaleConfig.Upscaler.BILINEAR && scaledW < nativeW) {
            // Pass 1, EASU: small world image -> full-size intermediate texture.
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, midFbo);
            GL11.glViewport(0, 0, nativeW, nativeH);
            GL20.glUseProgram(easuProgram);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, scaledFb.framebufferTexture);
            GL20.glUniform4f(
                uEasuCon0,
                (float) scaledW / nativeW,
                (float) scaledH / nativeH,
                0.5f * scaledW / nativeW - 0.5f,
                0.5f * scaledH / nativeH - 0.5f);
            GL20.glUniform2i(uEasuInputMax, scaledW - 1, scaledH - 1);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

            // Pass 2, RCAS sharpening: intermediate -> the real main framebuffer.
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, savedMainFb.framebufferObject);
            GL11.glViewport(0, 0, nativeW, nativeH);
            GL20.glUseProgram(rcasProgram);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, midTex);
            // Slider 0..100 -> 2..0 stops of sharpness reduction (100 = sharpest).
            float stops = (100 - UpscaleConfig.sharpness) / 50.0f;
            GL20.glUniform1f(uRcasSharpness, (float) Math.pow(2.0, -stops));
            GL20.glUniform2i(uRcasInputMax, nativeW - 1, nativeH - 1);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        } else {
            // Plain bilinear stretch, for comparison.
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, savedMainFb.framebufferObject);
            GL11.glViewport(0, 0, nativeW, nativeH);
            GL20.glUseProgram(bilinearProgram);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, scaledFb.framebufferTexture);
            GL20.glUniform2f(uBilinearScale, (float) scaledW / nativeW, (float) scaledH / nativeH);
            GL20.glUniform2i(uBilinearInputMax, scaledW - 1, scaledH - 1);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        }

        // Restore. Leave the real framebuffer bound with a cleared depth buffer for the HUD:
        // the world's depth lives in the small framebuffer and means nothing at full size.
        GL20.glUseProgram(prevProgram);
        GL30.glBindVertexArray(prevVao);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        GL13.glActiveTexture(prevActive);
        GL11.glDepthMask(true);
        savedMainFb.bindFramebuffer(true);
        GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
        GL11.glDepthMask(depthMask);
        setCap(GL11.GL_DEPTH_TEST, depth);
        setCap(GL11.GL_BLEND, blend);
        setCap(GL11.GL_ALPHA_TEST, alpha);
        setCap(GL11.GL_CULL_FACE, cull);
        setCap(GL11.GL_SCISSOR_TEST, scissor);
    }

    private static void setCap(int cap, boolean on) {
        if (on) GL11.glEnable(cap);
        else GL11.glDisable(cap);
    }

    // ---------------------------------------------------------------- resources

    private static boolean ensureResources() {
        if (!triedInit) {
            triedInit = true;
            available = initPrograms();
        }
        if (!available) return false;
        if (midW != nativeW || midH != nativeH) {
            midTex = recreateTexture(midTex, nativeW, nativeH);
            midW = midH = -1; // until the framebuffer below is complete, so a retry rebuilds it
            midFbo = recreateFbo(midFbo, midTex);
            midW = nativeW;
            midH = nativeH;
        }
        return true;
    }

    private static int recreateTexture(int oldTex, int w, int h) {
        int prev = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(
            GL11.GL_TEXTURE_2D,
            0,
            GL11.GL_RGBA8,
            w,
            h,
            0,
            GL11.GL_RGBA,
            GL11.GL_UNSIGNED_BYTE,
            (ByteBuffer) null);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev);
        if (oldTex != 0) GL11.glDeleteTextures(oldTex);
        return tex;
    }

    private static int recreateFbo(int oldFbo, int tex) {
        int fbo = GL30.glGenFramebuffers();
        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, tex, 0);
        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            // Leave nothing behind: unbind (through GLSM) and delete the NEW one. The old one is still alive
            // and still in midFbo, so the retry deletes a live name, never an id GL may have handed to
            // someone else since. The caller rebinds the real framebuffer.
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, 0);
            GL30.glDeleteFramebuffers(fbo);
            throw new IllegalStateException("intermediate framebuffer incomplete: 0x" + Integer.toHexString(status));
        }
        if (oldFbo != 0) GL30.glDeleteFramebuffers(oldFbo);
        return fbo;
    }

    private static boolean initPrograms() {
        try {
            int prev = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            vao = GL30.glGenVertexArrays();
            int vert = compile(GL20.GL_VERTEX_SHADER, load("fullscreen.vsh"));
            easuProgram = link(vert, compile(GL20.GL_FRAGMENT_SHADER, load("easu.fsh")));
            rcasProgram = link(vert, compile(GL20.GL_FRAGMENT_SHADER, load("rcas.fsh")));
            bilinearProgram = link(vert, compile(GL20.GL_FRAGMENT_SHADER, load("bilinear.fsh")));

            GL20.glUseProgram(easuProgram);
            GL20.glUniform1i(GL20.glGetUniformLocation(easuProgram, "uSource"), 0);
            uEasuCon0 = GL20.glGetUniformLocation(easuProgram, "uCon0");
            uEasuInputMax = GL20.glGetUniformLocation(easuProgram, "uInputMax");

            GL20.glUseProgram(rcasProgram);
            GL20.glUniform1i(GL20.glGetUniformLocation(rcasProgram, "uSource"), 0);
            uRcasSharpness = GL20.glGetUniformLocation(rcasProgram, "uSharpness");
            uRcasInputMax = GL20.glGetUniformLocation(rcasProgram, "uInputMax");

            GL20.glUseProgram(bilinearProgram);
            GL20.glUniform1i(GL20.glGetUniformLocation(bilinearProgram, "uSource"), 0);
            uBilinearScale = GL20.glGetUniformLocation(bilinearProgram, "uScale");
            uBilinearInputMax = GL20.glGetUniformLocation(bilinearProgram, "uInputMax");

            GL20.glUseProgram(prev);
            return true;
        } catch (Exception e) {
            NHUpscale.LOG.error("NH Upscale: shader setup failed", e);
            return false;
        }
    }

    public static String shaderSource(String name) throws Exception {
        return load(name);
    }

    public static int compileShader(int type, String src) {
        return compile(type, src);
    }

    public static int linkProgram(int vert, int frag) {
        return link(vert, frag);
    }

    static String load(String name) throws Exception {
        try (InputStream in = RenderScale.class.getResourceAsStream("/assets/nhupscale/shaders/" + name)) {
            if (in == null) throw new IllegalStateException("missing shader " + name);
            return IOUtils.toString(in, StandardCharsets.UTF_8);
        }
    }

    static int compile(int type, String src) {
        int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, src);
        GL20.glCompileShader(shader);
        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            throw new IllegalStateException("shader compile failed: " + GL20.glGetShaderInfoLog(shader, 4096));
        }
        return shader;
    }

    static int link(int vert, int frag) {
        int program = GL20.glCreateProgram();
        GL20.glAttachShader(program, vert);
        GL20.glAttachShader(program, frag);
        GL20.glLinkProgram(program);
        if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            throw new IllegalStateException("program link failed: " + GL20.glGetProgramInfoLog(program, 4096));
        }
        return program;
    }
}
