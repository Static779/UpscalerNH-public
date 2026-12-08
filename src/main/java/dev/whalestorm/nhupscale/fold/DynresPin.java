package dev.whalestorm.nhupscale.fold;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.client.Minecraft;
import net.minecraft.client.shader.Framebuffer;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;

import dev.whalestorm.nhupscale.DynamicRes;
import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.RenderScale;

/**
 * EXPERIMENTAL dynamic-resolution render-target pinning (config dynres_pinning.pinTargets, default off).
 *
 * <p>
 * Without it, every dynres scale step changes the swapped-in framebuffer's framebufferWidth/Height, and Iris
 * reallocates every render target (RenderTargets.resizeIfNeeded) - measured 21-38 resizes per phase, 33-69 ms
 * spikes. With it, Iris is told the ALLOCATED (max) size, so its targets never change; the world is drawn into the
 * current rectangle at the bottom-left of those targets:
 * <ul>
 * <li>gbuffer passes: vanilla/Iris viewports already follow mc.displayWidth/framebufferWidth (= current size);</li>
 * <li>composite/deferred passes: their viewport (target size x pass scale) is scaled by current/allocated;</li>
 * <li>sampling: every texture()/textureLod()/textureGather()... call on any sampler that is, at run time, sized like a
 * screen target (allocated aspect, not larger) gets its coordinate multiplied by current/allocated, through the uniform
 * nhu_pinDelta (= 1 - current/allocated; 0 = unchanged, which is also its value when the uniform is never set);</li>
 * <li>viewWidth/viewHeight stay the current size (Iris reads them from framebufferWidth/Height).</li>
 * </ul>
 * Known limits, see {@link #LIMITS}.
 */
public final class DynresPin {

    public static final String LIMITS = "texelFetch/imageLoad with absolute coordinates are fine; NOT handled: "
        + "textureSize() on screen targets (returns the allocated size), mipmapped targets (coarse mips mix in texels "
        + "outside the rectangle - Complementary colortex0/colortex5 bloom), linear filtering at the rectangle's top/right "
        + "edge (1 texel of cleared data), history buffers (not cleared) sampled in the frame after a scale step use the "
        + "new rectangle (one frame of mismatch per step), samplers in arrays (samplers[i]), compute passes and "
        + "absolute-size size.buffer targets (only the current/allocated fraction of them is used), Iris CenterDepthSampler "
        + "(samples the centre of the allocated target), Distant Horizons LOD buffers";

    /**
     * Every normalised-coordinate sampling call on a plain sampler NAME, whatever the name: colortexN / gaux /
     * depthtex,
     * the composite alias {@code tex} (= colortex0), and samplers passed into helper functions under another name.
     * QA2 PIN-CH-true: the old pattern matched only the colortex/gaux/depthtex names, so Complementary's final pass
     * (texture(tex, uv) inside a helper that receives colortex3) sampled 0..1 of the max-size target and the world
     * came out shrunk by current/max into the lower-left corner with black bands. Which sampler is a screen target is
     * now decided at run time from its size (nhu_isScreen), so the name no longer matters.
     */
    private static final Pattern CALL = Pattern.compile(
        "\\b(texture|texture2D|textureLod|texture2DLod|textureGrad|texture2DGrad|textureOffset|textureLodOffset|textureGradOffset|textureGather|textureGatherOffset)\\s*\\(\\s*"
            + "([A-Za-z_][A-Za-z0-9_]*)\\s*,");

    /** Samplers never sized like the screen: left alone without a run-time check (saves the size query). */
    private static final Pattern NOT_SCREEN = Pattern
        .compile("lightmap|noisetex|specular|normals|shadowtex[0-9]|shadowcolor[0-9]?|shadow|watershadow|gtexture");

    /** Sampler types that get a pass-through overload (their coordinates are never screen UVs). */
    private static final String[][] PASS_THROUGH = { { "sampler2DShadow", "vec3", "vec4" },
        { "sampler3D", "vec3", "vec4" }, { "samplerCube", "vec3", "vec4" }, { "sampler2DArray", "vec3", "vec4" },
        { "sampler2DArrayShadow", "vec4" }, { "samplerCubeShadow", "vec4" }, { "sampler1D", "float", "vec2" },
        { "isampler3D", "vec3" }, { "usampler3D", "vec3" }, { "sampler2DRect", "vec2", "vec3" } };

