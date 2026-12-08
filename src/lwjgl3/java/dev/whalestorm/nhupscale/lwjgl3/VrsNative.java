package dev.whalestorm.nhupscale.lwjgl3;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.NVShadingRateImage;

/**
 * LWJGL3-only half of Variable Rate Shading (GL_NV_shading_rate_image). Primitive-only signatures so the
 * LWJGL2-compiled caller never touches an LWJGL3 type. All methods need a current GL context.
 *
 * The rate image is rebuilt right before each VRS pass from the CURRENT frame: the depth buffer (depth edges and
 * creases), the pre-hand depth (hand pixels), and the colour buffer the pass is about to read (colour edges).
 * A tile is coarsened only when it has no depth/hand edge and the colour error a 2x2 (4x4) block would make - each
 * pixel against its block's anchor pixel - stays within the threshold. Palette: 0=1x1, 1=2x2, 2=4x4, 3=1x1 (edge).
 * Texture units 29..31 and image unit 7 are used for the update dispatch; previous bindings are restored.
 */
@me.eigenraven.lwjgl3ify.api.Lwjgl3Aware
public final class VrsNative {

    public static final int RATE_1X1 = 0, RATE_2X2 = 1, RATE_4X4 = 2;
    private static final int UNIT_DEPTH = 29, UNIT_HAND = 30, UNIT_COLOR = 31, IMG_DST = 7;

    // Runs one 16x16 work group per rate-image texel. Pixel coordinates are in the pass's (scaled) framebuffer space;
    // uInvScale maps them back to full-resolution depth/colour texels.
    private static final String CS = "#version 430\n" + "layout(local_size_x=16, local_size_y=16) in;\n"
        + "layout(binding=29) uniform sampler2D uDepth;\n"
        + "layout(binding=30) uniform sampler2D uHand;\n"
        + "layout(binding=31) uniform sampler2D uColor;\n"
        + "layout(r8ui, binding=7) uniform writeonly uimage2D uDst;\n"
        + "uniform ivec2 uPassSize;\n" // pass viewport size (scaled)
        + "uniform ivec2 uFullSize;\n" // full-resolution texture size
        + "uniform vec2 uInvScale;\n" // full / pass
        + "uniform ivec2 uTile;\n" // rate-image texel size in pixels
        + "uniform vec4 uThr;\n" // x = colour edge, y = depth relative crease, z = depth abs eps, w = maxRate (0,1,2)
        + "uniform int uUseHand;\n"
        + "shared uint sEdge; shared uint sErr2; shared uint sErr4;\n"
        + "ivec2 fullPx(ivec2 p){ return clamp(ivec2((vec2(p) + 0.5) * uInvScale), ivec2(0), uFullSize - 1); }\n"
        + "float dep(ivec2 p){ return texelFetch(uDepth, fullPx(clamp(p, ivec2(0), uPassSize - 1)), 0).r; }\n"
        + "vec3 col(ivec2 p){ vec3 c = max(texelFetch(uColor, fullPx(clamp(p, ivec2(0), uPassSize - 1)), 0).rgb, vec3(0.0));\n"
        + "  return sqrt(min(c, vec3(16.0))); }\n" // ~perceptual (gamma 2) so dark gradients count
        + "bool crease(float a, float b, float c){\n" // b is the centre; raw depth is affine on a plane, so 2nd diff ~
                                                      // 0
        + "  float d2 = abs(a + c - 2.0 * b); float d1 = max(abs(b - a), abs(c - b));\n"
        + "  return d2 > uThr.y * d1 + uThr.z; }\n"
        + "void main(){\n"
        + "  if (gl_LocalInvocationIndex == 0u) { sEdge = 0u; sErr2 = 0u; sErr4 = 0u; }\n"
        + "  barrier();\n"
        + "  ivec2 tile = ivec2(gl_WorkGroupID.xy);\n"
        + "  // one invocation per pixel when the tile is 16x16, otherwise loop\n"
        + "  for (int oy = int(gl_LocalInvocationID.y); oy < uTile.y; oy += 16) {\n"
        + "   for (int ox = int(gl_LocalInvocationID.x); ox < uTile.x; ox += 16) {\n"
        + "    ivec2 p = tile * uTile + ivec2(ox, oy);\n"
        + "    if (any(greaterThanEqual(p, uPassSize))) continue;\n"
        + "    float d = dep(p);\n"
        + "    bool e = crease(dep(p - ivec2(1, 0)), d, dep(p + ivec2(1, 0))) || crease(dep(p - ivec2(0, 1)), d, dep(p + ivec2(0, 1)));\n"
        + "    if (uUseHand != 0) { float h = texelFetch(uHand, fullPx(p), 0).r; if (d < h - 1e-7) e = true; }\n"
        + "    vec3 c = col(p);\n"
        // The error coarse shading would make: a 2x2 (4x4) coarse pixel shades once and fills its block, so each
        // pixel's distance to its block's anchor pixel. The old test took the largest step to ANY neighbour, across
        // block borders too, so texture detail and dither failed every tile (QA2 VR-CH-on: 100.0% 1x1 at 0.004).
        + "    vec3 e2 = abs(col(p & ~1) - c); vec3 e4 = abs(col(p & ~3) - c);\n"
        + "    float g2 = max(max(e2.r, e2.g), e2.b), g4 = max(max(e4.r, e4.g), e4.b);\n"
        + "    if (e) atomicOr(sEdge, 1u);\n"
        + "    atomicMax(sErr2, uint(min(g2, 1.0) * 65535.0));\n"
        + "    atomicMax(sErr4, uint(min(g4, 1.0) * 65535.0));\n"
        + "   }\n"
        + "  }\n"
        + "  barrier();\n"
        + "  if (gl_LocalInvocationIndex == 0u) {\n"
        + "    float g2 = float(sErr2) / 65535.0, g4 = float(sErr4) / 65535.0;\n"
        + "    uint r = 0u;\n"
        + "    if (sEdge != 0u) r = 3u; else {\n" // 3 = full rate because of a depth / hand edge (stats only)
        + "      if (uThr.w >= 2.0 && g4 <= uThr.x) r = 2u; else if (uThr.w >= 1.0 && g2 <= uThr.x) r = 1u;\n"
        + "    }\n"
        + "    imageStore(uDst, tile, uvec4(r));\n"
        + "  }\n"
        + "}\n";

