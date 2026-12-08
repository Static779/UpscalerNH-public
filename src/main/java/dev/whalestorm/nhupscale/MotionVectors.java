package dev.whalestorm.nhupscale;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.shader.Framebuffer;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

/**
 * Phase 3: motion vectors at render resolution, plus a debug view and a read-back probe for the
 * self-test. All GL calls are plain LWJGL calls (redirected through Angelica's GLSM); state is saved
 * and restored around each pass.
 */
public final class MotionVectors {

    private static boolean triedInit, available, failed;
    private static int program, debugProgram, vao, fbo, tex, depthCopy, width = -1, height = -1, allocW = -1,
        allocH = -1;
    private static int uDepth, uInvJProj, uInvMv, uVp, uPrevVp, uDelta, uSize, uHand, uHandOnly;
    private static int uDhOn, uDhDepth, uInvDhJProj, uDhReverse, uDhNearFar, uCombinedOn;
    /** Far plane of the combined DLSS depth (world near .. DH far), kept stable once DH has been seen. */
    public static boolean dhUsedThisFrame;
    private static boolean ranThisFrame, ranBeforeHandClear;
    private static int dMotion, dOut, dRender, dGain;
    private static Field depthField;
    private static boolean loggedDepth;
    public static String depthInfo = "";
    public static int lastDepthSource;

    /** Self-test probe: set true, read on the next frame. */
    public static volatile boolean probeRequested;
    public static volatile Probe lastProbe;
    public static long frames;

    private MotionVectors() {}

    /** Result of reading the motion texture on a grid (render pixels). */
    public static final class Probe {

        public int samples, hand, sky, ground, lod;
        public float lodMaxAbs, lodMeanX;
        public int borderPairs; // neighbouring samples on a row: one vanilla ground, one LOD
        public float borderRatio; // mean |LOD mv.x| / |ground mv.x| over those pairs (1 = same depth scale)
        public String dh = "";
        public String dhTexInfo = "";
        public float groundMaxAbs, skyMaxAbs, handMaxAbs;
        public float groundMeanX, groundMeanY;
        public float centerX, centerY;
        public boolean centerIsHandOrSky;
        public int groundSignFlipsX; // sign changes of mv.x across ground samples (0 = consistent)
        public float groundMaxStepX; // biggest jump between neighbouring ground samples on a row
        public int renderW, renderH;
        public float centerDepth;
        public float yawDeltaDeg, p00;
        public int jitteredProjections;
        public float jitterX, jitterY;

        @Override
        public String toString() {
            return String.format(
                java.util.Locale.ROOT,
                "samples=%d ground=%d sky=%d hand=%d groundMaxAbs=%.4f skyMaxAbs=%.4f handMaxAbs=%.4f "
                    + "groundMean=(%.3f,%.3f) center=(%.3f,%.3f)%s signFlipsX=%d maxStepX=%.3f render=%dx%d "
                    + "yawDelta=%.4f p00=%.4f jittered=%d jitter=(%.3f,%.3f) centerDepth=%.5f "
                    + "lod=%d lodMaxAbs=%.4f lodMeanX=%.4f borderPairs=%d borderRatio=%.3f %s %s",
                samples,
                ground,
                sky,
                hand,
                groundMaxAbs,
                skyMaxAbs,
                handMaxAbs,
                groundMeanX,
                groundMeanY,
                centerX,
                centerY,
                centerIsHandOrSky ? "(hand/sky)" : "",
                groundSignFlipsX,
                groundMaxStepX,
                renderW,
                renderH,
                yawDeltaDeg,
                p00,
                jitteredProjections,
                jitterX,
                jitterY,
                centerDepth,
                lod,
                lodMaxAbs,
                lodMeanX,
                borderPairs,
                borderRatio,
                dh,
                depthInfo + " usedDepthTex=" + lastDepthSource + " | " + boundInfo);
        }
    }

    /** Motion texture (RGBA16F: rg = motion in render pixels) and the scene depth copy (R32F), render size. */
    public static int motionTexture() {
        return tex;
    }