    /**
     * nhu_pinDelta = 1 - current/allocated (0 = nothing to do; also its value when never set), nhu_pinAlloc = the
     * allocated (pinned) target size. A sampler is a screen target when its level-0 size has the allocated aspect
     * ratio and is not larger: the full-size targets and the pack's relative-size (scale.N) buffers. Atlases, noise,
     * shadow maps and fixed-size buffers have other shapes and keep their coordinates. Tolerance: one texel of rounding
     * per side; at least 1/10 of the width (tiny textures would pass the aspect test by rounding alone).
     */
    private static final String HEADER_CORE = "uniform vec2 nhu_pinDelta;\nuniform vec2 nhu_pinAlloc;\n"
        + "bool nhu_isScreen(ivec2 s) { vec2 t = vec2(s); return nhu_pinAlloc.x > 0.5 && t.x <= nhu_pinAlloc.x + 0.5"
        + " && t.x >= max(16.0, nhu_pinAlloc.x * 0.1)"
        // Textures sized to the CURRENT rectangle (Distant Horizons' own LOD buffers follow it) are full-content.
        + " && any(greaterThan(abs(t - floor(nhu_pinAlloc * (vec2(1.0) - nhu_pinDelta) + 0.5)), vec2(1.0)))"
        + " && abs(t.x * nhu_pinAlloc.y - t.y * nhu_pinAlloc.x) <= nhu_pinAlloc.x + nhu_pinAlloc.y; }\n"
        // Screen targets are CLAMP_TO_EDGE: unpinned, a coordinate outside 0..1 (packs lay tiles out past the edge,
        // e.g.
        // Eclipse's exposure / bloom tiles sized for at least 1920x1080) reads the edge texel. Pinned, the same
        // coordinate lands on real texels outside the rectangle (QA2 PIN-EC-true: washed-out image, ghost blobs).
        // Clamp to the rectangle's edge texel centre, then scale; this also stops linear filtering across its edge.
        + "vec2 nhu_pinXY(ivec2 ts, vec2 c) { if (!nhu_isScreen(ts)) return c; vec2 k = vec2(1.0) - nhu_pinDelta;"
        + " vec2 h = 0.5 / max(vec2(ts) * k, vec2(1.0)); return clamp(c, h, vec2(1.0) - h) * k; }\n";

    private static String samplerOverloads(String type) {
        String t = "if (nhu_pinDelta == vec2(0.0)) return c; ";
        return "vec2 nhu_pinUV(" + type
            + " s, vec2 c) { "
            + t
            + "return nhu_pinXY(textureSize(s, 0), c); }\n"
            + "vec3 nhu_pinUV("
            + type
            + " s, vec3 c) { "
            + t
            + "return vec3(nhu_pinXY(textureSize(s, 0), c.xy), c.z); }\n"
            + "vec4 nhu_pinUV("
            + type
            + " s, vec4 c) { "
            + t
            + "return vec4(nhu_pinXY(textureSize(s, 0), c.xy), c.zw); }\n";
    }

    /** The header for this source: the size test, sampler2D overloads, and pass-throughs for the types it uses. */
    static String header(String src) {
        StringBuilder b = new StringBuilder(HEADER_CORE);
        b.append(samplerOverloads("sampler2D"));
        if (Pattern.compile("\\bisampler2D\\b")
            .matcher(src)
            .find()) b.append(samplerOverloads("isampler2D"));
        if (Pattern.compile("\\busampler2D\\b")
            .matcher(src)
            .find()) b.append(samplerOverloads("usampler2D"));
        for (String[] p : PASS_THROUGH) {
            if (!Pattern.compile("\\b" + p[0] + "\\b")
                .matcher(src)
                .find()) continue;
            for (int i = 1; i < p.length; i++) b.append(p[i])
                .append(" nhu_pinUV(")
                .append(p[0])
                .append(" s, ")
                .append(p[i])
                .append(" c) { return c; }\n");
        }
        return b.toString();
    }

    /** True once a shader of the current pipeline was compiled with the rewrite. */
    private static boolean compiledWithPin;
    private static int rewrittenShaders, rewrittenCalls;
    private static final Map<Integer, int[]> locCache = new HashMap<>();

