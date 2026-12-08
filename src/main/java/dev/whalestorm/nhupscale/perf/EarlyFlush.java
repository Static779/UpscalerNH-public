package dev.whalestorm.nhupscale.perf;

import org.lwjgl.opengl.GL11;

/**
 * perf.flushAfterTerrain (bit 2, the one that measured faster) plus test bits. glFlush at chosen points early in the
 * world render, so commands the driver is still holding
 * reach an idle GPU sooner. Bit mask {@link #mask}: 1 = after Iris's beginLevelRendering (clears, horizon,
 * PhotonicsNH frame update), 2 = after the opaque terrain (sortAndRender pass 0), 4 = after entities / block
 * entities, 8 = start of beginLevelRendering (before PhotonicsNH's frame update). 0 = off (default, nothing happens).
 */
public final class EarlyFlush {

    public static volatile int mask = 0;
    public static long flushes;

    private EarlyFlush() {}

    public static void at(int bit) {
        if (!dev.whalestorm.nhupscale.Features.master) return; // master switch off: pure Angelica path
        if ((mask & bit) == 0 && !(bit == 2 && PerfTweaks.flushAfterTerrain)) return;
        GL11.glFlush();
        flushes++;
    }
}
