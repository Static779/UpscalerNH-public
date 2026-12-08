package dev.whalestorm.nhupscale;

import java.nio.FloatBuffer;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.EntityLivingBase;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * Per-frame camera state for temporal upscaling (Phase 3), after Amplio's FrameState.
 *
 * <p>
 * Jitter: a Halton(2,3) sub-pixel offset added to every world projection this frame (world camera,
 * vanilla hand, Iris hand), as the DLSS guide requires. Matrices: the UNjittered projection and the
 * model-view of this and the previous frame, plus how far the camera moved, so the motion-vector pass
 * can work out where each pixel was last frame. Minecraft renders the world relative to the camera,
 * so a position from this frame becomes last frame's camera-relative position by adding cameraDelta.
 */
public final class FrameState {

    public static final float[] projection = new float[16];
    public static final float[] jitteredProjection = new float[16];
    public static final float[] modelView = new float[16];
    public static final float[] previousProjection = new float[16];
    public static final float[] previousModelView = new float[16];
    public static final float[] cameraDelta = new float[3];
    public static float jitterX, jitterY; // render pixels, -0.5..0.5
    public static int jitterIndex, jitterPhases;
    public static boolean jitter; // jitter applied this frame
    public static boolean reset = true; // history invalid: first frame, teleport, camera change, long gap
    public static boolean haveMatrices;
    /** How many projections got jittered this frame (world + hand); for the self-test. */
    public static int jitteredThisFrame, jitteredLastFrame;
    public static int renderWidth = 1, renderHeight = 1;
    /** Camera yaw change since the previous frame, degrees (self-test reference). */
    public static float yawDeltaDeg;
    private static float lastYaw = Float.NaN;

    private static final FloatBuffer BUF = BufferUtils.createFloatBuffer(16);
    private static final float[] tmp = new float[16];
    private static double camX, camY, camZ, prevX, prevY, prevZ;
    private static Object lastCamera, lastWorld;
    private static int lastDimension = Integer.MIN_VALUE;
    /** How many frames were flagged as a history reset (teleport, new world, dimension change...). */
    public static int resetCount;
    private static long lastFrameNs;
    private static boolean inFrame, capturedThisFrame;

    private FrameState() {}

    /** Interpolated camera (render view entity) position this frame, world blocks. */
    public static double cameraX() {
        return camX;
    }

    public static double cameraY() {
        return camY;
    }

    public static double cameraZ() {
        return camZ;
    }

    /** Before renderWorld. outputWidth = real screen width; the render size is read at projection time. */
    public static void begin(Minecraft mc, float partialTicks, int outputWidth, int renderWidthGuess,
        boolean enableJitter) {
        inFrame = true;
        capturedThisFrame = false;
        jitteredLastFrame = jitteredThisFrame;
        jitteredThisFrame = 0;
        jitter = enableJitter;
        float ratio = Math.max(1f, (float) outputWidth / Math.max(1, renderWidthGuess));
        jitterPhases = Math.max(8, (int) Math.ceil(8f * ratio * ratio));
        jitterIndex = jitterIndex % jitterPhases + 1;
        jitterX = enableJitter ? halton(jitterIndex, 2) - 0.5f : 0f;
        jitterY = enableJitter ? halton(jitterIndex, 3) - 0.5f : 0f;

        EntityLivingBase cam = mc.renderViewEntity;
        if (cam == null) return;
        prevX = camX;
        prevY = camY;
        prevZ = camZ;
        camX = cam.lastTickPosX + (cam.posX - cam.lastTickPosX) * partialTicks;
        camY = cam.lastTickPosY + (cam.posY - cam.lastTickPosY) * partialTicks;
        camZ = cam.lastTickPosZ + (cam.posZ - cam.lastTickPosZ) * partialTicks;
        cameraDelta[0] = (float) (camX - prevX);
        cameraDelta[1] = (float) (camY - prevY);
        cameraDelta[2] = (float) (camZ - prevZ);
        long now = System.nanoTime();
        float d2 = cameraDelta[0] * cameraDelta[0] + cameraDelta[1] * cameraDelta[1] + cameraDelta[2] * cameraDelta[2];
        int dim = mc.theWorld != null && mc.theWorld.provider != null ? mc.theWorld.provider.dimensionId : 0;
        reset = !haveMatrices || cam != lastCamera
            || now - lastFrameNs > 250_000_000L
            || d2 > 64f
            || mc.theWorld != lastWorld
            || dim != lastDimension;
        if (reset) resetCount++;
        lastWorld = mc.theWorld;
        lastDimension = dim;
        lastCamera = cam;
        lastFrameNs = now;
        float yaw = cam.prevRotationYaw + (cam.rotationYaw - cam.prevRotationYaw) * partialTicks;
        yawDeltaDeg = Float.isNaN(lastYaw) ? 0f : yaw - lastYaw;
        lastYaw = yaw;
    }

