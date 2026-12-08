package dev.whalestorm.nhupscale.perf;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureMap;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL33;

import dev.whalestorm.nhupscale.MipBias;
import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.RenderScale;

/**
 * Test aid (driver "call dev.whalestorm.nhupscale.perf.PerfDiag dump"): one log line with the texture-sampling state
 * the world's geometry passes depend on (block atlas mip chain / filter / LOD bias / anisotropy, every sampler
 * object's settings grouped), the main framebuffer size, and Photonics' last frame report. Used to compare the slow
 * "Performance right after a DH toggle" state with a normal one. Render thread only.
 */
public final class PerfDiag {

    private PerfDiag() {}

    public static String dump() {
        StringBuilder sb = new StringBuilder("PERFDIAG");
        try {
            Minecraft mc = Minecraft.getMinecraft();
            sb.append(
                String.format(Locale.ROOT, " mipBias=%.3f samplersBiased=%d", MipBias.current, MipBias.samplersBiased));
            sb.append(" fb=")
                .append(mc.getFramebuffer().framebufferWidth)
                .append('x')
                .append(mc.getFramebuffer().framebufferHeight)
                .append(" display=")
                .append(mc.displayWidth)
                .append('x')
                .append(mc.displayHeight)
                .append(" swap=")
                .append(RenderScale.swapActive());
            atlas(sb, "blocks", mc, TextureMap.locationBlocksTexture);
            atlas(sb, "items", mc, TextureMap.locationItemsTexture);
            Map<String, Integer> groups = new TreeMap<>();
            for (int id = 1; id <= 1024; id++) {
                if (!GL33.glIsSampler(id)) continue;
                String k = String.format(
                    Locale.ROOT,
                    "min=0x%x bias=%.2f aniso=%.0f minLod=%.0f maxLod=%.0f",
                    GL33.glGetSamplerParameteri(id, GL11.GL_TEXTURE_MIN_FILTER),
                    GL33.glGetSamplerParameterf(id, GL14.GL_TEXTURE_LOD_BIAS),
                    GL33.glGetSamplerParameterf(id, 0x84FE),
                    GL33.glGetSamplerParameterf(id, GL12.GL_TEXTURE_MIN_LOD),
                    GL33.glGetSamplerParameterf(id, GL12.GL_TEXTURE_MAX_LOD));
                groups.merge(k, 1, Integer::sum);
            }
            sb.append(" samplers=")
                .append(groups);
            double[] ph = PhotonicsStats.worldScreen();
            if (ph != null) sb.append(String.format(Locale.ROOT, " photonics world=%.2f screen=%.2f", ph[0], ph[1]));
        } catch (Throwable t) {
            sb.append(" ERR ")
                .append(t);
        }
        String s = sb.toString();
        NHUpscale.LOG.info(s);
        return s;
    }

