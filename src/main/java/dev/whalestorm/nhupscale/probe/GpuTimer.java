package dev.whalestorm.nhupscale.probe;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

/**
 * Thin GL timestamp-query wrapper. Only loaded when gpu=true so a missing LWJGL class cannot break Probe.
 * Core GL 3.3 queries only: Angelica's redirector maps those, while the ARB_timer_query entry points are unmapped and
 * made it log "Unmapped GL call ... ARBTimerQuery.glGetQueryObjecti64 in ...GpuTimer" at class load (QA 2026-12-01).
 * Angelica always runs a 3.3+ core context, so nothing is lost.
 */
final class GpuTimer {

    static int[] pool;

    static boolean init(int n) {
        // Version from the driver directly (capability objects can be rewritten by Angelica's redirector).
        int major = GL11.glGetInteger(GL30.GL_MAJOR_VERSION), minor = GL11.glGetInteger(GL30.GL_MINOR_VERSION);
        if (major < 3 || (major == 3 && minor < 3)) return false;
        pool = new int[n];
        for (int i = 0; i < n; i++) pool[i] = GL15.glGenQueries();
        return true;
    }

    static void stamp(int id) {
        GL33.glQueryCounter(id, GL33.GL_TIMESTAMP);
    }

    static boolean available(int id) {
        return GL15.glGetQueryObjecti(id, GL15.GL_QUERY_RESULT_AVAILABLE) != 0;
    }

    static long result(int id) {
        return GL33.glGetQueryObjecti64(id, GL15.GL_QUERY_RESULT);
    }
}
