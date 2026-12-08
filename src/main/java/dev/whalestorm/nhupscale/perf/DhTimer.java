package dev.whalestorm.nhupscale.perf;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * GPU time of Distant Horizons' LOD passes (opaque + deferred water) per frame, for the perf overlay. Timestamp
 * queries around RenderHelper.renderLods / renderDeferredLods; results are read a few frames later without stalling.
 * Does nothing while the overlay is off.
 */
public final class DhTimer {

    private static final int FRAMES = 6, PER_FRAME = 8; // span pairs per frame
    private static int[] q;
    private static final int[] used = new int[FRAMES], done = new int[FRAMES];
    private static final long[] serial = new long[FRAMES];
    private static int slot;
    private static long frameNo;
    private static boolean open, failed;
    // rolling sum for the overlay
    private static double sumMs;
    private static int n;

    private DhTimer() {}

    private static boolean ready() {
        if (failed || !UpscaleConfig.perfOverlay || !dev.whalestorm.nhupscale.Features.perfOverlay) return false;
        if (q != null) return true;
        try {
            int major = GL11.glGetInteger(GL30.GL_MAJOR_VERSION), minor = GL11.glGetInteger(GL30.GL_MINOR_VERSION);
            if (major < 3 || (major == 3 && minor < 3)) {
                failed = true;
                return false;
            }
            q = new int[FRAMES * PER_FRAME * 2];
            for (int i = 0; i < q.length; i++) q[i] = GL15.glGenQueries();
            return true;
        } catch (Throwable t) {
            failed = true;
            return false;
        }
    }

    /** Mixin: DH LOD pass HEAD. */
    public static void begin() {
        if (!ready()) return;
        int u = used[slot];
        if (open) u--; // a cancelled call left a span open: restart it
        if (u < 0 || u >= PER_FRAME) return;
        GL33.glQueryCounter(q[(slot * PER_FRAME + u) * 2], GL33.GL_TIMESTAMP);
        if (!open) used[slot] = u + 1;
        open = true;
    }

    /** Mixin: DH LOD pass RETURN. */
    public static void end() {
        if (!open || q == null) return;
        open = false;
        int u = used[slot] - 1;
        if (u < 0) return;
        GL33.glQueryCounter(q[(slot * PER_FRAME + u) * 2 + 1], GL33.GL_TIMESTAMP);
        done[slot] = u + 1;
    }

    /** Once per frame (render tick start): collect finished frames, move to the next slot. */
    public static void frame() {
        if (q == null || !UpscaleConfig.perfOverlay) return;
        open = false;
        serial[slot] = ++frameNo;
        slot = (slot + 1) % FRAMES;
        // the slot we are about to reuse is FRAMES-1 frames old: read it if done, else drop it
        int s = slot;
        int u = done[s];
        if (u > 0) {
            int last = q[(s * PER_FRAME + u - 1) * 2 + 1];
            if (GL15.glGetQueryObjecti(last, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                long ns = 0;
                for (int i = 0; i < u; i++) {
                    long a = GL33.glGetQueryObjecti64(q[(s * PER_FRAME + i) * 2], GL15.GL_QUERY_RESULT);
                    long b = GL33.glGetQueryObjecti64(q[(s * PER_FRAME + i) * 2 + 1], GL15.GL_QUERY_RESULT);
                    if (b > a) ns += b - a;
                }
                sumMs += ns / 1e6;
                n++;
            }
        } else if (serial[s] != 0) {
            n++; // a frame without DH passes counts as 0 ms
        }
        used[s] = 0;
        done[s] = 0;
    }

    /** Average DH GPU ms since the last call, or -1 if nothing was measured. */
    public static double takeAverageMs() {
        if (n == 0) return -1;
        double r = sumMs / n;
        sumMs = 0;
        n = 0;
        return r;
    }
}