    private static int program, uPassSize, uFullSize, uInvScale, uTile, uThr, uUseHand;
    private static int tex, texW, texH, tileW = 16, tileH = 16;
    private static boolean paletteSet;

    private VrsNative() {}

    /**
     * GL 4.3 + GL_NV_shading_rate_image, read from the driver directly. Not via GL.getCapabilities(): in this package
     * (unlike the fork's excluded com.gtnewhorizons.angelica.lwjgl3) Angelica's redirector rewrites that call, and the
     * first in-game run reported the extension missing on an RTX 3070 that the fork build used.
     */
    public static boolean isSupported() {
        int major = GL11C.glGetInteger(GL30C.GL_MAJOR_VERSION), minor = GL11C.glGetInteger(GL30C.GL_MINOR_VERSION);
        if (major < 4 || (major == 4 && minor < 3)) return false;
        int n = GL11C.glGetInteger(GL30C.GL_NUM_EXTENSIONS);
        for (int i = 0; i < n; i++) {
            if ("GL_NV_shading_rate_image".equals(Calls.stringi(GL11C.GL_EXTENSIONS, i))) return true;
        }
        return false;
    }

    /** For the log: what isSupported() saw. */
    public static String describeSupport() {
        return "GL " + GL11C.glGetInteger(GL30C.GL_MAJOR_VERSION)
            + "."
            + GL11C.glGetInteger(GL30C.GL_MINOR_VERSION)
            + ", "
            + GL11C.glGetInteger(GL30C.GL_NUM_EXTENSIONS)
            + " extensions, renderer "
            + GL11C.glGetString(GL11C.GL_RENDERER);
    }

    public static boolean hasImage() {
        return tex != 0;
    }

    public static int imageWidth() {
        return texW;
    }

    public static int imageHeight() {
        return texH;
    }

    public static int tileWidth() {
        return tileW;
    }

    public static int tileHeight() {
        return tileH;
    }