    // statistics: Iris render-target resizes, logged every 10 s (counted with pinning on or off)
    private static long resizes, resizesTotal, lastLogNs, pinnedFrames;
    private static int lastLogW, lastLogH, lastRectW, lastRectH;

    private DynresPin() {}

    /** Pinning applies to this frame: shaders compiled with the rewrite, dynres running, swap active. */
    public static boolean active() {
        if (!compiledWithPin || !FoldConfig.pinTargets || !DynamicRes.enabled() || !RenderScale.swapActive())
            return false;
        return RenderScale.allocWidth() > 0 && RenderScale.allocHeight() > 0;
    }

    /** RenderTargets.resizeIfNeeded call in prepareRenderTargets: pinned size or the original one. */
    public static int targetWidth(int w) {
        return active() ? RenderScale.allocWidth() : w;
    }

    public static int targetHeight(int h) {
        return active() ? RenderScale.allocHeight() : h;
    }

    public static void onResizeCheck(boolean changed, int w, int h) {
        if (changed) {
            resizes++;
            resizesTotal++;
        }
        Framebuffer fb = Minecraft.getMinecraft()
            .getFramebuffer();
        lastLogW = w;
        lastLogH = h;
        lastRectW = fb.framebufferWidth;
        lastRectH = fb.framebufferHeight;
        if (active()) pinnedFrames++;
        long now = System.nanoTime();
        if (lastLogNs == 0) lastLogNs = now;
        if (now - lastLogNs >= 10_000_000_000L) {
            NHUpscale.LOG.info(
                String.format(
                    "DynresPin: Iris render-target resizes=%d in last %.1f s (total %d), pinned=%s pinnedFrames=%d targets=%dx%d rect=%dx%d dynres=%s",
                    resizes,
                    (now - lastLogNs) / 1e9,
                    resizesTotal,
                    active(),
                    pinnedFrames,
                    lastLogW,
                    lastLogH,
                    lastRectW,
                    lastRectH,
                    DynamicRes.enabled() ? String.format("%.2f", DynamicRes.scale()) : "off"));
            resizes = 0;
            pinnedFrames = 0;
            lastLogNs = now;
        }
    }

    /** Composite/deferred viewport: scale from the allocated target size to the current rectangle. */
    public static int[] viewport(int x, int y, int w, int h) {
        if (!active()) return null;
        Framebuffer fb = Minecraft.getMinecraft()
            .getFramebuffer();
        float sx = (float) fb.framebufferWidth / RenderScale.allocWidth();
        float sy = (float) fb.framebufferHeight / RenderScale.allocHeight();
        return new int[] { Math.round(x * sx), Math.round(y * sy), Math.max(1, Math.round(w * sx)),
            Math.max(1, Math.round(h * sy)) };
    }

    private static String loggedGate;

    /**
     * Packs pinning still draws wrong (QA2 PIN-EC-true; fx1-fx3: Eclipse pinned at scale 0.58 luma 175 vs 136 fixed,
     * mean |diff| 40, unchanged by the edge clamp and the mip fill). For them pinning is not applied: the render
     * targets
     * follow the scale as without it, and the log says why once per pack. Null = pinning applies.
     */
    public static String knownBrokenPack() {
        String pack;
        try {
            pack = net.coderbot.iris.Iris.getCurrentPackName();
        } catch (Throwable t) {
            return null;
        }
        if (pack == null || !pack.toLowerCase(java.util.Locale.ROOT)
            .contains("eclipse")) return null;
        if (!pack.equals(loggedGate)) {
            loggedGate = pack;
            NHUpscale.LOG.info(
                "DynresPin: not used with {} (known issue: washed-out image when pinned); its render targets follow the scale",
                pack);
        }
        return pack;
    }

    /**
     * Feature switch changed (between frames). Shaders compiled with the pinning rewrite read uniforms this module sets
     * on every program bind, so they must not outlive its hooks: when pinning is in use (off) or wanted (on), the
     * shader pack has to be re-read. True = the caller reloads it.
     */
    public static boolean featureSwitched(boolean on) {
        if (!on) {
            boolean had = compiledWithPin || rewrittenShaders > 0;
            compiledWithPin = false;
            rewrittenShaders = 0;
            rewrittenCalls = 0;
            locCache.clear();
            lastLogNs = 0;
            resizes = 0;
            pinnedFrames = 0;
            return had;
        }
        return FoldConfig.pinTargets && knownBrokenPack() == null;
    }

