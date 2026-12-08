package dev.whalestorm.nhupscale.fold;

import net.coderbot.iris.shadow.ShadowMatrices;
import net.minecraft.client.Minecraft;

import com.gtnewhorizons.angelica.compat.toremove.MatrixStack;

/**
 * Shader shadow-map throttle, ported from the Angelica fork (commits 2919caa6 + 7183bfd2) to mixins on stock
 * Angelica 2.2.47. Re-renders the shadow map only every {@link FoldConfig#shadowUpdateInterval}-th frame. On a skipped
 * frame the previous shadow maps are kept (their clears and shadow computes are skipped too, otherwise they would be
 * empty and shadows flicker), and the shadowModelView handed to the pack is built around the camera position the
 * reused map was rendered from, translated by the camera's motion since then, so lookups still match the map.
 *
 * <p>
 * The fork kept the frame counter on the ShadowRenderer instance; here it is static and reset by the ShadowRenderer
 * constructor, which gives the same fresh state per pipeline (shader reload, pack switch).
 */
public final class ShadowThrottle {

    /** Test hook: true = old behaviour (targets cleared on skipped frames, no camera compensation). */
    public static boolean TEST_LEGACY_THROTTLE = false;

    private static int shadowFramesSinceRender;
    private static Object lastShadowWorld;
    private static int lastShadowDisplayW = -1, lastShadowDisplayH = -1;
    private static boolean skipThisFrame, haveRenderCam;
    private static double renderCamX, renderCamY, renderCamZ;
    private static float renderInterval;

    /** Test hook: false = old behaviour (frames around a shadow snap-grid crossing may reuse the previous map). */
    public static boolean FORCE_ON_SNAP = true;
    /**
     * Also redraw on the frames just before a crossing: the camera is expected to cross within this many frames at its
     * current speed. Measured 2026-12-01 (Eclipse, interval 3, vertical path): redrawing only on and after the crossing
     * frame left 1-4 dark frames per 20 s run; adding one frame of look-ahead left none.
     */
    public static int SNAP_LOOKAHEAD_FRAMES = 1;
    private static double prevEX, prevEY, prevEZ;

    /**
     * After any pipeline rebuild (shader reload, pack switch: a new ShadowRenderer), world/dimension change or resize,
     * no frame may reuse a shadow map until this many shadow passes have really completed. Measured by the Chroma
     * agent on the fork build (r06fix_burst): interval 2 right after a reload showed a 46.7 frame-to-frame difference
     * (white fog, no shadows) against about 2 without the reload.
     */
    public static int WARMUP_RENDERS = 10;

    private static int completedRenders;

    /** Statistics for the module status / test log. */
    public static long framesSkipped, framesRendered, rebuilds, framesForcedBySnap;

    private ShadowThrottle() {}

    /** ShadowRenderer constructor (new pipeline): fresh state, exactly as a new fork ShadowRenderer instance. */
    public static void reset() {
        rebuilds++;
        completedRenders = 0;
        dev.whalestorm.nhupscale.NHUpscale.LOG.info(
            "ShadowThrottle: new shadow pipeline (#{}), interval={}, full shadow maps for the next {} passes",
            rebuilds,
            FoldConfig.shadowUpdateInterval,
            WARMUP_RENDERS);
        haveRenderCam = false;
        skipThisFrame = false;
        shadowFramesSinceRender = 0;
        lastShadowWorld = null;
        lastShadowDisplayW = -1;
        lastShadowDisplayH = -1;
    }

    /**
     * Once per frame, BEFORE the shadow targets are cleared: true = keep last frame's shadow maps (the caller then
     * skips the shadow clears and computes).
     */
    public static boolean decideShadowSkip(boolean forceRender) {
        if (FoldConfig.shadowUpdateInterval <= 1) {
            // Interval 1 = never skip: no camera tracking or snap-grid math per frame (they only serve skipping).
            skipThisFrame = false;
            framesRendered++;
            return false;
        }
        if (forceRender) shadowFramesSinceRender = -1;
        skipThisFrame = shouldSkipShadowUpdate(Minecraft.getMinecraft()) && haveRenderCam
            && completedRenders >= WARMUP_RENDERS;
        // Evaluated every frame (it also tracks the camera motion for the look-ahead).
        final boolean nearCrossing = FORCE_ON_SNAP && haveRenderCam && snapCrossingNear();
        if (skipThisFrame && nearCrossing) {
            // The shadow camera snaps to a grid (shadowIntervalSize, 2 blocks by default). Reusing the map on the
            // frames around a grid-line crossing gave one dark frame per crossing (Eclipse: every 2 blocks of height).
            skipThisFrame = false;
            shadowFramesSinceRender = 0;
            framesForcedBySnap++;
        }
        if (skipThisFrame) framesSkipped++;
        else framesRendered++;
        return skipThisFrame && !TEST_LEGACY_THROTTLE;
    }

