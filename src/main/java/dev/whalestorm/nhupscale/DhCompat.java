package dev.whalestorm.nhupscale;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Distant Horizons (LOD terrain beyond the render distance) support. DH is optional, so everything
 * here is reflection; any failure turns DH support off for the session (DLSS keeps running, LODs are
 * then treated as sky again).
 *
 * <p>
 * Facts this relies on (DH 3.3.5 for 1.7.10 + Angelica 2.2.47, read from their bytecode):
 * <ul>
 * <li>DH draws LODs into its own depth texture ({@code DhApiRenderProxy.activeOpenGlDhDepthTextureId}),
 * not into Minecraft's. With a shader pack, Iris attaches that same texture to its DH framebuffer.</li>
 * <li>Without shaders DH rasterises with {@code dhProjectionMatrix} = Minecraft's projection (read from
 * ActiveRenderInfo, so it already carries our jitter) with only the near/far terms replaced.</li>
 * <li>With shaders Iris rasterises with a fresh {@code setPerspective(fov, aspect, near, far)} (no
 * jitter): {@code dhProjection} uniform from {@code DHCompat.getProjection()} (Complementary uses this
 * one) and the GLSM projection pushed in {@code IrisLodRenderProgram.fillUniformData}. The two mixins
 * in {@code MixinIrisDh_Jitter} add our jitter to both.</li>
 * <li>Nobody calls glClipControl, so window depth = 0.5 * ndc + 0.5 for every projection.</li>
 * <li>A pack that is in use but has no DH programs: Iris leaves {@code shouldOverride} false and cancels DH's
 * copy to the screen, so the LODs are in DH's depth texture but not on screen. Use them only when Iris overrides.</li>
 * <li>DH's own TAA (shaders off, {@code enableAntiAliasing}) adds a second vertex jitter DLSS is not told about,
 * plus its own history blend: it is overridden off through DH's config API while our jitter runs (not saved).</li>
 * <li>DH's RENDER_PARAMS are updated before DH's early returns (renderer off, level not ready), so matching
 * matrices do not prove DH drew: {@link #onDhPassSetup()} (GlDhMetaRenderer.runRenderPassSetup) does.</li>
 * </ul>
 */
public final class DhCompat {

    private static int state; // 0 = not looked yet, 1 = usable, -1 = absent or failed
    private static String why = "";

    // DH
    private static Field renderParams, delayedRenderProxy;
    private static Field fDhProj, fMcProj, fMcMv, fNear, fFar;
    private static Field m00, m02, m11, m12, m22, m23, m01, m10;
    private static Method depthTexId, depthDirection;
    private static Field resultSuccess, resultPayload, fRenderPass;
    private static Object aaEntry;
    private static Method aaSetApi, aaGet;
    private static boolean aaOverridden, aaWarned;
    // Iris / Angelica
    private static Method shadowsActive, irisApiGet, irisInUse;
    private static Method jomlGet, jomlSet;
    private static Class<?> jomlMatrix4f;
    private static Method renderingStateProj;
    private static Object renderingState;
    private static Field shadowProjection;

    /** Filled by {@link #sample()} for the motion pass. */
    public static int depthTex;
    public static boolean reverseZ, shaderPath;
    public static float near, far;
    /** Near plane of the matrix the LODs were actually rasterised with (DH clamps it to at most 7.5 itself). */
    public static float projNear;
    /** DH started an opaque (non-shadow) LOD pass this frame. */
    private static boolean dhDrewThisFrame;
    public static long notDrawnFrames, notOverriddenFrames;
    private static int installedState; // 0 unknown, 1 yes, -1 no
    /** DH's projection as it was rasterised this frame (jitter included), column-major. */
    public static final float[] jitteredDhProjection = new float[16];

    /** Diagnostics / self-test. */
    public static long sampledFrames, freshFrames, staleFrames;
    public static int irisLodJitters, irisUniformJitters; // this frame
    public static int irisLodJittersLast, irisUniformJittersLast;
    public static boolean dhMatrixHadOurJitter;
    public static String info = "";

    private static final float[] tmp = new float[16];

    private DhCompat() {}

    /** Self-test only (property dhOff): parts switched off to find which one breaks something. */
    private static java.util.Set<String> testOff = java.util.Collections.emptySet();

    public static void setTestOff(String csv) {
        java.util.Set<String> s = new java.util.HashSet<>();
        for (String part : csv.split(",")) if (!part.trim()
            .isEmpty())
            s.add(
                part.trim()
                    .toLowerCase(java.util.Locale.ROOT));
        testOff = s;
        if (!s.isEmpty()) NHUpscale.LOG.info("NH Upscale: Distant Horizons parts off for this test: {}", s);
    }

    public static boolean off(String part) {
        return testOff.contains(part) || testOff.contains("all");
    }

    /** Distant Horizons is installed and its classes could be read. */
    public static boolean available() {
        if (state == 0) init();
        return state > 0;
    }

    public static String whyNot() {
        return why;
    }

    /** DH is installed (stays true if DH support later turns itself off): keeps the DLSS depth encoding fixed. */
    public static boolean installed() {
        if (off("all")) return false;
        if (installedState == 0) installedState = cpw.mods.fml.common.Loader.isModLoaded("distanthorizons") ? 1 : -1;
        return installedState > 0;
    }

    /** Start of a frame (RenderScale.beginWorldRender). */
    public static void beginFrame() {
        dhDrewThisFrame = false;
        updateOwnTaaOverride();
        lodTargetDepthThisFrame = 0;
        lodTargetCallsThisFrame = 0;
        snapshotThisFrame = false;
        dhPassesLast = dhPasses;
        dhPasses = 0;
        irisLodJittersLast = irisLodJitters;
        irisUniformJittersLast = irisUniformJitters;
        irisLodJitters = 0;
        irisUniformJitters = 0;
    }

    /**
     * DH matrix fix, first LOD-program fill of a new frame: this frame's matrix becomes the previous one. Keyed on
     * Iris's
     * frame counter, so the fix keeps working while the upscaler feature (whose beginFrame did this before) is off.
     */
    private static int dhFixFrame = Integer.MIN_VALUE;

    private static void dhFixFrameCheck() {
        int f = net.coderbot.iris.uniforms.SystemTimeUniforms.COUNTER.getAsInt();
        if (f == dhFixFrame) return;
        dhFixFrame = f;
        dhPrevValid = dhCurValid;
        if (dhCurValid) System.arraycopy(dhCur, 0, dhPrev, 0, 16);
        dhCurValid = false;
        dhMatrixUploadsLast = dhMatrixUploads;
        dhMatrixUploads = 0;
    }

    private static void init() {
        state = -1;
        if (off("all")) {
            why = "Distant Horizons support off for a test";
            return;
        }
        try {
            if (!cpw.mods.fml.common.Loader.isModLoaded("distanthorizons")) {
                why = "Distant Horizons not installed";
                return;
            }
            Class<?> clientApi = Class.forName("com.seibel.distanthorizons.core.api.internal.ClientApi");
            renderParams = clientApi.getDeclaredField("RENDER_PARAMS");
            renderParams.setAccessible(true);
            Class<?> param = Class
                .forName("com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam");
            fDhProj = param.getField("dhProjectionMatrix");
            fMcProj = param.getField("mcProjectionMatrix");
            fMcMv = param.getField("mcModelViewMatrix");
            fNear = param.getField("nearClipPlane");
            fFar = param.getField("farClipPlane");
            Class<?> mat = Class.forName("com.seibel.distanthorizons.api.objects.math.DhApiMat4f");
            m00 = mat.getField("m00");
            m01 = mat.getField("m01");
            m02 = mat.getField("m02");
            m10 = mat.getField("m10");
            m11 = mat.getField("m11");
            m12 = mat.getField("m12");
            m22 = mat.getField("m22");
            m23 = mat.getField("m23");
            delayedRenderProxy = Class.forName("com.seibel.distanthorizons.api.DhApi$Delayed")
                .getField("renderProxy");
            Class<?> proxy = Class.forName("com.seibel.distanthorizons.api.interfaces.render.IDhApiRenderProxy");
            depthTexId = proxy.getMethod("getDhDepthTextureGlId");
            depthDirection = proxy.getMethod("getDepthDirection");
            Class<?> result = Class.forName("com.seibel.distanthorizons.api.objects.DhApiResult");
            resultSuccess = result.getField("success");
            resultPayload = result.getField("payload");
            fRenderPass = param.getField("renderPass");
            try {
                aaEntry = Class.forName("com.seibel.distanthorizons.core.config.Config$Client$Advanced$Graphics")
                    .getField("enableAntiAliasing")
                    .get(null);
                aaSetApi = aaEntry.getClass()
                    .getMethod("setApiValue", Object.class, String.class);
                aaGet = aaEntry.getClass()
                    .getMethod("get");
            } catch (Throwable t) {
                aaEntry = null;
                NHUpscale.LOG.warn("NH Upscale: Distant Horizons anti-aliasing setting not found ({})", t.toString());
            }
            try {
                shadowsActive = Class.forName("net.coderbot.iris.shadows.ShadowRenderingState")
                    .getMethod("areShadowsCurrentlyBeingRendered");
                irisApiGet = Class.forName("net.irisshaders.iris.api.v0.IrisApi")
                    .getMethod("getInstance");
                irisInUse = Class.forName("net.irisshaders.iris.api.v0.IrisApi")
                    .getMethod("isShaderPackInUse");
                jomlMatrix4f = Class.forName("org.joml.Matrix4f");
                jomlGet = jomlMatrix4f.getMethod("get", float[].class);
                jomlSet = jomlMatrix4f.getMethod("set", float[].class);
                Class<?> rs = Class.forName("com.gtnewhorizons.angelica.rendering.RenderingState");
                renderingState = rs.getField("INSTANCE")
                    .get(null);
                renderingStateProj = rs.getMethod("getProjectionMatrix");
                try {
                    shadowProjection = Class.forName("net.coderbot.iris.pipeline.ShadowRenderer")
                        .getField("PROJECTION");
                } catch (Throwable ignored) {}
            } catch (Throwable t) {
                NHUpscale.LOG.warn(
                    "NH Upscale: Distant Horizons: Iris parts not found ({}) - LOD jitter with shaders off",
                    t.toString());
                jomlMatrix4f = null;
            }
            state = 1;
            NHUpscale.LOG.info("NH Upscale: Distant Horizons found - LOD depth goes into motion vectors and DLSS");
        } catch (Throwable t) {
            why = "Distant Horizons found but its classes changed: " + t;
            NHUpscale.LOG.warn("NH Upscale: {} - LODs are treated as sky", why);
        }
    }

    private static boolean shaderPackInUse() {
        try {
            return irisApiGet != null && (Boolean) irisInUse.invoke(irisApiGet.invoke(null));
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean shadowsBeingRendered() {
        try {
            return shadowsActive != null && (Boolean) shadowsActive.invoke(null);
        } catch (Throwable t) {
            return false;
        }
    }

    private static float f(Field fld, Object o) throws IllegalAccessException {
        return fld.getFloat(o);
    }

    /**
     * Motion pass (render thread): did DH draw LODs this frame, and with which projection? True = use
     * {@link #depthTex} with {@link #jitteredDhProjection}. False = no LODs this frame (treat as sky).
     */
    public static boolean sample() {
        if (!available() || off("sample")) return false;
        try {
            Object proxy = delayedRenderProxy.get(null);
            if (proxy == null) return false;
            Object res = depthTexId.invoke(proxy);
            if (res == null || !resultSuccess.getBoolean(res)) return false;
            Object payload = resultPayload.get(res);
            int tex = payload instanceof Integer ? (Integer) payload : -1;
            if (tex <= 0) return false;
            Object p = renderParams.get(null);
            if (p == null) return false;
            Object mcProj = fMcProj.get(p), mcMv = fMcMv.get(p), dhProj = fDhProj.get(p);
            sampledFrames++;
            // Fresh = DH's copy of Minecraft's matrices is THIS frame's (jitter changes every frame; the
            // model-view changes whenever the camera turns or bobs). Stale LOD depth must not be used.
            float[] jp = FrameState.jitteredProjection, mv = FrameState.modelView;
            boolean fresh = close(f(m00, mcProj), jp[0]) && close(f(m11, mcProj), jp[5])
                && close(f(m02, mcProj), jp[8])
                && close(f(m12, mcProj), jp[9])
                && close(f(m00, mcMv), mv[0])
                && close(f(m01, mcMv), mv[4])
                && close(f(m10, mcMv), mv[1])
                && close(f(m02, mcMv), mv[8]);
            if (!fresh) {
                staleFrames++;
                return false;
            }
            if (!dhDrewThisFrame) {
                notDrawnFrames++;
                return false;
            }
            freshFrames++;
            dhMatrixHadOurJitter = !FrameState.jitter || (close(f(m02, dhProj), jp[8]) && close(f(m12, dhProj), jp[9]));
            shaderPath = shaderPackInUse();
            if (shaderPath && !irisOverridesDh()) {
                // pack without DH programs: the LODs are in DH's texture but Iris kept them off the screen
                notOverriddenFrames++;
                return false;
            }
            near = f(fNear, p);
            far = f(fFar, p);
            System.arraycopy(jp, 0, jitteredDhProjection, 0, 16);
            if (shaderPath) {
                // Iris: setPerspective(fov, aspect, param.near, param.far), plus our jitter (mixin).
                jitteredDhProjection[10] = (far + near) / (near - far);
                jitteredDhProjection[14] = 2f * far * near / (near - far);
                reverseZ = false;
                projNear = near;
            } else {
                // DH's own renderer: its matrix's z row (row-major m22, m23 -> column-major 10, 14).
                jitteredDhProjection[10] = f(m22, dhProj);
                jitteredDhProjection[14] = f(m23, dhProj);
                Object dir = depthDirection.invoke(proxy);
                reverseZ = dir != null && dir.toString()
                    .contains("REVERSE");
                // near plane of this z row: forward n = P14/(P10-1); reverse (f = P14/P10) n = P14/(1+P10)
                float p10 = jitteredDhProjection[10], p14 = jitteredDhProjection[14];
                float n = reverseZ ? (Math.abs(1f + p10) > 1e-9f ? p14 / (1f + p10) : near)
                    : (Math.abs(p10 - 1f) > 1e-9f ? p14 / (p10 - 1f) : near);
                projNear = n > 0f && n < near * 4f ? n : Math.min(near, 7.5f);
            }
            if (shaderPath) {
                // the LOD depth is gone by now with a shader pack: use the copy taken right after DH drew
                if (!snapshotThisFrame) return false;
                tex = snapshotTex;
            }
            depthTex = tex;
            String now = "tex=" + tex + " shaders=" + shaderPath + " reverseZ=" + reverseZ; // near moves every frame
            if (!now.equals(info)) {
                info = now;
                NHUpscale.LOG.info("NH Upscale: Distant Horizons LODs: {} near={} far={}", info, near, far);
            }
            return true;
        } catch (Throwable t) {
            disable("reading its render state failed", t);
            return false;
        }
    }

    private static boolean close(float a, float b) {
        return Math.abs(a - b) <= 1e-5f * Math.max(1f, Math.abs(b));
    }

    private static void disable(String what, Throwable t) {
        if (state < 0) return;
        state = -1;
        why = "Distant Horizons support off: " + what + " (" + ChatWarn.brief(t) + ")";
        NHUpscale.LOG.error("NH Upscale: {}", why, t);
        ChatWarn.warn("dh", why + ". DLSS keeps running; far LOD terrain may smear when you move.");
    }

    /** Mixin: GlDhMetaRenderer.runRenderPassSetup - DH is about to clear and draw a LOD pass. */
    public static void onDhPassSetup() {
        if (state <= 0 || shadowsBeingRendered()) return;
        try {
            Object p = renderParams.get(null);
            Object pass = p == null ? null : fRenderPass.get(p);
            // the deferred TRANSPARENT pass alone does not prove the opaque LODs were drawn
            if (pass == null || !"TRANSPARENT".equals(pass.toString())) {
                dhDrewThisFrame = true;
                beginDrawStats(String.valueOf(pass));
            }
        } catch (Throwable t) {
            dhDrewThisFrame = true;
        }
    }

    // ------------------------------------------------------------------ self-test: what happens inside DH's draw

    private static final int[] STAT_TARGETS = { 0x82EE, 0x82EF, 0x82F6, 0x82F7, 0x82F4, 0x8914 };
    private static final String[] STAT_NAMES = { "vertices", "prims", "clipIn", "clipOut", "fragShaderRuns",
        "samplesPassed" };
    private static int[] statQueries;
    private static boolean statsActive;
    private static int lodProgram;
    private static String statsPass = "";
    /** Last measured DH opaque pass (GPU pipeline statistics + the LOD program's uniforms). */
    public static String drawStats = "";

    /** Probe pending: count vertices / clipping / fragments / passing samples of DH's opaque LOD pass. */
    private static void beginDrawStats(String pass) {
        if (!MotionVectors.probeRequested || statsActive) return;
        try {
            if (statQueries == null) {
                statQueries = new int[STAT_TARGETS.length];
                for (int i = 0; i < statQueries.length; i++) statQueries[i] = org.lwjgl.opengl.GL15.glGenQueries();
            }
            lodProgram = 0;
            statsPass = pass;
            for (int i = 0; i < statQueries.length; i++)
                org.lwjgl.opengl.GL15.glBeginQuery(STAT_TARGETS[i], statQueries[i]);
            statsActive = true;
        } catch (Throwable t) {
            drawStats = "stats failed to start: " + t;
        }
    }

    private static void endDrawStats() {
        if (!statsActive) return;
        statsActive = false;
        try {
            StringBuilder sb = new StringBuilder("drawStats[pass=").append(statsPass)
                .append(" shaders=")
                .append(shaderPackInUse());
            for (int i = 0; i < statQueries.length; i++) org.lwjgl.opengl.GL15.glEndQuery(STAT_TARGETS[i]);
            for (int i = 0; i < statQueries.length; i++) sb.append(' ')
                .append(STAT_NAMES[i])
                .append('=')
                .append(org.lwjgl.opengl.GL15.glGetQueryObjecti(statQueries[i], org.lwjgl.opengl.GL15.GL_QUERY_RESULT));
            sb.append(" lodProgram=")
                .append(lodProgram);
            if (lodProgram > 0) sb.append(uniformDump(lodProgram));
            sb.append(" | irisBookkeeping ")
                .append(irisBookkeeping());
            drawStats = sb.append(']')
                .toString();
        } catch (Throwable t) {
            drawStats = "stats failed: " + t;
        }
    }

    /**
     * Self-test: Iris's own upload bookkeeping for the LOD program (CustomUniforms per-pass list): is dhProjection
     * on it, at which location, with which cached value and value generation, last pushed generation.
     */
    private static String irisBookkeeping() {
        StringBuilder sb = new StringBuilder();
        try {
            Object internal = irisDhInternal();
            if (internal == null) return "no DHCompatInternal";
            Object prog = internal.getClass()
                .getMethod("getSolidShader")
                .invoke(internal);
            if (prog == null) return "no solid shader";
            Field fid = findField(prog.getClass(), "id");
            Field fcu = findField(prog.getClass(), "customUniforms");
            int id = fid.getInt(prog);
            Object cu = fcu.get(prog);
            sb.append("solidProgramId=")
                .append(id);
            Field fmap = findField(cu.getClass(), "locationMap");
            java.util.Map<?, ?> map = (java.util.Map<?, ?>) fmap.get(cu);
            Object pass = map.get(prog);
            sb.append(" passEntries=")
                .append(map.size())
                .append(" thisPassMapped=")
                .append(pass != null);
            Field fgen = findField(cu.getClass(), "generation");
            sb.append(" generation=")
                .append(fgen.get(cu));
            Field flast = findField(cu.getClass(), "lastPushedGen");
            Object lastMap = flast.get(cu);
            sb.append(" lastPushedGenForPass=")
                .append(
                    lastMap.getClass()
                        .getMethod("getLong", Object.class)
                        .invoke(lastMap, prog));
            if (pass == null) return sb.toString();
            Object[] uniforms = (Object[]) findField(pass.getClass(), "uniforms").get(pass);
            int[] locs = (int[]) findField(pass.getClass(), "locations").get(pass);
            int[] pushed = (int[]) findField(pass.getClass(), "lastPushedValueGen").get(pass);
            sb.append(" passUniforms=")
                .append(uniforms.length);
            java.util.List<String> names = new java.util.ArrayList<>();
            for (int i = 0; i < uniforms.length; i++) {
                Object u = uniforms[i];
                String name = (String) u.getClass()
                    .getMethod("getName")
                    .invoke(u);
                names.add(name);
                if (!name.equals("dhProjection") && !name.equals("gbufferModelView") && !name.equals("far")) continue;
                int gen = (Integer) u.getClass()
                    .getMethod("valueGen")
                    .invoke(u);
                sb.append(" {")
                    .append(name)
                    .append(" loc=")
                    .append(locs[i])
                    .append(" realLoc=")
                    .append(org.lwjgl.opengl.GL20.glGetUniformLocation(id, name))
                    .append(" valueGen=")
                    .append(gen)
                    .append(" lastPushedValueGen=")
                    .append(pushed[i]);
                try {
                    Field fc = findField(u.getClass(), "cached");
                    sb.append(" cached=")
                        .append(
                            String.valueOf(fc.get(u))
                                .replaceAll("\\s+", " "));
                } catch (Throwable t) {
                    sb.append(" cached=?");
                }
                sb.append('}');
            }
            sb.append(" hasDhProjection=")
                .append(names.contains("dhProjection"))
                .append(" hasGbufferModelView=")
                .append(names.contains("gbufferModelView"));
            java.util.List<String> dhNames = new java.util.ArrayList<>();
            for (String n : names) if (n.startsWith("dh")) dhNames.add(n);
            sb.append(" dhNamesOnPass=")
                .append(dhNames);
            // is dhProjection an input of Iris's shared uniform set, and in the order assignTo walks?
            Object inputHolder = findField(cu.getClass(), "inputHolder").get(cu);
            java.util.Collection<?> all = (java.util.Collection<?>) inputHolder.getClass()
                .getMethod("getAll")
                .invoke(inputHolder);
            java.util.List<String> inputDh = new java.util.ArrayList<>();
            for (Object u : all) {
                String n = (String) u.getClass()
                    .getMethod("getName")
                    .invoke(u);
                if (n.startsWith("dh")) inputDh.add(n);
            }
            sb.append(" inputs=")
                .append(all.size())
                .append(" inputDhNames=")
                .append(inputDh);
            java.util.List<?> order = (java.util.List<?>) findField(cu.getClass(), "uniformOrder").get(cu);
            java.util.List<String> orderDh = new java.util.ArrayList<>();
            for (Object u : order) {
                String n = (String) u.getClass()
                    .getMethod("getName")
                    .invoke(u);
                if (n.startsWith("dh")) orderDh.add(n);
            }
            sb.append(" order=")
                .append(order.size())
                .append(" orderDhNames=")
                .append(orderDh);
            // Iris's own location() on a fresh builder for this program, now
            Class<?> ut = Class.forName("com.gtnewhorizons.angelica.glsm.shader.UniformType");
            Object mat4 = ut.getField("MAT4")
                .get(null);
            Object builder = Class.forName("net.coderbot.iris.gl.program.ProgramUniforms")
                .getMethod("builder", String.class, int.class)
                .invoke(null, "nhupscale-probe", id);
            for (String n : new String[] { "dhProjection", "dhProjectionInverse", "gbufferModelView" }) {
                Object r = builder.getClass()
                    .getMethod("location", String.class, ut)
                    .invoke(builder, n, mat4);
                sb.append(" freshLocation(")
                    .append(n)
                    .append(")=")
                    .append(r);
            }
            // what the supplier gives right now
            Object m = Class.forName("net.coderbot.iris.compat.dh.DHCompat")
                .getMethod("getProjection")
                .invoke(null);
            sb.append(" getProjectionNow=")
                .append(
                    String.valueOf(m)
                        .replaceAll("\\s+", " "));
        } catch (Throwable t) {
            sb.append(" bookkeeping failed: ")
                .append(t);
        }
        return sb.toString();
    }

    private static Field findField(Class<?> c, String name) throws NoSuchFieldException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {}
        }
        throw new NoSuchFieldException(c.getName() + "." + name);
    }

    private static String uniformDump(int program) {
        StringBuilder sb = new StringBuilder();
        java.nio.FloatBuffer fb = org.lwjgl.BufferUtils.createFloatBuffer(16);
        String[][] names = { { "far", "1" }, { "near", "1" }, { "dhFarPlane", "1" }, { "dhNearPlane", "1" },
            { "dhRenderDistance", "1" }, { "viewWidth", "1" }, { "viewHeight", "1" }, { "cameraPosition", "3" },
            { "modelOffset", "3" }, { "worldYOffset", "1" }, { "dhProjection", "16" }, { "gbufferModelView", "16" },
            { "gbufferProjection", "16" } };
        for (String[] n : names) {
            int loc = org.lwjgl.opengl.GL20.glGetUniformLocation(program, n[0]);
            sb.append(' ')
                .append(n[0])
                .append('=');
            if (loc < 0) {
                sb.append("absent");
                continue;
            }
            fb.clear();
            org.lwjgl.opengl.GL20.glGetUniform(program, loc, fb);
            int count = Integer.parseInt(n[1]);
            sb.append('(');
            for (int i = 0; i < count; i++) sb.append(i == 0 ? "" : ",")
                .append(String.format(java.util.Locale.ROOT, "%.4g", fb.get(i)));
            sb.append(')');
        }
        return sb.toString();
    }

    /**
     * DH's own TAA (shaders off only) jitters LOD vertices by up to ~0.44 px on top of ours and blends history:
     * keep it off through DH's config API while our jitter runs, give the user's own value back afterwards.
     */
    private static void updateOwnTaaOverride() {
        if (state <= 0 || aaEntry == null || off("taa")) return;
        boolean want = FrameState.jitter && !shaderPackInUse();
        if (want == aaOverridden) return;
        try {
            if (want && !Boolean.TRUE.equals(aaGet.invoke(aaEntry))) return; // already off: nothing to do
            aaSetApi.invoke(aaEntry, want ? Boolean.FALSE : null, "NH Upscale");
            aaOverridden = want;
            NHUpscale.LOG.info(
                "NH Upscale: Distant Horizons anti-aliasing {}",
                want ? "turned off while DLSS jitter runs (not saved)" : "back to your own setting");
        } catch (Throwable t) {
            aaEntry = null;
            if (!aaWarned) {
                aaWarned = true;
                ChatWarn.warn(
                    "dh-aa",
                    "Distant Horizons anti-aliasing is on: turn it off in DH's graphics settings for clean far terrain with DLSS.");
            }
        }
    }

    /** Upscaler feature off: give Distant Horizons its own anti-aliasing setting back if we had overridden it. */
    public static void featureOff() {
        dhDrewThisFrame = false;
        if (!aaOverridden || aaEntry == null) return;
        try {
            aaSetApi.invoke(aaEntry, null, "NH Upscale");
            aaOverridden = false;
            NHUpscale.LOG.info("NH Upscale: Distant Horizons anti-aliasing back to your own setting (upscaler off)");
        } catch (Throwable t) {
            NHUpscale.LOG.warn("NH Upscale: could not give Distant Horizons its anti-aliasing setting back: {}", t);
        }
    }

    /** Self-test: DH's anti-aliasing setting as DH reads it now (null if unknown). */
    public static Boolean ownTaaEnabled() {
        try {
            return aaEntry == null ? null : (Boolean) aaGet.invoke(aaEntry);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Field internalShouldOverride;

    /** Iris draws the LODs with the pack's DH programs (DHCompatInternal.shouldOverride). False if unknown. */
    public static boolean irisOverridesDh() {
        try {
            Object internal = irisDhInternal();
            if (internal == null) return false;
            if (internalShouldOverride == null) internalShouldOverride = internal.getClass()
                .getField("shouldOverride");
            return internalShouldOverride.getBoolean(internal);
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ LOD depth snapshot (shader packs)

    private static int snapshotTex, snapshotW, snapshotH, snapshotFmt;
    private static boolean snapshotThisFrame;
    public static int dhPasses, dhPassesLast;
    public static long snapshots;
    /** Self-test: LOD depth texels right after DH drew (filled while a probe is pending). */
    public static String afterPassInfo = "", afterLodsInfo = "", afterDeferredInfo = "";

    private static int proxyDepthTexture() throws Exception {
        Object proxy = delayedRenderProxy.get(null);
        if (proxy == null) return -1;
        Object res = depthTexId.invoke(proxy);
        if (res == null || !resultSuccess.getBoolean(res)) return -1;
        Object payload = resultPayload.get(res);
        return payload instanceof Integer ? (Integer) payload : -1;
    }

    /**
     * Mixin: DH has just drawn its LODs. With a shader pack the LOD depth does not survive until our motion
     * pass (measured: DH's texture and Iris's copy are both empty by then, and even right after the deferred
     * pass), so copy it after the opaque pass. No-op unless the motion pass will run this frame.
     */
    public static void afterDhPass(boolean deferred) {
        if (!deferred) endDrawStats();
        if (!available() || off("snapshot") || shadowsBeingRendered()) return;
        dhPasses++;
        boolean needed = dev.whalestorm.nhupscale.bridge.Dlss.active() || UpscaleConfig.debugMotion
            || MotionVectors.probeRequested;
        if (!needed || !FrameState.capturedThisFrame() || !shaderPackInUse()) return;
        // nothing drawn this frame (DH skipped it), or a pack without DH programs: no copy, nothing stale
        if (!dhDrewThisFrame || !irisOverridesDh()) return;
        try {
            // With a shader pack: the depth texture attached when Iris drew the opaque LODs (measured: DH's own
            // "active depth texture" stays empty then); without one, DH's own texture.
            int src = lodTargetDepthThisFrame > 0 ? lodTargetDepthThisFrame : proxyDepthTexture();
            if (src <= 0) return;
            int prev = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_TEXTURE_BINDING_2D);
            org.lwjgl.opengl.GL11.glBindTexture(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, src);
            int w = org.lwjgl.opengl.GL11.glGetTexLevelParameteri(
                org.lwjgl.opengl.GL11.GL_TEXTURE_2D,
                0,
                org.lwjgl.opengl.GL11.GL_TEXTURE_WIDTH);
            int h = org.lwjgl.opengl.GL11.glGetTexLevelParameteri(
                org.lwjgl.opengl.GL11.GL_TEXTURE_2D,
                0,
                org.lwjgl.opengl.GL11.GL_TEXTURE_HEIGHT);
            int fmt = org.lwjgl.opengl.GL11.glGetTexLevelParameteri(
                org.lwjgl.opengl.GL11.GL_TEXTURE_2D,
                0,
                org.lwjgl.opengl.GL11.GL_TEXTURE_INTERNAL_FORMAT);
            if (w <= 0 || h <= 0) {
                org.lwjgl.opengl.GL11.glBindTexture(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, prev);
                return;
            }
            if (snapshotTex == 0 || w != snapshotW || h != snapshotH || fmt != snapshotFmt) {
                // new texture first, then delete the old one (GLSM id-alias lesson)
                int t = org.lwjgl.opengl.GL11.glGenTextures();
                org.lwjgl.opengl.GL11.glBindTexture(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, t);
                org.lwjgl.opengl.GL11.glTexParameteri(
                    org.lwjgl.opengl.GL11.GL_TEXTURE_2D,
                    org.lwjgl.opengl.GL11.GL_TEXTURE_MIN_FILTER,
                    org.lwjgl.opengl.GL11.GL_NEAREST);
                org.lwjgl.opengl.GL11.glTexParameteri(
                    org.lwjgl.opengl.GL11.GL_TEXTURE_2D,
                    org.lwjgl.opengl.GL11.GL_TEXTURE_MAG_FILTER,
                    org.lwjgl.opengl.GL11.GL_NEAREST);
                org.lwjgl.opengl.GL11.glTexParameteri(
                    org.lwjgl.opengl.GL11.GL_TEXTURE_2D,
                    org.lwjgl.opengl.GL14.GL_TEXTURE_COMPARE_MODE,
                    org.lwjgl.opengl.GL11.GL_NONE);
                org.lwjgl.opengl.GL11.glTexImage2D(
                    org.lwjgl.opengl.GL11.GL_TEXTURE_2D,
                    0,
                    fmt,
                    w,
                    h,
                    0,
                    org.lwjgl.opengl.GL11.GL_DEPTH_COMPONENT,
                    org.lwjgl.opengl.GL11.GL_FLOAT,
                    (java.nio.ByteBuffer) null);
                if (snapshotTex != 0) org.lwjgl.opengl.GL11.glDeleteTextures(snapshotTex);
                snapshotTex = t;
                snapshotW = w;
                snapshotH = h;
                snapshotFmt = fmt;
                NHUpscale.LOG.info(
                    "NH Upscale: Distant Horizons LOD depth snapshot {}x{} format 0x{}",
                    w,
                    h,
                    Integer.toHexString(fmt));
            }
            org.lwjgl.opengl.GL11.glBindTexture(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, prev);
            if (MotionVectors.probeRequested) {
                // texInfo binds on unit 0: put the active unit and its texture back afterwards
                int active = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL13.GL_ACTIVE_TEXTURE);
                org.lwjgl.opengl.GL13.glActiveTexture(org.lwjgl.opengl.GL13.GL_TEXTURE0);
                int unit0 = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_TEXTURE_BINDING_2D);
                if (deferred) afterDeferredInfo = "afterDeferred " + MotionVectors.texInfo(src);
                else afterLodsInfo = "afterLods " + MotionVectors.texInfo(src);
                afterPassInfo = afterLodsInfo + " | " + afterDeferredInfo;
                org.lwjgl.opengl.GL11.glBindTexture(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, unit0);
                org.lwjgl.opengl.GL13.glActiveTexture(active);
            }
            // Measured with Complementary: the deferred (translucent) pass starts by clearing DH's depth, so after
            // it the texture holds no opaque LODs. Keep the copy from the opaque pass.
            if (deferred) return;
            org.lwjgl.opengl.GL43.glCopyImageSubData(
                src,
                org.lwjgl.opengl.GL11.GL_TEXTURE_2D,
                0,
                0,
                0,
                0,
                snapshotTex,
                org.lwjgl.opengl.GL11.GL_TEXTURE_2D,
                0,
                0,
                0,
                0,
                w,
                h,
                1);
            snapshotThisFrame = true;
            snapshots++;
        } catch (Throwable t) {
            disable("copying its LOD depth failed", t);
        }
    }

    /** Depth texture of the framebuffer bound when Iris drew the first (opaque) LOD pass this frame. */
    private static int lodTargetDepthThisFrame, lodTargetCallsThisFrame;
    public static String lodTargetInfo = "";

    /** Called right before Iris draws a LOD pass: which framebuffer / depth texture receives it. */
    private static void recordLodTarget() {
        try {
            lodTargetCallsThisFrame++;
            int fbo = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_BINDING);
            int type = fbo == 0 ? 0
                : org.lwjgl.opengl.GL30.glGetFramebufferAttachmentParameteri(
                    org.lwjgl.opengl.GL30.GL_FRAMEBUFFER,
                    org.lwjgl.opengl.GL30.GL_DEPTH_ATTACHMENT,
                    org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
            int name = type == org.lwjgl.opengl.GL11.GL_TEXTURE
                ? org.lwjgl.opengl.GL30.glGetFramebufferAttachmentParameteri(
                    org.lwjgl.opengl.GL30.GL_FRAMEBUFFER,
                    org.lwjgl.opengl.GL30.GL_DEPTH_ATTACHMENT,
                    org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME)
                : 0;
            if (lodTargetCallsThisFrame == 1 && name > 0) lodTargetDepthThisFrame = name;
            if (statsActive && lodProgram == 0)
                lodProgram = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL20.GL_CURRENT_PROGRAM);
            if (MotionVectors.probeRequested) {
                boolean mask = org.lwjgl.opengl.GL11.glGetBoolean(org.lwjgl.opengl.GL11.GL_DEPTH_WRITEMASK);
                boolean test = org.lwjgl.opengl.GL11.glIsEnabled(org.lwjgl.opengl.GL11.GL_DEPTH_TEST);
                lodTargetInfo += " [call" + lodTargetCallsThisFrame
                    + " fbo="
                    + fbo
                    + " depthAttach="
                    + (type == org.lwjgl.opengl.GL11.GL_TEXTURE ? "tex#" + name : "type0x" + Integer.toHexString(type))
                    + " depthMask="
                    + mask
                    + " depthTest="
                    + test
                    + "]";
                if (lodTargetInfo.length() > 600) lodTargetInfo = lodTargetInfo.substring(lodTargetInfo.length() - 600);
            }
        } catch (Throwable ignored) {}
    }

    private static Field pipelineDhCompat;

    /**
     * Iris's own DH depth textures with a shader pack: {storedDepthTex (what it attached to its DH
     * framebuffer), depthTexNoTranslucent (its copy of the opaque LOD depth, = dhDepthTex1)}; 0 when absent.
     */
    public static int[] irisDhDepthTextures() {
        int[] out = new int[2];
        try {
            Object internal = irisDhInternal();
            if (internal == null) return out;
            out[0] = (Integer) internal.getClass()
                .getMethod("getStoredDepthTex")
                .invoke(internal);
            out[1] = (Integer) internal.getClass()
                .getMethod("getDepthTexNoTranslucent")
                .invoke(internal);
        } catch (Throwable ignored) {}
        return out;
    }

    private static Method irisPipelineManager;

    /** Iris's DHCompatInternal of the current pipeline, or null (no pack, no DH compat, or not found). */
    private static Object irisDhInternal() throws Exception {
        if (irisPipelineManager == null) irisPipelineManager = Class.forName("net.coderbot.iris.Iris")
            .getMethod("getPipelineManager");
        Object pm = irisPipelineManager.invoke(null);
        if (pm == null) return null;
        Object pipe = pm.getClass()
            .getMethod("getPipelineNullable")
            .invoke(pm);
        if (pipe == null) return null;
        if (pipelineDhCompat == null) {
            Class<?> dhc = Class.forName("net.coderbot.iris.compat.dh.DHCompat");
            for (Class<?> c = pipe.getClass(); c != null && pipelineDhCompat == null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (f.getType() == dhc) {
                        f.setAccessible(true);
                        pipelineDhCompat = f;
                        break;
                    }
                }
            }
            if (pipelineDhCompat == null) return null;
        }
        if (!pipelineDhCompat.getDeclaringClass()
            .isInstance(pipe)) return null;
        Object compat = pipelineDhCompat.get(pipe);
        if (compat == null) return null;
        return compat.getClass()
            .getMethod("getInstance")
            .invoke(compat);
    }

    // ------------------------------------------------------------------ jitter for Iris's LOD projections

    /** True if this JOML matrix should get the frame's jitter (world LOD pass, not the shadow pass). */
    private static boolean shouldJitter(Object matrix) {
        if (state <= 0 || jomlMatrix4f == null || matrix == null || !FrameState.jitterActive()) return false;
        if (!jomlMatrix4f.isInstance(matrix) || shadowsBeingRendered()) return false;
        try {
            if (shadowProjection != null && matrix == shadowProjection.get(null)) return false;
            // DHCompat.getProjection() hands back Angelica's main projection when DH is absent: never touch that.
            if (matrix == renderingStateProj.invoke(renderingState)) return false;
        } catch (Throwable t) {
            return false;
        }
        return true;
    }

    private static boolean jitterJoml(Object matrix) {
        try {
            jomlGet.invoke(matrix, (Object) tmp);
            FrameState.jitterInPlace(tmp);
            jomlSet.invoke(matrix, (Object) tmp);
            return true;
        } catch (Throwable t) {
            disable("adding jitter to its projection failed", t);
            return false;
        }
    }

    /** Mixin: DHCompat.getProjection() returned (the {@code dhProjection} uniform packs draw LODs with). */
    public static void onIrisDhProjection(Object matrix) {
        if (!off("jitter") && shouldJitter(matrix) && jitterJoml(matrix)) irisUniformJitters++;
    }

    private static Method glsmGetProj, glsmSetProj;
    private static Object scratch;

    // ------------------------------------------------------------------ Angelica 2.2.47 bug: dhProjection lost

    /*
     * Angelica 2.2.47 runs CustomUniforms.optimise() BEFORE it builds the DH programs. optimise() drops every
     * built-in uniform that no already-built pack program reads. In Complementary with Shadow Quality Off nothing
     * else reads dhProjection, so the DH programs never receive it: it stays all zeros, every LOD vertex lands on
     * one point and DH draws nothing. Upload the DH matrices Iris left out ourselves, right after Iris bound the
     * LOD program. Matrices Iris still uploads are left alone.
     */
    private static final String[] DH_MATS = { "dhProjection", "dhProjectionInverse", "dhPreviousProjection" };
    private static Field fLodProgId, fLodProgCu;
    private static Object dhFixCu; // the CustomUniforms dhFixMissing was worked out for (new one per pack load)
    private static boolean[] dhFixMissing;
    private static boolean dhFixFailed;
    private static final java.util.Map<Integer, int[]> dhFixLocs = new java.util.HashMap<>();
    private static final float[] dhCur = new float[16], dhInv = new float[16], dhPrev = new float[16];
    private static boolean dhCurValid, dhPrevValid;
    private static Method dhGetProjection, jomlInvert;
    private static Object dhInvScratch;
    private static java.nio.FloatBuffer dhBuf;
    private static int dhMatrixUploads;
    /** Matrix uploads done by the fix last frame (0 = Iris uploads them itself, or no DH drawn). */
    public static int dhMatrixUploadsLast;

    /** Self-test / log: which DH matrices Iris left out for the current pack, and last frame's uploads. */
    public static String dhFixInfo() {
        if (dhFixFailed) return "dhMatrixFix=failed";
        StringBuilder sb = new StringBuilder("dhMatrixFix missing=[");
        for (int i = 0; dhFixMissing != null && i < DH_MATS.length; i++) if (dhFixMissing[i]) sb.append(DH_MATS[i])
            .append(' ');
        return sb.append("] uploadsLastFrame=")
            .append(dhMatrixUploadsLast)
            .append(" keptThroughOptimise=")
            .append(dhKeptLast)
            .append(" restored=")
            .append(dhRestoredLast)
            .toString();
    }

    /** MixinCustomUniforms_DhKeep: DH matrices found before / put back after the last CustomUniforms.optimise(). */
    public static volatile int dhKeptLast = -1, dhRestoredLast = -1;

    /** MixinCustomUniforms_DhKeep: keep the DH matrices in Iris's upload list (DH installed; test key dhOff=dhkeep). */
    public static boolean keepDhMatricesThroughOptimise() {
        return Features.dhMatrixFix && installed() && !off("dhkeep");
    }

    public static boolean isDhMatrixName(String name) {
        for (String m : DH_MATS) if (m.equals(name)) return true;
        return false;
    }

    public static void onDhMatricesKept(int found, int restored) {
        dhKeptLast = found;
        dhRestoredLast = restored;
        if (restored > 0) NHUpscale.LOG.info(
            "NH Upscale: Distant Horizons with shaders: {} of {} DH matrices put back after Iris dropped them as unused (programs built later read them)",
            restored,
            found);
    }

    /** Mixin: IrisLodRenderProgram.fillUniformData, the LOD program is bound. */
    public static void uploadMissingDhMatrices(Object program) {
        if (dhFixFailed || program == null || off("dhmat")) return;
        if (jomlMatrix4f == null && !available()) return;
        if (jomlMatrix4f == null || shadowsBeingRendered()) return;
        try {
            dhFixFrameCheck();
            if (fLodProgId == null) {
                fLodProgCu = findField(program.getClass(), "customUniforms");
                fLodProgId = findField(program.getClass(), "id");
            }
            Object cu = fLodProgCu.get(program);
            if (cu != dhFixCu) {
                dhFixMissing = missingFromIris(cu);
                dhFixCu = cu;
                dhFixLocs.clear();
                NHUpscale.LOG.info("NH Upscale: Distant Horizons with shaders: {}", dhFixInfo());
            }
            int id = fLodProgId.getInt(program);
            int[] locs = dhFixLocs.get(id);
            if (locs == null) {
                locs = new int[DH_MATS.length];
                for (int i = 0; i < locs.length; i++)
                    locs[i] = dhFixMissing[i] ? org.lwjgl.opengl.GL20.glGetUniformLocation(id, DH_MATS[i]) : -1;
                dhFixLocs.put(id, locs);
            }
            if (locs[0] < 0 && locs[1] < 0 && locs[2] < 0) return;
            if (!dhCurValid) {
                if (dhGetProjection == null) {
                    dhGetProjection = Class.forName("net.coderbot.iris.compat.dh.DHCompat")
                        .getMethod("getProjection");
                    jomlInvert = jomlMatrix4f.getMethod("invert");
                    dhInvScratch = jomlMatrix4f.getConstructor()
                        .newInstance();
                    dhBuf = org.lwjgl.BufferUtils.createFloatBuffer(16);
                }
                // the same matrix Iris would upload (fresh each call; MixinIrisDh_Jitter adds the frame's jitter)
                jomlGet.invoke(dhGetProjection.invoke(null), (Object) dhCur);
                jomlSet.invoke(dhInvScratch, (Object) dhCur);
                jomlInvert.invoke(dhInvScratch);
                jomlGet.invoke(dhInvScratch, (Object) dhInv);
                dhCurValid = true;
            }
            float[][] values = { dhCur, dhInv, dhPrevValid ? dhPrev : dhCur };
            for (int i = 0; i < locs.length; i++) {
                if (locs[i] < 0) continue;
                dhBuf.clear();
                dhBuf.put(values[i])
                    .flip();
                org.lwjgl.opengl.GL20.glUniformMatrix4(locs[i], false, dhBuf);
                dhMatrixUploads++;
            }
        } catch (Throwable t) {
            dhFixFailed = true;
            NHUpscale.LOG.error("NH Upscale: Distant Horizons matrix fix failed", t);
            ChatWarn.warn(
                "dhmat",
                "Distant Horizons matrix fix failed (" + ChatWarn.brief(t)
                    + "). Far terrain may be invisible with shaders whose shadows are off.");
        }
    }

    /** Which of {@link #DH_MATS} Iris will NOT upload: not in CustomUniforms' optimised upload order. */
    private static boolean[] missingFromIris(Object cu) throws Exception {
        java.util.List<?> order = (java.util.List<?>) findField(cu.getClass(), "uniformOrder").get(cu);
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Object u : order) names.add(
            (String) u.getClass()
                .getMethod("getName")
                .invoke(u));
        boolean[] missing = new boolean[DH_MATS.length];
        for (int i = 0; i < missing.length; i++) missing[i] = !names.contains(DH_MATS[i]);
        return missing;
    }

    /** Mixin: right after IrisLodRenderProgram pushed DH's projection into GLSM (gl_ProjectionMatrix). */
    public static void onIrisLodProgramProjection() {
        if (state <= 0 || shadowsBeingRendered()) return;
        if (!off("target")) recordLodTarget();
        if (jomlMatrix4f == null || !FrameState.jitterActive() || off("jitter")) return;
        try {
            if (glsmGetProj == null) {
                Class<?> glsm = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMMatrices");
                glsmGetProj = glsm.getMethod("getProjectionMatrix");
                glsmSetProj = glsm.getMethod("setProjectionMatrix", Class.forName("org.joml.Matrix4fc"));
                scratch = jomlMatrix4f.getConstructor()
                    .newInstance();
            }
            jomlGet.invoke(glsmGetProj.invoke(null), (Object) tmp);
            FrameState.jitterInPlace(tmp);
            jomlSet.invoke(scratch, (Object) tmp);
            glsmSetProj.invoke(null, scratch);
            irisLodJitters++;
        } catch (Throwable t) {
            disable("adding jitter to the LOD shader projection failed", t);
        }
    }
}