    private static void atlas(StringBuilder sb, String name, Minecraft mc, net.minecraft.util.ResourceLocation loc) {
        ITextureObject tex = mc.getTextureManager()
            .getTexture(loc);
        if (tex == null) return;
        int id = tex.getGlTextureId();
        int prev = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
        int levels = 0;
        for (int l = 0; l < 16; l++) {
            if (GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, l, GL11.GL_TEXTURE_WIDTH) <= 0) break;
            levels++;
        }
        sb.append(
            String.format(
                Locale.ROOT,
                " %s#%d=%dx%d levels=%d maxLevel=%d min=0x%x bias=%.2f aniso=%.0f",
                name,
                id,
                GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH),
                GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT),
                levels,
                GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL),
                GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER),
                GL11.glGetTexParameterf(GL11.GL_TEXTURE_2D, GL14.GL_TEXTURE_LOD_BIAS),
                GL11.glGetTexParameterf(GL11.GL_TEXTURE_2D, 0x84FE)));
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev);
    }
    // ------------------------------------------------------------------ pipeline statistics of one profiler section

    private static final int[] STAT_TARGETS = { 0x82EE, 0x82F6, 0x82F7, 0x82F4, 0x8914 };
    private static final String[] STAT_NAMES = { "vertices", "clipIn", "clipOut", "fragShaderRuns", "samplesPassed" };
    private static int[] statQ;
    /** Frames left to measure (driver: set dev.whalestorm.nhupscale.perf.PerfDiag statFrames 30). */
    public static int statFrames;
    /** Section to measure, from its startSection until the next startSection (endStartSection). */
    public static volatile String statSection = "draw_chunk_layer_solid";
    private static boolean statOpen;
    private static final long[] statSum = new long[STAT_TARGETS.length];
    private static int statN;
    private static long fbDepthAtStat;

    /** Called by Probe.begin (profiler startSection) while statFrames > 0. */
    public static void onSection(String name) {
        try {
            if (statOpen) {
                statOpen = false;
                for (int i = 0; i < statQ.length; i++) org.lwjgl.opengl.GL15.glEndQuery(STAT_TARGETS[i]);
                for (int i = 0; i < statQ.length; i++) statSum[i] += org.lwjgl.opengl.GL15
                    .glGetQueryObjecti(statQ[i], org.lwjgl.opengl.GL15.GL_QUERY_RESULT);
                statN++;
                if (--statFrames <= 0) {
                    StringBuilder sb = new StringBuilder("PERFSTATS section=").append(statSection)
                        .append(" frames=")
                        .append(statN);
                    for (int i = 0; i < statQ.length; i++) sb.append(' ')
                        .append(STAT_NAMES[i])
                        .append('=')
                        .append(statSum[i] / Math.max(1, statN));
                    sb.append(" boundDepth=")
                        .append(fbDepthAtStat);
                    NHUpscale.LOG.info(sb.toString());
                    java.util.Arrays.fill(statSum, 0);
                    statN = 0;
                }
            }
            if (statFrames > 0 && statSection.equals(name)) {
                if (statQ == null) {
                    statQ = new int[STAT_TARGETS.length];
                    for (int i = 0; i < statQ.length; i++) statQ[i] = org.lwjgl.opengl.GL15.glGenQueries();
                }
                for (int i = 0; i < statQ.length; i++) org.lwjgl.opengl.GL15.glBeginQuery(STAT_TARGETS[i], statQ[i]);
                statOpen = true;
            }
        } catch (Throwable t) {
            statFrames = 0;
            statOpen = false;
            NHUpscale.LOG.warn("PERFSTATS failed: " + t);
        }
    }

    /**
     * Driver: force Iris to re-create its render targets next frame (same size) by giving the current world
     * framebuffer a new depth-buffer version. Tests whether a second "resize" ends the slow state.
     */
    public static String bumpDepthVersion() {
        try {
            net.minecraft.client.shader.Framebuffer fb = dev.whalestorm.nhupscale.RenderScale.scaledFramebuffer();
            if (fb == null) return "no scaled framebuffer";
            for (java.lang.reflect.Field f : net.minecraft.client.shader.Framebuffer.class.getDeclaredFields()) {
                if (f.getType() == int.class && f.getName()
                    .contains("depthBufferVersion")) {
                    f.setAccessible(true);
                    f.setInt(fb, f.getInt(fb) + 1);
                    return "depthBufferVersion -> " + f.getInt(fb);
                }
            }
            return "field not found";
        } catch (Throwable t) {
            return "failed: " + t;
        }
    }

    /**
     * Driver: depth attachment of every framebuffer Iris owns (plus parity "odd" variants) vs Iris's current depth
     * texture. One line: counts of matching / other / none, and the distinct depth ids seen.
     */
    public static String fbDump() {
        StringBuilder sb = new StringBuilder("PERFFB");
        try {
            Object pm = net.coderbot.iris.Iris.getPipelineManager();
            Object pipe = pm.getClass()
                .getMethod("getPipelineNullable")
                .invoke(pm);
            java.lang.reflect.Field rtf = pipe.getClass()
                .getDeclaredField("renderTargets");
            rtf.setAccessible(true);
            Object rt = rtf.get(pipe);
            java.lang.reflect.Field cdt = rt.getClass()
                .getDeclaredField("currentDepthTexture");
            cdt.setAccessible(true);
            int cur = cdt.getInt(rt);
            java.lang.reflect.Field owned = rt.getClass()
                .getDeclaredField("ownedFramebuffers");
            owned.setAccessible(true);
            java.util.List<?> fbs = (java.util.List<?>) owned.get(rt);
            java.util.List<Object> all = new java.util.ArrayList<>(fbs);
            for (Object f : fbs) if (f instanceof net.coderbot.iris.gl.framebuffer.ParityFramebuffer) {
                Object odd = ((net.coderbot.iris.gl.framebuffer.ParityFramebuffer) f).getOdd();
                if (odd != null) all.add(odd);
            }
            int prev = GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER_BINDING);
            int same = 0, none = 0, other = 0;
            java.util.TreeMap<Integer, Integer> ids = new java.util.TreeMap<>();
            java.lang.reflect.Method glId = net.coderbot.iris.gl.GlResource.class.getDeclaredMethod("getGlId");
            glId.setAccessible(true);
            for (Object f : all) {
                int id = (Integer) glId.invoke(f);
                org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER, id);
                int type = org.lwjgl.opengl.GL30.glGetFramebufferAttachmentParameteri(
                    org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER,
                    org.lwjgl.opengl.GL30.GL_DEPTH_ATTACHMENT,
                    org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
                int name = type == GL11.GL_TEXTURE ? org.lwjgl.opengl.GL30.glGetFramebufferAttachmentParameteri(
                    org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER,
                    org.lwjgl.opengl.GL30.GL_DEPTH_ATTACHMENT,
                    org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME) : 0;
                if (name == 0) none++;
                else if (name == cur) same++;
                else other++;
                ids.merge(name, 1, Integer::sum);
            }
            org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER, prev);
            sb.append(" currentDepth=")
                .append(cur)
                .append(" fbs=")
                .append(all.size())
                .append(" (owned ")
                .append(fbs.size())
                .append(") depthSame=")
                .append(same)
                .append(" depthOther=")
                .append(other)
                .append(" depthNone=")
                .append(none)
                .append(" ids=")
                .append(ids);
            net.minecraft.client.shader.Framebuffer sfb = dev.whalestorm.nhupscale.RenderScale.scaledFramebuffer();
            if (sfb != null) sb.append(" scaledFbDepth=")
                .append(((net.coderbot.iris.rendertarget.IRenderTargetExt) sfb).iris$getDepthTextureId());
        } catch (Throwable t) {
            sb.append(" ERR ")
                .append(t);
        }
        String s = sb.toString();
        NHUpscale.LOG.info(s);
        return s;
    }
}