    private static void ensureProgram() {
        if (program != 0) return;
        final int cs = GL20C.glCreateShader(GL43C.GL_COMPUTE_SHADER);
        GL20C.glShaderSource(cs, CS);
        GL20C.glCompileShader(cs);
        if (GL20C.glGetShaderi(cs, GL20C.GL_COMPILE_STATUS) == 0) {
            final String log = GL20C.glGetShaderInfoLog(cs);
            GL20C.glDeleteShader(cs);
            throw new IllegalStateException("VRS compute shader failed: " + log);
        }
        final int prog = GL20C.glCreateProgram();
        GL20C.glAttachShader(prog, cs);
        GL20C.glLinkProgram(prog);
        GL20C.glDeleteShader(cs);
        if (GL20C.glGetProgrami(prog, GL20C.GL_LINK_STATUS) == 0) {
            final String log = GL20C.glGetProgramInfoLog(prog);
            GL20C.glDeleteProgram(prog);
            throw new IllegalStateException("VRS compute program failed to link: " + log);
        }
        program = prog;
        uPassSize = GL20C.glGetUniformLocation(prog, "uPassSize");
        uFullSize = GL20C.glGetUniformLocation(prog, "uFullSize");
        uInvScale = GL20C.glGetUniformLocation(prog, "uInvScale");
        uTile = GL20C.glGetUniformLocation(prog, "uTile");
        uThr = GL20C.glGetUniformLocation(prog, "uThr");
        uUseHand = GL20C.glGetUniformLocation(prog, "uUseHand");
    }