    /** Right after gluPerspective in setupCameraTransform: remember the clean projection, then jitter it. */
    public static void onWorldProjection() {
        if (!inFrame) return;
        Minecraft mc = Minecraft.getMinecraft();
        renderWidth = Math.max(1, mc.displayWidth); // already the small size while render scale is active
        renderHeight = Math.max(1, mc.displayHeight);
        read(GL11.GL_PROJECTION_MATRIX, projection);
        System.arraycopy(projection, 0, jitteredProjection, 0, 16);
        if (jitter) {
            addJitter(jitteredProjection);
            load(jitteredProjection);
            jitteredThisFrame++;
        }
    }

    /** End of setupCameraTransform: the camera's model-view (rotation, bobbing). */
    public static void onWorldModelView() {
        if (!inFrame) return;
        read(GL11.GL_MODELVIEW_MATRIX, modelView);
        capturedThisFrame = true;
    }

    /** Hand projections (vanilla and Iris): same jitter, current matrix mode must be PROJECTION. */
    public static void onHandProjection() {
        if (!inFrame || !jitter) return;
        read(GL11.GL_PROJECTION_MATRIX, tmp);
        addJitter(tmp);
        load(tmp);
        jitteredThisFrame++;
    }

    /** Jitter feature off: no jitter from now (the next frame's begin() keeps it off too). */
    public static void jitterOff() {
        jitter = false;
        jitterX = jitterY = 0f;
    }

    /** Upscaler feature off: no jitter, no frame in progress, history invalid when it comes back. */
    public static void featureOff() {
        inFrame = false;
        jitter = false;
        jitterX = jitterY = 0f;
        capturedThisFrame = false;
        haveMatrices = false;
        reset = true;
    }

    /** After the motion-vector pass: this frame becomes the previous one. */
    public static void end() {
        if (capturedThisFrame) {
            System.arraycopy(projection, 0, previousProjection, 0, 16);
            System.arraycopy(modelView, 0, previousModelView, 0, 16);
            haveMatrices = true;
        }
        inFrame = false;
    }

    public static boolean capturedThisFrame() {
        return capturedThisFrame;
    }

    /** True between begin() and end() while jitter is on (and the world projection was captured). */
    public static boolean jitterActive() {
        return inFrame && jitter && capturedThisFrame;
    }

    /** Adds this frame's jitter to a column-major projection (used for Distant Horizons' own projections). */
    public static void jitterInPlace(float[] m) {
        addJitter(m);
    }

    // clip.xy += jitterNdc * clip.w (column-major), so the image shifts by jitter render pixels
    private static void addJitter(float[] m) {
        float x = 2f * jitterX / renderWidth, y = 2f * jitterY / renderHeight;
        for (int c = 0; c < 4; c++) {
            m[c * 4] += x * m[c * 4 + 3];
            m[c * 4 + 1] += y * m[c * 4 + 3];
        }
    }

    private static void read(int which, float[] out) {
        BUF.clear();
        GL11.glGetFloat(which, BUF);
        BUF.get(out, 0, 16);
    }

    private static void load(float[] m) {
        BUF.clear();
        BUF.put(m, 0, 16)
            .flip();
        GL11.glLoadMatrix(BUF);
    }

    static float halton(int index, int base) {
        float result = 0f, f = 1f;
        for (int i = index; i > 0; i /= base) {
            f /= base;
            result += f * (i % base);
        }
        return result;
    }

    // ------------------------------------------------------------------ small matrix helpers (column-major)

    public static float[] mul(float[] a, float[] b) {
        float[] r = new float[16];
        for (int c = 0; c < 4; c++) {
            for (int row = 0; row < 4; row++) {
                float s = 0;
                for (int k = 0; k < 4; k++) s += a[k * 4 + row] * b[c * 4 + k];
                r[c * 4 + row] = s;
            }
        }
        return r;
    }

