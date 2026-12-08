package dev.whalestorm.nhupscale.bridge;

/**
 * A temporal upscaler running on the shared Vulkan images (DLSS through NGX, AMD FSR through the FSR SDK loader).
 *
 * <p>
 * The front end ({@link Dlss}) owns everything that is the same for every backend: the prepare pass that copies
 * colour / depth / motion into the shared images, the shared-image sizes, reset and frame-time bookkeeping, and the
 * blit of the output. A backend only creates its feature for the current shared images and records one frame.
 * Every call is on the render thread with the GL context current.
 */
public interface UpscalerBackend {

    /** Short name for logs and chat ("DLSS", "FSR"). */
    String name();

    /** The backend's own render size for this output size and render scale ((w << 32) | h); 0 = plain percentage. */
    long optimalSize(long ctx, int outW, int outH, int pct);

    /** Everything that forces a feature re-create when it changes (besides the image sizes). */
    long featureKey(long ctx, int maxW, int maxH, int outW, int outH);

    /** (Re)creates the feature for the shared images just sized to maxW x maxH -> outW x outH. */
    boolean create(long ctx, int maxW, int maxH, int outW, int outH);

    /**
     * Records and submits one frame. jitter: render pixels as applied to the projection; curW/curH: the render
     * rectangle at the origin of the max-size inputs (dynamic resolution).
     */
    boolean evaluate(long ctx, float jitterX, float jitterY, float frameMs, boolean reset, int curW, int curH);

    /** Frees the feature (the shared images and the bridge stay). */
    void release(long ctx);

    /** Quality-mode name for chat, from the render scale of the feature. */
    String qualityName(int maxW, int outW);

    /** One line for the log after a (re)create: version, path, sizes. */
    String describe(long ctx);

    /** Plain-language reason the backend can't run on this PC (null = no known reason). */
    String problem();

    /** True when {@link #problem()} can be fixed while the game runs (a missing file), so retrying helps. */
    boolean problemFixable();
}