    /** (Re)creates the rate image so it covers a pass of the given size. */
    private static void ensureImage(int passW, int passH) {
        tileW = Math.max(1, GL11C.glGetInteger(NVShadingRateImage.GL_SHADING_RATE_IMAGE_TEXEL_WIDTH_NV));
        tileH = Math.max(1, GL11C.glGetInteger(NVShadingRateImage.GL_SHADING_RATE_IMAGE_TEXEL_HEIGHT_NV));
        final int w = (passW + tileW - 1) / tileW, h = (passH + tileH - 1) / tileH;
        if (tex != 0 && w <= texW && h <= texH) return;
        if (tex != 0) GL11C.glDeleteTextures(tex);
        final int prevTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        tex = GL11C.glGenTextures();
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
        GL42C.glTexStorage2D(GL11C.GL_TEXTURE_2D, 1, GL30C.GL_R8UI, w, h);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex);
        texW = w;
        texH = h;
        if (!paletteSet) {
            final int[] palette = { NVShadingRateImage.GL_SHADING_RATE_1_INVOCATION_PER_PIXEL_NV,
                NVShadingRateImage.GL_SHADING_RATE_1_INVOCATION_PER_2X2_PIXELS_NV,
                NVShadingRateImage.GL_SHADING_RATE_1_INVOCATION_PER_4X4_PIXELS_NV,
                NVShadingRateImage.GL_SHADING_RATE_1_INVOCATION_PER_PIXEL_NV, };
            Calls.palette(0, 0, palette);
            paletteSet = true;
        }
    }

    /**
     * Rebuilds the rate image for one pass. depthTex/handTex/colorTex are full-resolution textures of fullW x fullH;
     * the pass draws passW x passH at the framebuffer origin. handTex = 0 disables the hand test.
     * Restores the program, active texture unit and the three texture-unit bindings it touches.
     */
    public static void update(int depthTex, int handTex, int colorTex, int fullW, int fullH, int passW, int passH,
        float colorThr, float creaseRel, float depthEps, int maxRate) {
        ensureImage(passW, passH);
        ensureProgram();
        final int prevProgram = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        final int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        final int[] units = { UNIT_DEPTH, UNIT_HAND, UNIT_COLOR };
        final int[] texs = { depthTex, handTex != 0 ? handTex : depthTex, colorTex };
        final int[] prevTex = new int[3], prevSampler = new int[3];
        for (int i = 0; i < 3; i++) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + units[i]);
            prevTex[i] = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            prevSampler[i] = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texs[i]);
            if (prevSampler[i] != 0) GL33C.glBindSampler(units[i], 0);
        }
        GL20C.glUseProgram(program);
        GL20C.glUniform2i(uPassSize, passW, passH);
        GL20C.glUniform2i(uFullSize, fullW, fullH);
        GL20C.glUniform2f(uInvScale, (float) fullW / passW, (float) fullH / passH);
        GL20C.glUniform2i(uTile, tileW, tileH);
        GL20C.glUniform4f(uThr, colorThr, creaseRel, depthEps, maxRate);
        GL20C.glUniform1i(uUseHand, handTex != 0 ? 1 : 0);
        GL42C.glBindImageTexture(IMG_DST, tex, 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_R8UI);
        final int gx = (passW + tileW - 1) / tileW, gy = (passH + tileH - 1) / tileH;
        GL43C.glDispatchCompute(gx, gy, 1);
        // Texels outside the pass area keep older values; the viewport clips them, so they are never used.
        GL42C.glMemoryBarrier(
            GL42C.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL42C.GL_TEXTURE_FETCH_BARRIER_BIT
                | GL42C.GL_FRAMEBUFFER_BARRIER_BIT
                | GL42C.GL_PIXEL_BUFFER_BARRIER_BIT);
        GL42C.glBindImageTexture(IMG_DST, 0, 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_R8UI);
        GL20C.glUseProgram(prevProgram);
        for (int i = 0; i < 3; i++) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + units[i]);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex[i]);
            if (prevSampler[i] != 0) GL33C.glBindSampler(units[i], prevSampler[i]);
        }
        GL13C.glActiveTexture(prevActive);
    }

    /** Tile counts per rate index [1x1, 2x2, 4x4] over the w x h tiles in use. Reads back (GPU stall); call rarely. */
    public static int[] readStats(int passW, int passH) {
        final int[] counts = new int[4]; // 1x1 (colour), 2x2, 4x4, 1x1 (depth/hand edge)
        if (tex == 0) return counts;
        final int w = Math.min(texW, (passW + tileW - 1) / tileW), h = Math.min(texH, (passH + tileH - 1) / tileH);
        final int prevTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        final int prevPack = GL11C.glGetInteger(GL11C.GL_PACK_ALIGNMENT);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
        GL11C.glPixelStorei(GL11C.GL_PACK_ALIGNMENT, 1);
        final ByteBuffer buf = BufferUtils.createByteBuffer(texW * texH);
        GL11C.glGetTexImage(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_RED_INTEGER, GL11C.GL_UNSIGNED_BYTE, buf);
        GL11C.glPixelStorei(GL11C.GL_PACK_ALIGNMENT, prevPack);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                final int r = buf.get(y * texW + x) & 0xFF;
                if (r < counts.length) counts[r]++;
            }
        }
        return counts;
    }

    public static void enable() {
        Calls.bind(tex);
        GL11C.glEnable(NVShadingRateImage.GL_SHADING_RATE_IMAGE_NV);
    }

    public static void disable() {
        GL11C.glDisable(NVShadingRateImage.GL_SHADING_RATE_IMAGE_NV);
    }

    public static void destroy() {
        if (tex != 0) GL11C.glDeleteTextures(tex);
        if (program != 0) GL20C.glDeleteProgram(program);
        tex = 0;
        program = 0;
        texW = 0;
        texH = 0;
    }

    /**
     * glGetStringi and the two NV_shading_rate_image entry points through method handles. Angelica's GLSM redirector
     * has no mapping for them and logged "Unmapped GL call ... in ...VrsNative reached the redirector" for each call
     * site at class load (QA 2026-12-01). A handle has no INVOKESTATIC for the redirector to see; the same LWJGL
     * functions run (direct GL, which these never went through GLSM for anyway).
     */
    // Its own class file: lwjgl3ify judges @Lwjgl3Aware per class, so without this its org.lwjgl references were
    // relocated to org.lwjglx and the class failed to initialise (QA boot 2, 2026-12-01: NoClassDefFoundError).
    @me.eigenraven.lwjgl3ify.api.Lwjgl3Aware
    private static final class Calls {

        private static final MethodHandle STRINGI, BIND, PALETTE;
        static {
            try {
                MethodHandles.Lookup l = MethodHandles.publicLookup();
                STRINGI = l
                    .findStatic(GL30C.class, "glGetStringi", MethodType.methodType(String.class, int.class, int.class));
                BIND = l.findStatic(
                    NVShadingRateImage.class,
                    "glBindShadingRateImageNV",
                    MethodType.methodType(void.class, int.class));
                PALETTE = l.findStatic(
                    NVShadingRateImage.class,
                    "glShadingRateImagePaletteNV",
                    MethodType.methodType(void.class, int.class, int.class, int[].class));
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        static String stringi(int name, int index) {
            try {
                return (String) STRINGI.invokeExact(name, index);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        static void bind(int tex) {
            try {
                BIND.invokeExact(tex);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        static void palette(int viewport, int first, int[] rates) {
            try {
                PALETTE.invokeExact(viewport, first, rates);
            } catch (Throwable t) {
                throw rethrow(t);
            }
        }

        private static RuntimeException rethrow(Throwable t) {
            if (t instanceof RuntimeException) return (RuntimeException) t;
            if (t instanceof Error) throw (Error) t;
            return new RuntimeException(t);
        }
    }
}
