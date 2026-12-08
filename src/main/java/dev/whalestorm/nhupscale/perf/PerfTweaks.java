package dev.whalestorm.nhupscale.perf;

import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

/**
 * Performance tweaks (config/nhupscale.cfg, category "perf"). Defaults: flushAfterTerrain on (same picture, measured
 * faster), everything else off (= the old behaviour). All of them apply live (the hooks read these fields every frame).
 */
public final class PerfTweaks {

    public static final String CAT = "perf";

    /** Distant Horizons: draw the opaque LODs after the real terrain and skip LOD pixels hidden behind it. */
    public static volatile boolean dhDepthPrefill = false;
    /** Skip block-entity renderers that drew nothing, re-checking them every tesrThrottleInterval frames. */
    public static volatile boolean tesrThrottle = false;
    /** Block entities closer than this (blocks) are never skipped. */
    public static volatile int tesrThrottleDistance = 16;
    /** An empty block-entity renderer is called again after this many frames (a change shows up within it). */
    public static volatile int tesrThrottleInterval = 20;

    /**
     * glFlush right after the opaque terrain. The driver otherwise holds the terrain's commands while the render
     * thread spends 2+ ms on entities / block entities, and the GPU sits idle. No effect on the picture.
     */
    public static volatile boolean flushAfterTerrain = true;

    /**
     * Re-make NH Upscale's world framebuffer once more, 3 frames after a render-size change (after Iris and Distant
     * Horizons have re-made their buffers). Fixes a state where the terrain ran ~3-4x the fragment work after a size
     * change (the "Performance slower than Balanced after a DH toggle" report). Same picture.
     */
    public static volatile boolean recreateAfterResize = true;

    private PerfTweaks() {}

    public static void sync(Configuration c) {
        c.setCategoryComment(
            CAT,
            "Performance tweaks. flushAfterTerrain and recreateAfterResize are on by default (same picture, measured "
                + "faster); the others are off (off = exactly the old behaviour). All apply immediately. The "
                + "features.nhupscaleOn master switch stops all of them.");
        c.setCategoryLanguageKey(CAT, "nhupscale.config.cat.perf");
        dhDepthPrefill = lang(
            c.get(
                CAT,
                "dhDepthPrefill",
                false,
                "Distant Horizons with a shader pack: draw the LOD terrain after the normal terrain and skip LOD pixels "
                    + "hidden behind it (saves GPU time; LOD terrain can no longer poke through nearby terrain)."))
                        .getBoolean();
        flushAfterTerrain = lang(
            c.get(
                CAT,
                "flushAfterTerrain",
                true,
                "Hand the terrain's drawing commands to the GPU right after the terrain, instead of when the driver "
                    + "decides (it kept the GPU idle while entities and block entities were prepared). Same picture; "
                    + "measured +8-16% FPS at the user's base.")).getBoolean();
        recreateAfterResize = lang(
            c.get(
                CAT,
                "recreateAfterResize",
                true,
                "After a render-size change, make the world framebuffer once more a few frames later. Fixes a state "
                    + "where the terrain drew 3-4x slower after a quality change or Distant Horizons toggle. Same "
                    + "picture.")).getBoolean();
        tesrThrottle = lang(
            c.get(
                CAT,
                "tesrThrottle",
                false,
                "Block entities (tanks, pipes, ...) whose special renderer drew nothing are skipped and re-checked every "
                    + "tesrThrottleInterval frames. Saves CPU time at bases with many of them; a change can show up a few "
                    + "frames late.")).getBoolean();
        tesrThrottleDistance = lang(
            c.get(
                CAT,
                "tesrThrottleDistance",
                16,
                "Block entities closer than this many blocks are never skipped.",
                0,
                256)).getInt();
        tesrThrottleInterval = lang(
            c.get(CAT, "tesrThrottleInterval", 20, "Frames between re-checks of a skipped block entity.", 2, 240))
                .getInt();
    }

    private static Property lang(Property p) {
        return p.setLanguageKey("nhupscale.config." + p.getName());
    }
}