    public static int depthTextureCopy() {
        return depthCopy;
    }

    public static int width() {
        return width;
    }

    public static int height() {
        return height;
    }

    public static boolean failed() {
        return failed;
    }

    public static void beginFrame() {
        ranThisFrame = false;
        ranBeforeHandClear = false;
    }

    /**
     * Upscaler feature off: delete the motion / depth-copy textures and their framebuffer (re-created at the next use).
     * The live framebuffer is bound first so GLSM's cache never points at a deleted id. True when something was freed.
     */
    public static boolean release() {
        if (fbo == 0 && tex == 0 && depthCopy == 0) return false;
        net.minecraft.client.Minecraft.getMinecraft()
            .getFramebuffer()
            .bindFramebuffer(true);
        if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
        if (tex != 0) GL11.glDeleteTextures(tex);
        if (depthCopy != 0) GL11.glDeleteTextures(depthCopy);
        fbo = tex = depthCopy = 0;
        allocW = allocH = width = height = -1;
        ranThisFrame = false;
        return true;
    }

    public static boolean ranThisFrame() {
        return ranThisFrame;
    }

    /**
     * Called just before renderWorld clears depth for the vanilla hand (the last moment the scene's
     * depth exists), or at the end of renderWorld as a fallback.
     */
    public static void run(Minecraft mc, Framebuffer source, boolean beforeHandClear) {
        if (failed || ranThisFrame || !FrameState.capturedThisFrame()) return;
        ranThisFrame = true;
        ranBeforeHandClear = beforeHandClear;
        try {
            if (!ensure(
                source.framebufferWidth,
                source.framebufferHeight,
                source.framebufferTextureWidth,
                source.framebufferTextureHeight)) {
                // ensure() may have left its new (incomplete) framebuffer bound: give the world its own back,
                // and tell DLSS nothing was written this frame.
                ranThisFrame = false;
                source.bindFramebuffer(true);
                return;
            }
            int depthTex = depthTexture(source);
            int irisDepth = irisDepthTexture("getDepthTexture");
            int irisNoTrans = irisDepthTexture("getDepthTextureNoTranslucents");
            int irisNoHand = irisDepthTexture("getDepthTextureNoHand");
            if (!loggedDepth) {
                loggedDepth = true;
                depthInfo = "framebuffer depth tex=" + depthTex
                    + " iris depth tex="
                    + irisDepth
                    + " depthtex1="
                    + irisNoTrans
                    + " depthtex2="
                    + irisNoHand
                    + " fb="
                    + source.framebufferWidth
                    + "x"
                    + source.framebufferHeight
                    + " beforeHandClear="
                    + beforeHandClear;
                NHUpscale.LOG.info("Motion vectors: {}", depthInfo);
            }
            if (irisDepth > 0 && UpscaleConfig.motionUseIrisDepth) depthTex = irisDepth;
            if (UpscaleConfig.motionDepthSource == 1 && irisNoTrans > 0) depthTex = irisNoTrans;
            if (UpscaleConfig.motionDepthSource == 2 && irisNoHand > 0) depthTex = irisNoHand;
            lastDepthSource = depthTex;
            if (probeRequested || UpscaleConfig.motionDiagnostics) diagnoseBoundDepth(source, depthTex);
            if (depthTex <= 0) {
                ranThisFrame = false;
                source.bindFramebuffer(true); // ensure() may just have bound the motion framebuffer
                fail("no depth texture on the world framebuffer", null);
                return;
            }
            float[] invJProj = FrameState.invert(FrameState.jitteredProjection);
            float[] invMv = FrameState.invert(FrameState.modelView);
            float[] vp = FrameState.mul(FrameState.projection, FrameState.modelView);
            float[] prevVp = FrameState.reset ? vp
                : FrameState.mul(FrameState.previousProjection, FrameState.previousModelView);
            float[] delta = FrameState.reset ? new float[3] : FrameState.cameraDelta;
            boolean dh = Features.dhLod && DhCompat.sample();
            dhUsedThisFrame = dh;

            State s = State.save();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            GL11.glViewport(0, 0, width, height);
            GL20.glUseProgram(program);
            GL30.glBindVertexArray(vao);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTex);
            GL20.glUniform1i(uDepth, 0);
            matrix(uInvJProj, invJProj);
            matrix(uInvMv, invMv);
            matrix(uVp, vp);
            matrix(uPrevVp, prevVp);
            GL20.glUniform3f(uDelta, delta[0], delta[1], delta[2]);
            GL20.glUniform2f(uSize, width, height);
            GL20.glUniform1f(uHand, 0.5f);
            GL20.glUniform1i(uHandOnly, 0);
            setDhUniforms(dh);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            if (probeRequested && !beforeHandClear) {
                lastProbe = probe();
                probeRequested = false;
            }
            s.restore();
            source.bindFramebuffer(true);
            frames++;
        } catch (Throwable t) {
            ranThisFrame = false; // the motion texture was not (fully) written: DLSS must not use it
            fail("motion pass failed", t);
            source.bindFramebuffer(true);
        }
    }

    /**
     * Distant Horizons: LOD depth on texture unit 1 and its projection; and the DLSS depth encoding (fixed
     * infinite-far projection, near 0.2) whenever DH is installed, so it never changes mid-session.
     */
    private static void setDhUniforms(boolean dh) {
        GL20.glUniform1i(uDhOn, dh ? 1 : 0);
        GL20.glUniform1i(uDhDepth, 1);
        if (dh) {
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, DhCompat.depthTex);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            matrix(uInvDhJProj, FrameState.invert(DhCompat.jitteredDhProjection));
            GL20.glUniform1i(uDhReverse, DhCompat.reverseZ ? 1 : 0);
            GL20.glUniform2f(uDhNearFar, DhCompat.projNear, DhCompat.far);
        }
        GL20.glUniform1i(uCombinedOn, DhCompat.installed() ? 1 : 0);
    }

    /**
     * End of renderWorld, after the vanilla hand: if the main pass ran before the depth clear, mark the
     * hand pixels drawn since (shaders off). Takes the probe if one is pending.
     */
    public static void finishFrame(Minecraft mc, Framebuffer source) {
        if (failed || !available || !ranThisFrame) return;
        try {
            State s = State.save();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            GL11.glViewport(0, 0, width, height);
            if (ranBeforeHandClear) {
                GL20.glUseProgram(program);
                GL30.glBindVertexArray(vao);
                GL13.glActiveTexture(GL13.GL_TEXTURE0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTexture(source));
                GL20.glUniform1i(uDepth, 0);
                GL20.glUniform1i(uHandOnly, 1);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                GL20.glUniform1i(uHandOnly, 0);
            }
            if (probeRequested) {
                lastProbe = probe();
                probeRequested = false;
            }
            s.restore();
            source.bindFramebuffer(true);
        } catch (Throwable t) {
            fail("motion hand pass failed", t);
            source.bindFramebuffer(true);
        }
    }

    /** After the upscale (screen resolution): paint the motion debug view over the world, under the HUD. */
    public static void drawDebug(Minecraft mc, Framebuffer target) {
        if (failed || !available || width <= 0) return;
        try {
            State s = State.save();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, target.framebufferObject);
            GL11.glViewport(0, 0, target.framebufferWidth, target.framebufferHeight);
            GL20.glUseProgram(debugProgram);
            GL30.glBindVertexArray(vao);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
            GL20.glUniform1i(dMotion, 0);
            GL20.glUniform2f(dOut, target.framebufferWidth, target.framebufferHeight);
            GL20.glUniform2f(dRender, width, height);
            GL20.glUniform1f(dGain, UpscaleConfig.motionDebugGain);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            s.restore();
            target.bindFramebuffer(true);
        } catch (Throwable t) {
            fail("motion debug view failed", t);
            target.bindFramebuffer(true);
        }
    }

    // ------------------------------------------------------------------ probe

    private static Probe probe() {
        final int cols = 48, rows = 27;
        Probe p = new Probe();
        p.renderW = width;
        p.renderH = height;
        p.yawDeltaDeg = FrameState.yawDeltaDeg;
        p.p00 = FrameState.projection[0];
        p.jitteredProjections = FrameState.jitteredThisFrame;
        p.jitterX = FrameState.jitterX;
        p.jitterY = FrameState.jitterY;
        FloatBuffer row = BufferUtils.createFloatBuffer(width * 4);
        float prevGround = Float.NaN;
        int prevSign = 0;
        double ratioSum = 0;
        for (int r = 0; r < rows; r++) {
            int y = (int) ((r + 0.5f) * height / rows);
            row.clear();
            GL11.glReadPixels(0, y, width, 1, GL11.GL_RGBA, GL11.GL_FLOAT, row);
            prevGround = Float.NaN;
            int prevKind = -1; // 0 ground, 1 LOD
            float prevMx = 0f;
            for (int c = 0; c < cols; c++) {
                int x = (int) ((c + 0.5f) * width / cols);
                float mx = row.get(x * 4), my = row.get(x * 4 + 1), hand = row.get(x * 4 + 2), sky = row.get(x * 4 + 3);
                float a = Math.max(Math.abs(mx), Math.abs(my));
                p.samples++;
                int kind = -1;
                if (hand > 0.5f) {
                    p.hand++;
                    p.handMaxAbs = Math.max(p.handMaxAbs, a);
                    prevGround = Float.NaN;
                } else if (sky > 0.5f) {
                    p.sky++;
                    p.skyMaxAbs = Math.max(p.skyMaxAbs, a);
                    prevGround = Float.NaN;
                } else if (hand > 0.1f) {
                    kind = 1;
                    p.lod++;
                    p.lodMaxAbs = Math.max(p.lodMaxAbs, a);
                    p.lodMeanX += mx;
                } else {
                    kind = 0;
                    p.ground++;
                    p.groundMaxAbs = Math.max(p.groundMaxAbs, a);
                    p.groundMeanX += mx;
                    p.groundMeanY += my;
                    int sign = mx > 0.05f ? 1 : mx < -0.05f ? -1 : 0;
                    if (sign != 0) {
                        if (prevSign != 0 && sign != prevSign) p.groundSignFlipsX++;
                        prevSign = sign;
                    }
                    if (!Float.isNaN(prevGround))
                        p.groundMaxStepX = Math.max(p.groundMaxStepX, Math.abs(mx - prevGround));
                    prevGround = mx;
                }
                if (kind >= 0 && prevKind >= 0 && kind != prevKind) {
                    float g = kind == 0 ? mx : prevMx, l = kind == 1 ? mx : prevMx;
                    if (Math.abs(g) > 0.05f) {
                        p.borderPairs++;
                        ratioSum += Math.abs(l) / Math.abs(g);
                    }
                }
                prevKind = kind;
                prevMx = mx;
            }
        }
        if (p.lod > 0) p.lodMeanX /= p.lod;
        if (p.borderPairs > 0) p.borderRatio = (float) (ratioSum / p.borderPairs);
        p.dhTexInfo = dhTextureInfo();
        p.dh = "dh[" + (DhCompat.available() ? "on" : "off: " + DhCompat.whyNot())
            + " used="
            + dhUsedThisFrame
            + " "
            + DhCompat.info
            + " fresh="
            + DhCompat.freshFrames
            + " stale="
            + DhCompat.staleFrames
            + " dhMatrixJitter="
            + DhCompat.dhMatrixHadOurJitter
            + " irisUniformJitters="
            + DhCompat.irisUniformJitters
            + " irisLodJitters="
            + DhCompat.irisLodJitters
            + " lastFrame="
            + DhCompat.irisUniformJittersLast
            + "/"
            + DhCompat.irisLodJittersLast
            + " "
            + p.dhTexInfo
            + "]";
        if (p.ground > 0) {
            p.groundMeanX /= p.ground;
            p.groundMeanY /= p.ground;
        }
        ByteBuffer one = BufferUtils.createByteBuffer(16);
        FloatBuffer cf = one.asFloatBuffer();
        GL11.glReadPixels(width / 2, height / 2, 1, 1, GL11.GL_RGBA, GL11.GL_FLOAT, cf);
        p.centerX = cf.get(0);
        p.centerY = cf.get(1);
        p.centerIsHandOrSky = cf.get(2) > 0.5f;
        p.centerDepth = cf.get(3) >= 0.75f ? 1f : cf.get(3) * 2f;
        return p;
    }

    /**
     * Self-test: what is really in DH's depth texture right now (size, compare mode, how many texels hold
     * LOD depth and their bounding box). Leaves texture unit 0 bound to something else; callers restore it.
     */
    private static String dhTextureInfo() {
        if (!dhUsedThisFrame || DhCompat.depthTex <= 0)
            return "tex(not used this frame) | " + DhCompat.dhFixInfo() + " | " + DhCompat.drawStats;
        StringBuilder sb = new StringBuilder("used ").append(texInfo(DhCompat.depthTex));
        sb.append(" | dhPasses/frame=")
            .append(DhCompat.dhPassesLast)
            .append(" snapshots=")
            .append(DhCompat.snapshots)
            .append(" | ")
            .append(DhCompat.afterPassInfo)
            .append(" | lodTarget")
            .append(DhCompat.lodTargetInfo)
            .append(" | ")
            .append(DhCompat.dhFixInfo())
            .append(" | ")
            .append(DhCompat.drawStats);
        int[] iris = DhCompat.irisDhDepthTextures();
        sb.append(" | iris stored=")
            .append(iris[0])
            .append(" noTranslucent=")
            .append(iris[1]);
        if (iris[0] > 0 && iris[0] != DhCompat.depthTex) sb.append(" | stored ")
            .append(texInfo(iris[0]));
        if (iris[1] > 0) sb.append(" | noTranslucent ")
            .append(texInfo(iris[1]));
        return sb.toString();
    }

    static String texInfo(int tex) {
        try {
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
            int w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
            int h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
            int fmt = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
            int cmp = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, org.lwjgl.opengl.GL14.GL_TEXTURE_COMPARE_MODE);
            if (w <= 0 || h <= 0 || (long) w * h > 16_000_000L)
                return String.format(java.util.Locale.ROOT, "tex#%d %dx%d fmt=0x%X", tex, w, h, fmt);
            ByteBuffer bytes = BufferUtils.createByteBuffer(w * h * 4);
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, bytes);
            FloatBuffer buf = bytes.asFloatBuffer();
            float[] inv = FrameState.invert(DhCompat.jitteredDhProjection);
            float distMin = Float.MAX_VALUE, distMax = 0f, dMin = 1f, dMax = 0f;
            int drawn = 0, minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y += 2) {
                for (int x = 0; x < w; x += 2) {
                    float d = buf.get(y * w + x);
                    boolean on = DhCompat.reverseZ ? d > 0f : d < 1f;
                    if (on) {
                        if ((drawn & 63) == 0) {
                            // reconstruct the camera distance exactly like motion.fsh (render-size pixel grid)
                            float nx = (x + 0.5f) / width * 2f - 1f, ny = (y + 0.5f) / height * 2f - 1f,
                                nz = d * 2f - 1f;
                            float vz = inv[2] * nx + inv[6] * ny + inv[10] * nz + inv[14];
                            float vw = inv[3] * nx + inv[7] * ny + inv[11] * nz + inv[15];
                            float dist = Math.abs(vw) > 1e-12f ? -vz / vw : -1f;
                            distMin = Math.min(distMin, dist);
                            distMax = Math.max(distMax, dist);
                        }
                        dMin = Math.min(dMin, d);
                        dMax = Math.max(dMax, d);
                        drawn++;
                        minX = Math.min(minX, x);
                        minY = Math.min(minY, y);
                        maxX = Math.max(maxX, x);
                        maxY = Math.max(maxY, y);
                    }
                }
            }
            return String.format(
                java.util.Locale.ROOT,
                "tex#%d %dx%d fmt=0x%X compare=0x%X render=%dx%d lodTexels(every 2nd)=%d box=[%d..%d]x[%d..%d] depth=%.6f..%.6f dist=%.1f..%.1f window=%.1f..%.1f",
                tex,
                w,
                h,
                fmt,
                cmp,
                width,
                height,
                drawn,
                minX,
                maxX,
                minY,
                maxY,
                dMin,
                dMax,
                distMin,
                distMax,
                DhCompat.projNear * 0.5f,
                DhCompat.far * 1.5f);
        } catch (Throwable t) {
            return "tex read failed: " + t;
        }
    }

    // ------------------------------------------------------------------ resources

    private static boolean ensure(int w, int h, int aw, int ah) throws Exception {
        if (!triedInit) {
            triedInit = true;
            int prev = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            vao = GL30.glGenVertexArrays();
            int vert = RenderScale.compile(GL20.GL_VERTEX_SHADER, RenderScale.load("fullscreen.vsh"));
            program = RenderScale
                .link(vert, RenderScale.compile(GL20.GL_FRAGMENT_SHADER, RenderScale.load("motion.fsh")));
            debugProgram = RenderScale
                .link(vert, RenderScale.compile(GL20.GL_FRAGMENT_SHADER, RenderScale.load("motion_debug.fsh")));
            uDepth = GL20.glGetUniformLocation(program, "uDepth");
            uInvJProj = GL20.glGetUniformLocation(program, "uInvJitteredProj");
            uInvMv = GL20.glGetUniformLocation(program, "uInvModelView");
            uVp = GL20.glGetUniformLocation(program, "uViewProj");
            uPrevVp = GL20.glGetUniformLocation(program, "uPrevViewProj");
            uDelta = GL20.glGetUniformLocation(program, "uCameraDelta");
            uSize = GL20.glGetUniformLocation(program, "uRenderSize");
            uHand = GL20.glGetUniformLocation(program, "uHandDistance");
            uHandOnly = GL20.glGetUniformLocation(program, "uHandOnly");
            uDhOn = GL20.glGetUniformLocation(program, "uDhOn");
            uDhDepth = GL20.glGetUniformLocation(program, "uDhDepth");
            uInvDhJProj = GL20.glGetUniformLocation(program, "uInvDhJitteredProj");
            uDhReverse = GL20.glGetUniformLocation(program, "uDhReverseZ");
            uDhNearFar = GL20.glGetUniformLocation(program, "uDhNearFar");
            uCombinedOn = GL20.glGetUniformLocation(program, "uCombinedOn");
            dMotion = GL20.glGetUniformLocation(debugProgram, "uMotion");
            dOut = GL20.glGetUniformLocation(debugProgram, "uOutputSize");
            dRender = GL20.glGetUniformLocation(debugProgram, "uRenderSize");
            dGain = GL20.glGetUniformLocation(debugProgram, "uGain");
            GL20.glUseProgram(prev);
            available = true;
            NHUpscale.LOG.info("Motion vectors: shaders ready");
        }
        if (!available) return false;
        if (aw != allocW || ah != allocH) {
            // New objects before deleting old ones (GLSM id-alias lesson).
            int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int newTex = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, newTex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                GL30.GL_RGBA16F,
                aw,
                ah,
                0,
                GL11.GL_RGBA,
                GL11.GL_FLOAT,
                (ByteBuffer) null);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            int newDepth = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, newDepth);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                GL30.GL_R32F,
                aw,
                ah,
                0,
                GL11.GL_RED,
                GL11.GL_FLOAT,
                (ByteBuffer) null);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            int newFbo = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, newFbo);
            GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, newTex, 0);
            GL30.glFramebufferTexture2D(
                GL30.GL_FRAMEBUFFER,
                GL30.GL_COLOR_ATTACHMENT1,
                GL11.GL_TEXTURE_2D,
                newDepth,
                0);
            java.nio.IntBuffer bufs = BufferUtils.createIntBuffer(2);
            bufs.put(GL30.GL_COLOR_ATTACHMENT0)
                .put(GL30.GL_COLOR_ATTACHMENT1)
                .flip();
            GL20.glDrawBuffers(bufs);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (fbo != 0) GL30.glDeleteFramebuffers(fbo);
            if (tex != 0) GL11.glDeleteTextures(tex);
            if (depthCopy != 0) GL11.glDeleteTextures(depthCopy);
            fbo = newFbo;
            tex = newTex;
            depthCopy = newDepth;
            allocW = aw;
            allocH = ah;
            width = w;
            height = h;
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                fail("motion framebuffer incomplete 0x" + Integer.toHexString(status), null);
                return false;
            }
            NHUpscale.LOG.info("Motion vectors: {}x{} (allocated {}x{})", w, h, aw, ah);
        }
        width = w; // the current render rectangle inside the (max-size) textures
        height = h;
        return true;
    }

    public static String boundInfo = "";

    /**
     * What is really bound right now (just before the hand's depth clear): framebuffer id, its depth
     * attachment, and depth values read straight from it at the centre and lower middle.
     */
    private static void diagnoseBoundDepth(Framebuffer source, int depthTex) {
        try {
            int bound = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
            int type = GL30.glGetFramebufferAttachmentParameteri(
                GL30.GL_FRAMEBUFFER,
                GL30.GL_DEPTH_ATTACHMENT,
                GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
            int name = type == 0 ? 0
                : GL30.glGetFramebufferAttachmentParameteri(
                    GL30.GL_FRAMEBUFFER,
                    GL30.GL_DEPTH_ATTACHMENT,
                    GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
            int[] vp = new int[4];
            java.nio.IntBuffer vpb = BufferUtils.createIntBuffer(16);
            GL11.glGetInteger(GL11.GL_VIEWPORT, vpb);
            vpb.get(vp, 0, 4);
            FloatBuffer d = BufferUtils.createFloatBuffer(4);
            GL11.glReadPixels(vp[2] / 2, vp[3] / 2, 1, 1, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, d);
            float center = d.get(0);
            d.clear();
            GL11.glReadPixels(vp[2] / 2, vp[3] / 5, 1, 1, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, d);
            float low = d.get(0);
            boundInfo = String.format(
                java.util.Locale.ROOT,
                "boundFbo=%d (world fb %d) depthAttach=%s#%d (we read #%d) viewport=%dx%d boundDepth center=%.5f low=%.5f",
                bound,
                source.framebufferObject,
                type == GL11.GL_TEXTURE ? "tex" : type == GL30.GL_RENDERBUFFER ? "rb" : "type" + type,
                name,
                depthTex,
                vp[2],
                vp[3],
                center,
                low);
            if (!loggedBound) {
                loggedBound = true;
                NHUpscale.LOG.info("Motion vectors: {}", boundInfo);
            }
        } catch (Throwable t) {
            boundInfo = "diag failed: " + t;
        }
    }

    private static boolean loggedBound;

    /** The depth texture Iris's gbuffer framebuffers really write to (0 without a shader pack). */
    private static int irisDepthTexture(String getter) {
        try {
            Object pm = Class.forName("net.coderbot.iris.Iris")
                .getMethod("getPipelineManager")
                .invoke(null);
            Object pipe = pm.getClass()
                .getMethod("getPipelineNullable")
                .invoke(pm);
            if (pipe == null) return 0;
            Field f = null;
            for (Class<?> c = pipe.getClass(); c != null && f == null; c = c.getSuperclass()) {
                try {
                    f = c.getDeclaredField("renderTargets");
                } catch (NoSuchFieldException ignored) {}
            }
            if (f == null) return 0;
            f.setAccessible(true);
            Object rt = f.get(pipe);
            if (rt == null) return 0;
            Object v = rt.getClass()
                .getMethod(getter)
                .invoke(rt);
            if (v instanceof Integer) return (Integer) v;
            return v == null ? 0
                : (Integer) v.getClass()
                    .getMethod("getTextureId")
                    .invoke(v);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int depthTexture(Framebuffer fb) throws Exception {
        if (depthField == null) {
            for (Field f : Framebuffer.class.getDeclaredFields()) {
                if (f.getType() == int.class && f.getName()
                    .contains("depthTextureId")) {
                    f.setAccessible(true);
                    depthField = f;
                }
            }
            if (depthField == null) throw new IllegalStateException("Angelica's depth texture field not found");
        }
        return depthField.getInt(fb);
    }

    private static final FloatBuffer MAT = BufferUtils.createFloatBuffer(16);

    private static void matrix(int location, float[] m) {
        MAT.clear();
        MAT.put(m, 0, 16)
            .flip();
        GL20.glUniformMatrix4(location, false, MAT);
    }

    private static void fail(String why, Throwable t) {
        failed = true;
        if (t != null) NHUpscale.LOG.error("NH Upscale: {} - motion vectors off", why, t);
        else NHUpscale.LOG.error("NH Upscale: {} - motion vectors off", why);
        Recovery.failed(
            Recovery.Part.MOTION,
            "Motion vectors turned off (" + why
                + (t != null ? ": " + ChatWarn.brief(t) : "")
                + ") - DLSS can't run without them.",
            true);
    }

    /**
     * Recovery (render thread): motion vectors may run again. Compiled programs are kept (recompiled only
     * if compiling was what failed); the textures are remade at the next size check, new objects before the
     * old ones are deleted.
     */
    public static void resetFailure() {
        if (!failed) return;
        failed = false;
        if (triedInit && !available) triedInit = false;
        width = height = allocW = allocH = -1;
        NHUpscale.LOG.info("NH Upscale: motion vectors back on");
    }

    /** The GL state our passes touch. */
    private static final class State {

        int program, vao, active, tex, tex1, sampler0, sampler1;
        boolean depth, blend, alpha, cull, scissor, depthMask;

        static State save() {
            State s = new State();
            s.program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            s.vao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            s.active = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            s.tex1 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            s.sampler1 = DhCompat.off("samplers") ? 0 : GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            s.tex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            s.sampler0 = DhCompat.off("samplers") ? 0 : GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            // Iris binds sampler objects to texture units (shadow ones compare depth); read our inputs raw.
            if (s.sampler0 != 0) GL33.glBindSampler(0, 0);
            if (s.sampler1 != 0) GL33.glBindSampler(1, 0);
            s.depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            s.blend = GL11.glIsEnabled(GL11.GL_BLEND);
            s.alpha = GL11.glIsEnabled(GL11.GL_ALPHA_TEST);
            s.cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
            s.scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            s.depthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_ALPHA_TEST);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glDepthMask(false);
            return s;
        }

        void restore() {
            GL20.glUseProgram(program);
            GL30.glBindVertexArray(vao);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex1);
            if (sampler0 != 0) GL33.glBindSampler(0, sampler0);
            if (sampler1 != 0) GL33.glBindSampler(1, sampler1);
            GL13.glActiveTexture(active);
            GL11.glDepthMask(depthMask);
            set(GL11.GL_DEPTH_TEST, depth);
            set(GL11.GL_BLEND, blend);
            set(GL11.GL_ALPHA_TEST, alpha);
            set(GL11.GL_CULL_FACE, cull);
            set(GL11.GL_SCISSOR_TEST, scissor);
        }

        private static void set(int cap, boolean on) {
            if (on) GL11.glEnable(cap);
            else GL11.glDisable(cap);
        }
    }
}