    /** Pipeline destroyed (reload, pack switch): the next pipeline decides again. */
    public static void onPipelineDestroy() {
        if (compiledWithPin || rewrittenShaders > 0) NHUpscale.LOG.info(
            "DynresPin: pipeline destroyed (had {} shaders / {} sampling calls rewritten)",
            rewrittenShaders,
            rewrittenCalls);
        compiledWithPin = false;
        rewrittenShaders = 0;
        rewrittenCalls = 0;
        locCache.clear();
    }

    /** Iris GlShader.createShader source: rewrite screen-target sampling when pinning is configured. */
    public static String rewrite(String name, String src) {
        if (!FoldConfig.pinTargets || src == null) return src;
        if (knownBrokenPack() != null) return src; // gated: targets follow the scale as without pinning
        compiledWithPin = true;
        String s = rewriteSource(src);
        if (s == src) return src;
        int calls = lastCalls;
        rewrittenShaders++;
        rewrittenCalls += calls;
        if (rewrittenShaders <= 3 || rewrittenShaders % 25 == 0) NHUpscale.LOG
            .info("DynresPin: rewrote {} sampling calls in {} (shaders so far {})", calls, name, rewrittenShaders);
        return s;
    }

    private static int lastCalls;

    /**
     * The rewrite itself (no state but lastCalls; checked offline): {@code texture(S, uv ...)} becomes
     * {@code texture(S, nhu_pinUV(S, uv) ...)} for every sampler name S not in {@link #NOT_SCREEN}, nested calls
     * inside the coordinate included. Returns src itself when nothing matched.
     */
    static String rewriteSource(String src) {
        lastCalls = 0;
        if (src.contains("uniform vec2 nhu_pinDelta;")) return src; // already rewritten (never twice)
        int[] calls = { 0 };
        String s = rewriteCalls(src, calls);
        if (calls[0] == 0) return src;
        lastCalls = calls[0];
        return insertHeader(s, header(src));
    }

    private static String rewriteCalls(String src, int[] calls) {
        Matcher m = CALL.matcher(src);
        StringBuilder out = null;
        int pos = 0, search = 0; // pos: copied up to here; search: next match from here
        while (search < src.length() && m.find(search)) {
            String sampler = m.group(2);
            int argStart = m.end();
            search = argStart;
            if (NOT_SCREEN.matcher(sampler)
                .matches()) continue;
            int argEnd = endOfArgument(src, argStart);
            if (argEnd < 0) continue;
            if (out == null) out = new StringBuilder(src.length() + 1024);
            out.append(src, pos, argStart)
                .append(" nhu_pinUV(")
                .append(sampler)
                .append(", ")
                .append(rewriteCalls(src.substring(argStart, argEnd), calls))
                .append(')');
            pos = search = argEnd;
            calls[0]++;
        }
        if (out == null) return src;
        out.append(src, pos, src.length());
        return out.toString();
    }