    public static float[] invert(float[] m) {
        float[] inv = new float[16];
        inv[0] = m[5] * m[10] * m[15] - m[5] * m[11] * m[14]
            - m[9] * m[6] * m[15]
            + m[9] * m[7] * m[14]
            + m[13] * m[6] * m[11]
            - m[13] * m[7] * m[10];
        inv[4] = -m[4] * m[10] * m[15] + m[4] * m[11] * m[14]
            + m[8] * m[6] * m[15]
            - m[8] * m[7] * m[14]
            - m[12] * m[6] * m[11]
            + m[12] * m[7] * m[10];
        inv[8] = m[4] * m[9] * m[15] - m[4] * m[11] * m[13]
            - m[8] * m[5] * m[15]
            + m[8] * m[7] * m[13]
            + m[12] * m[5] * m[11]
            - m[12] * m[7] * m[9];
        inv[12] = -m[4] * m[9] * m[14] + m[4] * m[10] * m[13]
            + m[8] * m[5] * m[14]
            - m[8] * m[6] * m[13]
            - m[12] * m[5] * m[10]
            + m[12] * m[6] * m[9];
        inv[1] = -m[1] * m[10] * m[15] + m[1] * m[11] * m[14]
            + m[9] * m[2] * m[15]
            - m[9] * m[3] * m[14]
            - m[13] * m[2] * m[11]
            + m[13] * m[3] * m[10];
        inv[5] = m[0] * m[10] * m[15] - m[0] * m[11] * m[14]
            - m[8] * m[2] * m[15]
            + m[8] * m[3] * m[14]
            + m[12] * m[2] * m[11]
            - m[12] * m[3] * m[10];
        inv[9] = -m[0] * m[9] * m[15] + m[0] * m[11] * m[13]
            + m[8] * m[1] * m[15]
            - m[8] * m[3] * m[13]
            - m[12] * m[1] * m[11]
            + m[12] * m[3] * m[9];
        inv[13] = m[0] * m[9] * m[14] - m[0] * m[10] * m[13]
            - m[8] * m[1] * m[14]
            + m[8] * m[2] * m[13]
            + m[12] * m[1] * m[10]
            - m[12] * m[2] * m[9];
        inv[2] = m[1] * m[6] * m[15] - m[1] * m[7] * m[14]
            - m[5] * m[2] * m[15]
            + m[5] * m[3] * m[14]
            + m[13] * m[2] * m[7]
            - m[13] * m[3] * m[6];
        inv[6] = -m[0] * m[6] * m[15] + m[0] * m[7] * m[14]
            + m[4] * m[2] * m[15]
            - m[4] * m[3] * m[14]
            - m[12] * m[2] * m[7]
            + m[12] * m[3] * m[6];
        inv[10] = m[0] * m[5] * m[15] - m[0] * m[7] * m[13]
            - m[4] * m[1] * m[15]
            + m[4] * m[3] * m[13]
            + m[12] * m[1] * m[7]
            - m[12] * m[3] * m[5];
        inv[14] = -m[0] * m[5] * m[14] + m[0] * m[6] * m[13]
            + m[4] * m[1] * m[14]
            - m[4] * m[2] * m[13]
            - m[12] * m[1] * m[6]
            + m[12] * m[2] * m[5];
        inv[3] = -m[1] * m[6] * m[11] + m[1] * m[7] * m[10]
            + m[5] * m[2] * m[11]
            - m[5] * m[3] * m[10]
            - m[9] * m[2] * m[7]
            + m[9] * m[3] * m[6];
        inv[7] = m[0] * m[6] * m[11] - m[0] * m[7] * m[10]
            - m[4] * m[2] * m[11]
            + m[4] * m[3] * m[10]
            + m[8] * m[2] * m[7]
            - m[8] * m[3] * m[6];
        inv[11] = -m[0] * m[5] * m[11] + m[0] * m[7] * m[9]
            + m[4] * m[1] * m[11]
            - m[4] * m[3] * m[9]
            - m[8] * m[1] * m[7]
            + m[8] * m[3] * m[5];
        inv[15] = m[0] * m[5] * m[10] - m[0] * m[6] * m[9]
            - m[4] * m[1] * m[10]
            + m[4] * m[2] * m[9]
            + m[8] * m[1] * m[6]
            - m[8] * m[2] * m[5];
        float det = m[0] * inv[0] + m[1] * inv[4] + m[2] * inv[8] + m[3] * inv[12];
        if (det == 0) return inv;
        float invDet = 1f / det;
        for (int i = 0; i < 16; i++) inv[i] *= invDet;
        return inv;
    }
}