    /**
     * True when the snapped shadow origin for the current camera differs from the one the reused map was drawn at, or
     * will differ within {@link #SNAP_LOOKAHEAD_FRAMES} frames at the current camera speed. Same arithmetic as
     * ShadowMatrices.snapModelViewToGrid ((float) pos % interval), so it follows whatever shadowIntervalSize the pack
     * sets; interval 0 (no snapping) never forces a redraw.
     */
    private static boolean snapCrossingNear() {
        final float interval = renderInterval;
        if (Math.abs(interval) == 0.0F) return false;
        // Same position Angelica's Camera.getEntityPos() feeds the shadow matrices: interpolated entity position at eye
        // height (computed here because that getter returns a JOML type that is not on our compile classpath).
        final net.minecraft.entity.EntityLivingBase v = Minecraft.getMinecraft().renderViewEntity;
        if (v == null) return false;
        final double t = net.coderbot.iris.uniforms.CapturedRenderingState.INSTANCE.getTickDelta();
        final double ex = v.lastTickPosX + (v.posX - v.lastTickPosX) * t;
        final double ey = v.lastTickPosY + (v.posY - v.lastTickPosY) * t + v.getEyeHeight();
        final double ez = v.lastTickPosZ + (v.posZ - v.lastTickPosZ) * t;
        final double px = prevEX, py = prevEY, pz = prevEZ;
        prevEX = ex;
        prevEY = ey;
        prevEZ = ez;
        if (SNAP_LOOKAHEAD_FRAMES > 0) {
            final double k = SNAP_LOOKAHEAD_FRAMES;
            if (snapBase(ex + (ex - px) * k, interval) != snapBase(ex, interval)
                || snapBase(ey + (ey - py) * k, interval) != snapBase(ey, interval)
                || snapBase(ez + (ez - pz) * k, interval) != snapBase(ez, interval)) return true;
        }
        return snapBase(ex, interval) != snapBase(renderCamX, interval)
            || snapBase(ey, interval) != snapBase(renderCamY, interval)
            || snapBase(ez, interval) != snapBase(renderCamZ, interval);
    }

    private static float snapBase(double pos, float interval) {
        final float p = (float) pos;
        return p - p % interval;
    }

    private static boolean shouldSkipShadowUpdate(Minecraft mc) {
        final int interval = Math.max(1, Math.min(8, FoldConfig.shadowUpdateInterval));
        final Object world = mc.theWorld;
        final boolean invalid = interval <= 1 || world != lastShadowWorld
            || mc.displayWidth != lastShadowDisplayW
            || mc.displayHeight != lastShadowDisplayH
            || shadowFramesSinceRender < 0
            || shadowFramesSinceRender + 1 >= interval;
        if (invalid) {
            if (world != lastShadowWorld || mc.displayWidth != lastShadowDisplayW
                || mc.displayHeight != lastShadowDisplayH) completedRenders = 0; // rebuild-equivalent: warm up again
            lastShadowWorld = world;
            lastShadowDisplayW = mc.displayWidth;
            lastShadowDisplayH = mc.displayHeight;
            shadowFramesSinceRender = 0;
            return false;
        }
        shadowFramesSinceRender++;
        return true;
    }

    /**
     * Feature switched back on (its hooks did nothing meanwhile, so the remembered shadow camera is stale): start fresh
     * with full shadow maps for the warm-up passes, as after a pipeline rebuild.
     */
    public static void featureOn() {
        completedRenders = 0;
        haveRenderCam = false;
        skipThisFrame = false;
        shadowFramesSinceRender = 0;
        lastShadowWorld = null;
        lastShadowDisplayW = -1;
        lastShadowDisplayH = -1;
    }

    /** RETURN of renderShadows: a full shadow pass completed (not counted on frames that reused the map). */
    public static void onRenderShadowsReturn() {
        if (!skipThisFrame && completedRenders < Integer.MAX_VALUE) completedRenders++;
    }

    public static int completedRenders() {
        return completedRenders;
    }

    /** HEAD of renderShadows: true = reuse last frame's shadow textures, return at once. */
    public static boolean skipRender() {
        return skipThisFrame;
    }

    /** ShadowRenderer.createShadowModelView (static): the matrix shaders get as shadowModelView. */
    public static void createModelViewForPack(MatrixStack modelView, float angle, float intervalSize,
        float sunPathRotation, double x, double y, double z) {
        if (skipThisFrame && haveRenderCam && !TEST_LEGACY_THROTTLE) {
            // The bound shadow map was rendered around renderCam: use that matrix and move the camera-relative input
            // by the camera delta, so lookups match the reused map while the player moves.
            ShadowMatrices.createModelViewMatrix(
                modelView,
                angle,
                intervalSize,
                sunPathRotation,
                renderCamX,
                renderCamY,
                renderCamZ);
            modelView.translate(x - renderCamX, y - renderCamY, z - renderCamZ);
        } else {
            ShadowMatrices.createModelViewMatrix(modelView, angle, intervalSize, sunPathRotation, x, y, z);
        }
    }

    /** ShadowRenderer.getShadowModelView: the matrix the shadow map is actually rendered with. */
    public static void createModelViewForRender(MatrixStack modelView, float angle, float intervalSize,
        float sunPathRotation, double x, double y, double z) {
        ShadowMatrices.createModelViewMatrix(modelView, angle, intervalSize, sunPathRotation, x, y, z);
        renderInterval = intervalSize;
        renderCamX = x;
        renderCamY = y;
        renderCamZ = z;
        haveRenderCam = true;
    }
}
