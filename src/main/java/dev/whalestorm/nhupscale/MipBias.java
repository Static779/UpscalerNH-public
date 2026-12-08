package dev.whalestorm.nhupscale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureMap;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL33;

/**
 * Phase 5: texture mip LOD bias while the world renders below screen resolution, so textures are
 * sampled for the OUTPUT resolution instead of the smaller render resolution (DLSS guide:
 * bias = log2(render / display) - 1; FSR 1: log2(render / display)).
 *
 * <p>
 * With a shader pack Angelica samples terrain through GL sampler objects (Iris terrain sampler),
 * which override per-texture parameters, so the bias is set on every sampler object as well as on
 * the block and item atlases. New sampler objects are picked up by a rescan every few seconds.
 */
public final class MipBias {

    private static float applied;
    private static long lastScanMs;
    public static int samplersBiased;
    public static float current;

    private MipBias() {}

    /** Desired bias for this frame (0 = off). */
    public static float target(int renderW, int outputW, boolean dlss) {
        if (!UpscaleConfig.mipBias || renderW <= 0 || outputW <= 0 || renderW > outputW) return 0f;
        double ratio = (double) renderW / outputW;
        double bias = Math.log(ratio) / Math.log(2) + (dlss ? UpscaleConfig.dlssMipBiasOffset : 0f);
        if (renderW == outputW && !dlss) return 0f;
        return (float) Math.max(-3.0, Math.min(0.0, bias));
    }

    /** True after setting the bias threw; Recovery clears it. */
    private static boolean failed;

    public static boolean failed() {
        return failed;
    }

    /**
     * Recovery (render thread): try again. The mipBias setting itself is never changed by a failure (only
     * {@link #failed} stops {@link #apply}), so the player's choice simply applies again.
     */
    public static void resetFailure() {
        if (!failed) return;
        failed = false;
        lastScanMs = 0;
        NHUpscale.LOG.info("NH Upscale: mip bias back on (setting: {})", UpscaleConfig.mipBias);
    }

    /** Render thread, before the world draws. Cheap when nothing changed. */
    public static void apply(Minecraft mc, float bias) {
        if (failed) return;
        long now = System.currentTimeMillis();
        if (Math.abs(bias - applied) < 1e-3f && now - lastScanMs < 5000) return;
        lastScanMs = now;
        if (Math.abs(bias - applied) < 1e-3f && bias == 0f) return; // nothing to keep in sync
        try {
            int n = 0;
            for (int id = 1; id <= 512; id++) {
                if (GL33.glIsSampler(id)) {
                    GL33.glSamplerParameterf(id, GL14.GL_TEXTURE_LOD_BIAS, bias);
                    n++;
                }
            }
            samplersBiased = n;
            atlas(mc, TextureMap.locationBlocksTexture, bias);
            atlas(mc, TextureMap.locationItemsTexture, bias);
            if (Math.abs(bias - applied) >= 1e-3f) {
                NHUpscale.LOG.info("Mip bias {} -> {} ({} sampler objects + atlases)", applied, bias, n);
            }
            applied = bias;
            current = bias;
        } catch (Throwable t) {
            NHUpscale.LOG.warn("NH Upscale: could not set mip bias", t);
            failed = true;
            // apply() does nothing while failed, so take back whatever bias is on the samplers/atlases now.
            boolean cleared = clear(mc);
            Recovery.failed(
                Recovery.Part.MIP_BIAS,
                cleared ? "Sharp textures (mip bias) turned off (" + ChatWarn.brief(t) + ") - textures may look softer."
                    : "Sharp textures (mip bias) stopped working and the last setting may be stuck ("
                        + ChatWarn.brief(t)
                        + ") - textures may shimmer.",
                true);
        }
    }

    /** Best effort after a failure: bias 0 on every sampler object and both atlases. */
    private static boolean clear(Minecraft mc) {
        try {
            for (int id = 1; id <= 512; id++) {
                if (GL33.glIsSampler(id)) GL33.glSamplerParameterf(id, GL14.GL_TEXTURE_LOD_BIAS, 0f);
            }
            atlas(mc, TextureMap.locationBlocksTexture, 0f);
            atlas(mc, TextureMap.locationItemsTexture, 0f);
            applied = 0f;
            current = 0f;
            NHUpscale.LOG.info("NH Upscale: mip bias set back to 0 after the failure");
            return true;
        } catch (Throwable t) {
            NHUpscale.LOG.warn("NH Upscale: could not set the mip bias back to 0 either", t);
            return false;
        }
    }

    private static void atlas(Minecraft mc, net.minecraft.util.ResourceLocation loc, float bias) {
        ITextureObject tex = mc.getTextureManager()
            .getTexture(loc);
        if (tex == null) return;
        int prev = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex.getGlTextureId());
        GL11.glTexParameterf(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_LOD_BIAS, bias);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev);
    }
}