    /** Index of the ',' or ')' that ends the argument starting at from (top level), or -1. */
    private static int endOfArgument(String s, int from) {
        int depth = 0;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(' || c == '[') depth++;
            else if (c == ')' || c == ']') {
                if (depth == 0) return i;
                depth--;
            } else if (c == ',' && depth == 0) return i;
            else if (c == ';' || c == '{' || c == '}') return -1;
        }
        return -1;
    }

    /** After #version and the #extension lines at the top (GLSL needs both before any declaration). */
    private static String insertHeader(String s, String header) {
        int at = 0, i = 0;
        while (i < s.length()) {
            int eol = s.indexOf('\n', i);
            if (eol < 0) eol = s.length();
            String line = s.substring(i, eol)
                .trim();
            if (line.startsWith("#version") || line.startsWith("#extension")) at = Math.min(s.length(), eol + 1);
            else if (!line.isEmpty() && !line.startsWith("//") && !line.startsWith("#")) break;
            i = eol + 1;
        }
        return s.substring(0, at) + header + s.substring(at);
    }

    /** TAIL of Iris Program.use(): set the rectangle uniforms on the bound program (if it has them). */
    private static int fillFbo;
    public static long mipFills;

    /**
     * Before Iris generates the mips of a pinned screen target: copy the rectangle's right column and top row out to
     * the texture's edges (CLAMP_TO_EDGE content), so the coarse mips average the current image and not stale texels
     * from frames drawn at a larger rectangle. Same screen-target test as the shader side (allocated aspect, not
     * larger, not the current size). Restores the framebuffer and texture bindings.
     */
    public static void fillOutsideRect(int tex) {
        if (!active() || tex <= 0) return;
        Framebuffer fb = Minecraft.getMinecraft()
            .getFramebuffer();
        int aw = RenderScale.allocWidth(), ah = RenderScale.allocHeight();
        if (fb.framebufferWidth >= aw && fb.framebufferHeight >= ah) return;
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        int w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
        int h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        boolean screen = w > 16 && w <= aw && Math.abs((long) w * ah - (long) h * aw) <= aw + ah;
        if (!screen) return;
        int rw = Math.max(1, Math.round(w * (float) fb.framebufferWidth / aw));
        int rh = Math.max(1, Math.round(h * (float) fb.framebufferHeight / ah));
        if (rw >= w && rh >= h) return;
        int prevRead = GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevDraw = GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (fillFbo == 0) fillFbo = org.lwjgl.opengl.GL30.glGenFramebuffers();
        org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, fillFbo);
        org.lwjgl.opengl.GL30.glFramebufferTexture2D(
            org.lwjgl.opengl.GL30.GL_FRAMEBUFFER,
            org.lwjgl.opengl.GL30.GL_COLOR_ATTACHMENT0,
            GL11.GL_TEXTURE_2D,
            tex,
            0);
        GL11.glReadBuffer(org.lwjgl.opengl.GL30.GL_COLOR_ATTACHMENT0);
        GL11.glDrawBuffer(org.lwjgl.opengl.GL30.GL_COLOR_ATTACHMENT0);
        boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        if (scissor) GL11.glDisable(GL11.GL_SCISSOR_TEST);
        // right strip (rect rows only), then the top strip over the full width (fills the corner too)
        if (rw < w) org.lwjgl.opengl.GL30
            .glBlitFramebuffer(rw - 1, 0, rw, rh, rw, 0, w, rh, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
        if (rh < h) org.lwjgl.opengl.GL30
            .glBlitFramebuffer(0, rh - 1, w, rh, 0, rh, w, h, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
        if (scissor) GL11.glEnable(GL11.GL_SCISSOR_TEST);
        org.lwjgl.opengl.GL30.glFramebufferTexture2D(
            org.lwjgl.opengl.GL30.GL_FRAMEBUFFER,
            org.lwjgl.opengl.GL30.GL_COLOR_ATTACHMENT0,
            GL11.GL_TEXTURE_2D,
            0,
            0);
        org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_READ_FRAMEBUFFER, prevRead);
        org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
        if (mipFills++ == 0) NHUpscale.LOG.info(
            "DynresPin: mipmapped target {}x{}: outside of the {}x{} rectangle filled with its edge before mips",
            w,
            h,
            rw,
            rh);
    }

    public static void onProgramUse() {
        if (!compiledWithPin) return;
        int prog = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        if (prog == 0) return;
        int[] loc = locCache.get(prog);
        if (loc == null) {
            loc = new int[] { GL20.glGetUniformLocation(prog, "nhu_pinDelta"),
                GL20.glGetUniformLocation(prog, "nhu_pinAlloc") };
            locCache.put(prog, loc);
        }
        if (loc[0] < 0) return;
        float dx = 0, dy = 0, aw = 0, ah = 0;
        if (active()) {
            Framebuffer fb = Minecraft.getMinecraft()
                .getFramebuffer();
            aw = RenderScale.allocWidth();
            ah = RenderScale.allocHeight();
            dx = 1f - fb.framebufferWidth / aw;
            dy = 1f - fb.framebufferHeight / ah;
        }
        GL20.glUniform2f(loc[0], dx, dy);
        if (loc[1] >= 0) GL20.glUniform2f(loc[1], aw, ah);
    }
}
