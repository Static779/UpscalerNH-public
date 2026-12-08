package dev.whalestorm.nhupscale;

import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

import javax.imageio.ImageIO;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiDownloadTerrain;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ScreenShotHelper;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.WorldType;

import org.lwjgl.opengl.Display;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;

/**
 * Unattended in-game test. Only runs when config/nhupscale-selftest.properties exists.
 *
 * <p>
 * Loads (or creates) a creative test world, then walks through stages. Each stage sets the render
 * scale / upscaler / shaders / scene, waits, measures (FPS, GPU and CPU milliseconds of the world
 * render + upscale), takes a screenshot through the game's own F2 code and checks:
 * <ul>
 * <li>the upscale path ran on every frame (or not at all at 100%), at the expected small size;</li>
 * <li>the scaled screenshot looks like the same scene at 100% (brightness and share of near-black
 * pixels), which catches a broken shader pipeline.</li>
 * </ul>
 * Logs "NHST PASS/FAIL ...", "NHST TABLE ..." and "NHST SUMMARY ...", then quits the game.
 * Settings changes are in memory only. Scenes: ground (spawn, your render distance), far (80 blocks
 * up, render distance 24), mobs (~150 animals and villagers in view).
 */
public final class SelfTest {

    private static final class Stage {

        final String name, scene, compareTo;
        final int scale;
        final UpscaleConfig.Upscaler up;
        final Boolean shaders; // null = leave as is
        final boolean toggleFullscreen;
        final long settleMs, measureMs;
        String profile; // shader pack profile to apply at stage start, or "RESTORE"

        Stage(String name, String scene, int scale, UpscaleConfig.Upscaler up, Boolean shaders,
            boolean toggleFullscreen, String compareTo, long settleMs, long measureMs) {
            this.name = name;
            this.scene = scene;
            this.scale = scale;
            this.up = up;
            this.shaders = shaders;
            this.toggleFullscreen = toggleFullscreen;
            this.compareTo = compareTo;
            this.settleMs = settleMs;
            this.measureMs = measureMs;
        }
    }

    private static final UpscaleConfig.Upscaler FSR = UpscaleConfig.Upscaler.FSR1;
    private static final UpscaleConfig.Upscaler BIL = UpscaleConfig.Upscaler.BILINEAR;
    private static final UpscaleConfig.Upscaler DLS = UpscaleConfig.Upscaler.DLSS;

    private final String world;
    private final long seed;
    private final long warmupMs;
    private final int farRenderDistance, mobCount;
    private final String stressProfile;
    private Properties ownShaderOptions;
    private File shaderOptionsFile;
    private boolean profileChanged;
    private final List<Stage> stages = new ArrayList<>();

    private int menuTicks, worldTicks;
    private boolean loadRequested, inWorld, finished;
    private final long startMs = System.currentTimeMillis();
    private long phaseStart;
    private int stageIdx = -1;
    private boolean measuring, wantShot;
    private volatile boolean shotDone;
    private int shotWait;
    private String pendingShotName;
    private long frames, screenFrames, measureStartNs, upscaledAtStart;
    private long bridgedAtStart, dlssAtStart;
    private long gpuAtStart, gpuSamplesAtStart, cpuAtStart, cpuSamplesAtStart;
    private int pass, fail;
    private final StringBuilder table = new StringBuilder();
    private final Map<String, double[]> imageStats = new HashMap<>();
    private final Deque<String> commands = new ArrayDeque<>();
    private float pitch = 12f;
    // Per-render-frame camera motion for the motion-vector tests.
    private volatile float yaw = 135f, yawRate; // degrees, degrees per second
    private volatile double strafeSpeed; // blocks per second, sideways
    private double strafeX0, strafeZ0;
    private long cameraClockNs;
    private final java.util.Map<String, String> stageNotes = new java.util.HashMap<>();
    private double homeX, homeY, homeZ;
    private Stage lastMeasured;

    // Saved settings, restored before quitting.
    private boolean savedVsync, savedPause;
    private int savedFps, savedRenderDistance;
    private boolean shadersOff;
    private boolean dhBaseline;

    SelfTest(Properties p) {
        world = p.getProperty("world", "NHUpscaleTest");
        dlssSource = p.getProperty("dlssSource", "");
        seed = Long.parseLong(p.getProperty("seed", "20261125"));
        warmupMs = Long.parseLong(p.getProperty("warmupSeconds", "60")) * 1000L;
        farRenderDistance = Integer.parseInt(p.getProperty("farRenderDistance", "24"));
        DhCompat.setTestOff(p.getProperty("dhOff", ""));
        mobCount = Integer.parseInt(p.getProperty("mobCount", "150"));
        stressProfile = p.getProperty("stressProfile", "ULTRA");
        long s = Long.parseLong(p.getProperty("settleSeconds", "10")) * 1000L;
        long m = Long.parseLong(p.getProperty("measureSeconds", "15")) * 1000L;
        long farSettle = Long.parseLong(p.getProperty("farSettleSeconds", "120")) * 1000L;
        java.util.Set<String> scenes = new java.util.HashSet<>(
            java.util.Arrays.asList(
                p.getProperty("scenes", "ground,far,mobs,resize,noshader,profile,ssaa")
                    .split("\\s*,\\s*")));

        if (scenes.contains("ground")) {
            stages.add(new Stage("ground-native100", "ground", 100, FSR, null, false, null, s, m));
            stages.add(new Stage("ground-fsr77", null, 77, FSR, null, false, "ground-native100", s, m));
            stages.add(new Stage("ground-fsr67", null, 67, FSR, null, false, "ground-native100", s, m));
            stages.add(new Stage("ground-bilinear67", null, 67, BIL, null, false, "ground-native100", s, m));
            stages.add(new Stage("ground-fsr50", null, 50, FSR, null, false, "ground-native100", s, m));
        }
        if (scenes.contains("far")) {
            stages.add(new Stage("far-native100", "far", 100, FSR, null, false, null, farSettle, m));
            stages.add(new Stage("far-fsr77", null, 77, FSR, null, false, "far-native100", s, m));
            stages.add(new Stage("far-fsr67", null, 67, FSR, null, false, "far-native100", s, m));
            stages.add(new Stage("far-fsr50", null, 50, FSR, null, false, "far-native100", s, m));
            stages.add(new Stage("far-native100b", null, 100, FSR, null, false, "far-native100", s, m));
        }
        if (scenes.contains("mobs")) {
            stages.add(new Stage("mobs-native100", "mobs", 100, FSR, null, false, null, 30000, m));
            stages.add(new Stage("mobs-fsr67", null, 67, FSR, null, false, "mobs-native100", s, m));
            stages.add(new Stage("mobs-fsr50", null, 50, FSR, null, false, "mobs-native100", s, m));
        }
        if (scenes.contains("resize")) {
            stages.add(new Stage("resize1-windowed67", null, 67, FSR, null, true, null, s, 5000));
            stages.add(new Stage("resize2-full67", null, 67, FSR, null, true, null, s, 5000));
            stages.add(new Stage("resize3-windowed67", null, 67, FSR, null, true, "resize1-windowed67", s, 5000));
            stages.add(new Stage("resize4-full67", null, 67, FSR, null, true, "resize2-full67", s, 5000));
        }
        if (scenes.contains("noshader")) {
            stages.add(new Stage("noshader100", null, 100, FSR, Boolean.FALSE, false, null, 20000, m));
            stages.add(new Stage("noshader67", null, 67, FSR, null, false, "noshader100", s, m));
            stages.add(new Stage("shaderback67", null, 67, FSR, Boolean.TRUE, false, null, 40000, m));
        }
        if (scenes.contains("profile")) {
            // Shader-settings stress: the pack's own top quality profile, in the far view.
            String n = stressProfile.toLowerCase(Locale.ROOT);
            Stage first = new Stage(n + "-native100", "far", 100, FSR, null, false, null, farSettle, m);
            first.profile = stressProfile;
            stages.add(first);
            stages.add(new Stage(n + "-fsr77", null, 77, FSR, null, false, n + "-native100", s, m));
            stages.add(new Stage(n + "-fsr67", null, 67, FSR, null, false, n + "-native100", s, m));
            stages.add(new Stage(n + "-fsr50", null, 50, FSR, null, false, n + "-native100", s, m));
            Stage back = new Stage("own-settings100", null, 100, FSR, null, false, null, 40000, m);
            back.profile = "RESTORE";
            stages.add(back);
        }
        dhBaseline = scenes.contains("dh");
        if (scenes.contains("dh")) {
            // Distant Horizons: LOD pixels must get their own depth, motion and jitter (shaders on, then off).
            long dhSettle = Long.parseLong(p.getProperty("dhSettleSeconds", "45")) * 1000L;
            // Baseline first: 100%, no jitter, nothing of ours in the frame - does DH draw LOD depth at all here?
            stages.add(new Stage("dh-base", "dh-base", 100, FSR, null, false, null, dhSettle, 3000));
            stages.add(new Stage("dh-still", "dh-still", 67, FSR, null, false, null, 8000, 3000));
            stages.add(new Stage("dh-strafe", "dh-strafe", 67, FSR, null, false, null, 3000, 2000));
            stages.add(new Stage("dh-turn", "dh-turn", 67, FSR, null, false, null, 3000, 2000));
            stages.add(new Stage("dh-view-native100", "dh-view", 100, FSR, null, false, null, 8000, m));
            stages.add(new Stage("dh-view-dlssQ", "dh-view", 67, DLS, null, false, "dh-view-native100", 12000, m));
            stages.add(new Stage("dh-still-noshader", "dh-still", 67, FSR, Boolean.FALSE, false, null, 20000, 3000));
            stages.add(new Stage("dh-strafe-noshader", "dh-strafe", 67, FSR, null, false, null, 3000, 2000));
            stages.add(new Stage("dh-shaderback", "dh-view", 67, FSR, Boolean.TRUE, false, null, 40000, 3000));
        }
        if (scenes.contains("motion")) {
            // Phase 3: jitter on, motion vectors checked against the camera's own movement.
            stages.add(new Stage("motion-still", "motion-still", 67, FSR, null, false, null, 8000, 5000));
            stages.add(new Stage("motion-turn", "motion-turn", 67, FSR, null, false, null, 5000, 5000));
            stages.add(new Stage("motion-strafe", "motion-strafe", 67, FSR, null, false, null, 5000, 5000));
            stages.add(new Stage("motion-native-turn", "motion-turn", 100, FSR, null, false, null, 5000, 5000));
            // Depth-source experiments: Iris's own depth copies, then shaders off.
            stages.add(new Stage("motion-still-dt1", "motion-still-dt1", 67, FSR, null, false, null, 5000, 3000));
            stages.add(new Stage("motion-still-dt2", "motion-still-dt2", 67, FSR, null, false, null, 5000, 3000));
            stages.add(
                new Stage("motion-still-noshader", "motion-still", 67, FSR, Boolean.FALSE, false, null, 15000, 3000));
            stages.add(new Stage("motion-strafe-noshader", "motion-strafe", 67, FSR, null, false, null, 5000, 3000));
            stages.add(new Stage("motion-shaderback", "motion-still", 67, FSR, Boolean.TRUE, false, null, 30000, 3000));
        }
        if (scenes.contains("p5")) {
            // Phase 5: frame-time table (3 scenes x native / DLSS Quality / DLSS Performance).
            String[][] sc = { { "ground", "10000" }, { "far", String.valueOf(farSettle) }, { "mobs", "30000" } };
            for (String[] x : sc) {
                String n = "p5-" + x[0];
                stages.add(new Stage(n + "-native", x[0], 100, FSR, null, false, null, Long.parseLong(x[1]), m));
                stages.add(new Stage(n + "-dlssQ", null, 67, DLS, null, false, n + "-native", 12000, m));
                stages.add(new Stage(n + "-dlssP", null, 50, DLS, null, false, n + "-native", 12000, m));
            }
            // Texture sharpness with / without mip bias (same spot, DLSS Quality).
            addSharpStages(s, m);
            // 20 quick mode switches.
            int[][] modes = { { 100, 0 }, { 67, 1 }, { 50, 1 }, { 100, 1 }, { 67, 0 }, { 59, 1 } };
            for (int i = 1; i <= 20; i++) {
                int[] md = modes[i % modes.length];
                stages
                    .add(new Stage("p5-switch" + i, null, md[0], md[1] == 1 ? DLS : FSR, null, false, null, 1500, 500));
            }
            // Teleport 600 blocks with DLSS on: the history must be reset.
            stages.add(new Stage("p5-tp", "p5-tp", 67, DLS, null, false, null, 8000, 3000));
        }
        if (scenes.contains("p5sharp")) addSharpStages(s, m);
        if (scenes.contains("warn")) {
            // Chat warnings + retry: DLSS without NVIDIA's file (warning, automatic retry after 10 s, still failing),
            // then the file appears mid-session and a settings change retries (bridge + NGX restart).
            stages.add(new Stage("warn-nofile", "warn-nofile", 67, DLS, null, false, null, 25000, 3000));
            stages.add(new Stage("warn-addfile", "warn-addfile", 67, DLS, null, false, null, 15000, 5000));
        }
        if (scenes.contains("menu")) {
            stages.add(new Stage("menu-open", "menu-open", 100, FSR, null, false, null, 2000, 2000));
            stages.add(new Stage("menu-apply", "menu-apply", 67, DLS, null, false, null, 8000, 5000));
        }
        if (scenes.contains("jitsign")) {
            // Which jitter sign lets DLSS rebuild the most detail on a still scene (replaces the CTRL+ALT+F9 check).
            stages.add(new Stage("js-native", "p5-spot-native", 100, FSR, null, false, null, 15000, m));
            for (String sg : new String[] { "pp", "np", "pn", "nn" }) {
                stages.add(new Stage("js-q-" + sg, "p5-spot-js-" + sg, 67, DLS, null, false, "js-native", 10000, m));
            }
            for (String sg : new String[] { "pp", "nn" }) {
                stages
                    .add(new Stage("js-dlaa-" + sg, "p5-spot-js-" + sg, 100, DLS, null, false, "js-native", 10000, m));
            }
        }
        if (scenes.contains("dlss")) {
            // Phase 4: DLAA (100%) through NGX, plus a preview of DLSS at 67% / 50% against FSR 1.
            stages.add(new Stage("dlss-native100", "dlss", 100, FSR, null, false, null, s, m));
            stages.add(new Stage("dlss-dlaa", null, 100, DLS, null, false, "dlss-native100", 15000, m));
            stages.add(new Stage("dlss-fsr67", null, 67, FSR, null, false, "dlss-native100", s, m));
            stages.add(new Stage("dlss-quality67", null, 67, DLS, null, false, "dlss-native100", 15000, m));
            stages.add(new Stage("dlss-perf50", null, 50, DLS, null, false, "dlss-native100", 15000, m));
            stages.add(new Stage("dlss-dlaa-turn", "dlss-turn", 100, DLS, null, false, null, 8000, m));
            stages.add(new Stage("dlss-quality67-turn", null, 67, DLS, null, false, null, 8000, m));
        }
        if (scenes.contains("bridge")) {
            // Phase 2: OpenGL <-> Vulkan round trip box, at native and scaled, through 10 resizes, then a soak.
            long soak = Long.parseLong(p.getProperty("soakSeconds", "600")) * 1000L;
            stages.add(new Stage("bridge-native100", "bridge", 100, FSR, null, false, null, s, m));
            stages.add(new Stage("bridge-fsr67", null, 67, FSR, null, false, null, s, m));
            for (int i = 1; i <= 10; i++) {
                stages.add(new Stage("bridge-resize" + i, null, 67, FSR, null, true, null, 3000, 2000));
            }
            stages.add(new Stage("bridge-soak", null, 67, FSR, null, false, null, s, soak));
        }
        if (scenes.contains("ssaa")) {
            // Supersampling stress, last because it needs the most VRAM.
            stages.add(new Stage("far2-native100", "far", 100, FSR, null, false, null, 40000, m));
            stages.add(new Stage("far2-ssaa150", null, 150, FSR, null, false, "far2-native100", s, m));
            stages.add(new Stage("far2-ssaa200", null, 200, FSR, null, false, "far2-native100", s, m));
        }
    }

    /** Texture sharpness with / without mip bias: an empty spot 1200 blocks away (no wandering mobs), looking down. */
    private void addSharpStages(long s, long m) {
        stages.add(new Stage("p5-sharp-native", "p5-spot-native", 100, FSR, null, false, null, 15000, m));
        stages.add(new Stage("p5-sharp-nobias", "p5-spot-nobias", 67, DLS, null, false, "p5-sharp-native", 12000, m));
        stages.add(new Stage("p5-sharp-bias", "p5-spot-bias", 67, DLS, null, false, "p5-sharp-native", 12000, m));
        stages.add(new Stage("p5-sharp-native2", "p5-spot-native", 100, FSR, null, false, "p5-sharp-native", 8000, m));
    }

    static void maybeStart(File configDir) {
        File f = new File(configDir, "nhupscale-selftest.properties");
        if (!f.isFile()) return;
        Properties p = new Properties();
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            p.load(in);
        } catch (Exception e) {
            NHUpscale.LOG.error("NHST could not read {}", f, e);
            return;
        }
        SelfTest t = new SelfTest(p);
        cpw.mods.fml.common.FMLCommonHandler.instance()
            .bus()
            .register(t);
        // A failure must stay visible to the checks: an automatic retry that worked would hide it.
        Recovery.setAutomaticRetries(false);
        log("ARMED world=" + t.world + " stages=" + t.stages.size());
    }

    private static void log(String s) {
        NHUpscale.LOG.info("NHST {}", s);
    }

    private void check(String name, boolean ok, String detail) {
        if (ok) pass++;
        else fail++;
        log((ok ? "PASS " : "FAIL ") + name + " " + detail);
    }

    // ------------------------------------------------------------------ client tick: drive stages

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent e) {
        if (e.phase != TickEvent.Phase.END || finished) return;
        Minecraft mc = Minecraft.getMinecraft();
        try {
            if (System.currentTimeMillis() - startMs > 30 * 60 * 1000L) {
                check("watchdog", false, "test took longer than 30 minutes");
                finish(mc);
                return;
            }
            if (!loadRequested) {
                // Any menu counts: this pack replaces GuiMainMenu with Custom Main Menu's own screen.
                if (mc.theWorld == null && mc.currentScreen != null && ++menuTicks > 100) {
                    loadRequested = true;
                    log(
                        "LOADING WORLD " + world
                            + " from "
                            + mc.currentScreen.getClass()
                                .getName());
                    mc.launchIntegratedServer(
                        world,
                        world,
                        new WorldSettings(seed, WorldSettings.GameType.CREATIVE, true, false, WorldType.DEFAULT));
                }
                return;
            }
            if (mc.thePlayer == null || mc.theWorld == null) return;
            worldTicks++;
            if (!inWorld) {
                inWorld = true;
                log("IN WORLD display=" + mc.displayWidth + "x" + mc.displayHeight);
                if (dhBaseline) {
                    // in memory only: warm up at native, FSR, no jitter, so the DH baseline sees an untouched frame
                    UpscaleConfig.renderScale = 100;
                    UpscaleConfig.upscaler = FSR;
                    UpscaleConfig.jitter = false;
                    log("DH baseline: warming up at 100% FSR1, no jitter");
                }
                savedVsync = mc.gameSettings.enableVsync;
                savedFps = mc.gameSettings.limitFramerate;
                savedPause = mc.gameSettings.pauseOnLostFocus;
                savedRenderDistance = mc.gameSettings.renderDistanceChunks;
                mc.gameSettings.pauseOnLostFocus = false;
                mc.gameSettings.enableVsync = false;
                mc.gameSettings.limitFramerate = 260; // = unlimited
                Display.setVSyncEnabled(false);
                if (!mc.isFullScreen()) mc.toggleFullscreen();
                MinecraftServer server = MinecraftServer.getServer();
                if (server != null) server.getConfigurationManager()
                    .setCommandsAllowedForAll(true);
                readOwnShaderOptions(mc);
                homeX = Math.floor(mc.thePlayer.posX) + 0.5;
                homeZ = Math.floor(mc.thePlayer.posZ) + 0.5;
                // The saved player position may be mid-air (an earlier run left it 80 blocks up in the far
                // scene), so stand on the terrain: highest block in this column + eye clearance.
                int top = groundY(mc);
                homeY = top > 0 ? top + 0.1 : Math.floor(mc.thePlayer.posY) + 1;
                log(
                    "home " + homeX
                        + " "
                        + homeY
                        + " "
                        + homeZ
                        + " (terrain top "
                        + top
                        + ", player y "
                        + (int) mc.thePlayer.posY
                        + ")");
                homeZ = Math.floor(mc.thePlayer.posZ) + 0.5;
                commands.add("/gamerule doDaylightCycle false");
                commands.add("/gamerule doMobSpawning false");
                commands.add("/time set 6000");
                commands.add("/weather clear 1000000");
                phaseStart = System.currentTimeMillis();
            }
            // Run queued chat commands, a few per tick (they execute on the server thread).
            for (int i = 0; i < 8 && !commands.isEmpty(); i++) mc.thePlayer.sendChatMessage(commands.poll());

            // Keep the game running: close pause menus and the like.
            if (worldTicks > 20 && !keepScreens
                && mc.currentScreen != null
                && !(mc.currentScreen instanceof GuiDownloadTerrain)
                && !(mc.currentScreen instanceof GuiConnecting)) {
                mc.displayGuiScreen(null);
            }
            // Same view every frame, so FPS and screenshots compare.
            mc.thePlayer.rotationYaw = mc.thePlayer.prevRotationYaw = yaw;
            mc.thePlayer.rotationPitch = mc.thePlayer.prevRotationPitch = pitch;
            mc.thePlayer.capabilities.isFlying = true;
            mc.thePlayer.motionX = mc.thePlayer.motionY = mc.thePlayer.motionZ = 0;

            long now = System.currentTimeMillis();
            if (stageIdx < 0) {
                if (now - phaseStart >= warmupMs) startStage(mc, 0);
                return;
            }
            if (stageIdx >= stages.size()) return;
            Stage st = stages.get(stageIdx);
            if (!measuring && !wantShot && !shotDone && now - phaseStart >= st.settleMs) {
                measuring = true;
                frames = 0;
                screenFrames = 0;
                measureStartNs = System.nanoTime();
                upscaledAtStart = RenderScale.upscaledFrames;
                dlssAtStart = RenderScale.dlssFrames;
                bridgedAtStart = dev.whalestorm.nhupscale.bridge.VulkanBridge.bridgedFrames;
                gpuAtStart = RenderScale.gpuNsTotal;
                gpuSamplesAtStart = RenderScale.gpuSamples;
                cpuAtStart = RenderScale.cpuNsTotal;
                cpuSamplesAtStart = RenderScale.cpuSamples;
            } else if (measuring && (System.nanoTime() - measureStartNs) / 1_000_000L >= st.measureMs) {
                if (st.name.startsWith("motion") || isDhMotion(st)) {
                    MotionVectors.lastProbe = null;
                    MotionVectors.probeRequested = true;
                }
                if (st.name.startsWith("bridge")) {
                    dev.whalestorm.nhupscale.bridge.VulkanBridge.probeRight = -1;
                    dev.whalestorm.nhupscale.bridge.VulkanBridge.probeLeft = -1;
                    dev.whalestorm.nhupscale.bridge.VulkanBridge.probeRequested = true;
                }
                measuring = false;
                endStage(mc, st); // asks for a screenshot on the next frame
            } else if (shotDone) {
                shotDone = false;
                if (pendingMotionCheck != null) {
                    MotionVectors.Probe p = MotionVectors.lastProbe;
                    if (p != null) judgeMotion(pendingMotionCheck, p);
                    else check(pendingMotionCheck.name, false, "no motion probe was taken");
                    pendingMotionCheck = null;
                }
                compareImage(st);
                if (st.name.startsWith("bridge") && dev.whalestorm.nhupscale.bridge.VulkanBridge.failed()) {
                    log("bridge failed - skipping the remaining bridge stages");
                    finish(mc);
                    return;
                }
                if (stageIdx + 1 < stages.size()) startStage(mc, stageIdx + 1);
                else finish(mc);
            }
        } catch (Throwable t) {
            NHUpscale.LOG.error("NHST exception", t);
            check("exception", false, t.toString());
            finish(mc);
        }
    }

    private int resetsAtStageStart;
    private boolean keepScreens;
    private String savedQuality, savedUpscaler;
    private String dlssSource = "";

    private void startStage(Minecraft mc, int i) throws Exception {
        stageIdx = i;
        Stage st = stages.get(i);
        resetsAtStageStart = FrameState.resetCount;
        if (st.scene != null && !st.scene.startsWith("p5-")) UpscaleConfig.mipBias = true;
        UpscaleConfig.renderScale = st.scale;
        UpscaleConfig.upscaler = st.up;
        if (st.toggleFullscreen) mc.toggleFullscreen();
        if (st.shaders != null) {
            Class.forName("net.coderbot.iris.Iris")
                .getMethod("toggleShaders", Minecraft.class, boolean.class)
                .invoke(null, mc, st.shaders);
            shadersOff = !st.shaders;
            log("shaders -> " + st.shaders);
        }
        if (st.profile != null) applyShaderProfile(mc, st.profile);
        if (st.scene != null) setScene(mc, st.scene);
        measuring = false;
        phaseStart = System.currentTimeMillis();
        log("STAGE " + st.name + " scale=" + st.scale + " up=" + st.up);
    }

    /** Standing height at home: the server world loads the chunk if needed (client chunks may not be in yet). */
    private int groundY(Minecraft mc) {
        int top = groundAt((int) Math.floor(homeX), (int) Math.floor(homeZ));
        return top > 0 ? top : mc.theWorld.getHeightValue((int) Math.floor(homeX), (int) Math.floor(homeZ));
    }

    private static int groundAt(int x, int z) {
        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null && server.worldServers != null && server.worldServers[0] != null) {
                int y = server.worldServers[0].getTopSolidOrLiquidBlock(x, z);
                if (y > 0) return y;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private void setScene(Minecraft mc, String scene) {
        if (homeY > 200 || homeY < 1) {
            int top = groundY(mc);
            if (top > 0) {
                homeY = top + 0.1;
                log("home height corrected to " + homeY);
            }
        }
        String me = mc.thePlayer.getCommandSenderName();
        if ("far".equals(scene)) {
            pitch = 25f;
            setRenderDistance(mc, farRenderDistance);
            commands.add(String.format(Locale.ROOT, "/tp %s %.1f %.1f %.1f", me, homeX, homeY + 80, homeZ));
        } else if (scene.startsWith("warn-")) {
            if (savedQuality == null) {
                savedQuality = UpscaleConfig.config()
                    .get(UpscaleConfig.CAT_MAIN, "quality", "Native")
                    .getString();
                savedUpscaler = UpscaleConfig.config()
                    .get(UpscaleConfig.CAT_MAIN, "upscaler", "FSR1")
                    .getString();
            }
            Recovery.setAutomaticRetries(true);
            if ("warn-addfile".equals(scene)) {
                java.io.File dir = new java.io.File(mc.mcDataDir, "nhupscale/dlss");
                dir.mkdirs();
                try {
                    java.nio.file.Files.copy(
                        java.nio.file.Paths.get(dlssSource),
                        new java.io.File(dir, dev.whalestorm.nhupscale.bridge.NativeBridge.dlssLibraryName()).toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    log("copied DLSS library into " + dir);
                } catch (Exception ex) {
                    check("warn-copy", false, ex.toString());
                }
            }
            // Same as the options screen's Done: set the properties and fire the change event (= manual retry).
            UpscaleConfig.config()
                .get(UpscaleConfig.CAT_MAIN, "quality", "Native")
                .set("Quality");
            UpscaleConfig.config()
                .get(UpscaleConfig.CAT_MAIN, "upscaler", "FSR1")
                .set("DLSS");
            cpw.mods.fml.common.FMLCommonHandler.instance()
                .bus()
                .post(
                    new cpw.mods.fml.client.event.ConfigChangedEvent.OnConfigChangedEvent(
                        NHUpscale.MODID,
                        null,
                        true,
                        false));
        } else if ("menu-open".equals(scene)) {
            keepScreens = true;
            savedQuality = UpscaleConfig.config()
                .get(UpscaleConfig.CAT_MAIN, "quality", "Native")
                .getString();
            savedUpscaler = UpscaleConfig.config()
                .get(UpscaleConfig.CAT_MAIN, "upscaler", "FSR1")
                .getString();
            mc.displayGuiScreen(new ConfigGui(null));
        } else if ("menu-apply".equals(scene)) {
            keepScreens = false;
            mc.displayGuiScreen(null);
            // Start from the 'before' state so the check proves the event changed it.
            UpscaleConfig.renderScale = 100;
            UpscaleConfig.upscaler = FSR;
            // Exactly what the options screen does on Done: change the properties, fire OnConfigChangedEvent.
            UpscaleConfig.config()
                .get(UpscaleConfig.CAT_MAIN, "quality", "Native")
                .set("Quality");
            UpscaleConfig.config()
                .get(UpscaleConfig.CAT_MAIN, "upscaler", "FSR1")
                .set("DLSS");
            cpw.mods.fml.common.FMLCommonHandler.instance()
                .bus()
                .post(
                    new cpw.mods.fml.client.event.ConfigChangedEvent.OnConfigChangedEvent(
                        NHUpscale.MODID,
                        null,
                        true,
                        false));
            check(
                "menu-apply-live",
                UpscaleConfig.renderScale == 67 && UpscaleConfig.upscaler == DLS,
                "after the change event: upscaler=" + UpscaleConfig.upscaler
                    + " quality="
                    + UpscaleConfig.quality
                    + " scale="
                    + UpscaleConfig.renderScale);
        } else if (scene.startsWith("p5-")) {
            setRenderDistance(mc, savedRenderDistance);
            UpscaleConfig.debugMotion = false;
            yawRate = 0;
            strafeSpeed = 0;
            pitch = 12f;
            UpscaleConfig.mipBias = !scene.endsWith("nobias");
            UpscaleConfig.dlssJitterSignX = scene.endsWith("-np") || scene.endsWith("-nn") ? -1f : 1f;
            UpscaleConfig.dlssJitterSignY = scene.endsWith("-pn") || scene.endsWith("-nn") ? -1f : 1f;
            boolean tp = "p5-tp".equals(scene);
            if (scene.startsWith("p5-spot")) {
                // Empty ground far from the summoned animals; look 45 degrees down at it from 3 blocks up.
                double sx = homeX + 1200, sz = homeZ;
                int top = groundAt((int) Math.floor(sx), (int) Math.floor(sz));
                pitch = 45f;
                commands.add(
                    String.format(Locale.ROOT, "/tp %s %.1f %.1f %.1f", me, sx, (top > 0 ? top : homeY) + 3.0, sz));
            } else {
                commands.add(
                    String.format(
                        Locale.ROOT,
                        "/tp %s %.1f %.1f %.1f",
                        me,
                        tp ? homeX + 600 : homeX,
                        homeY + (tp ? 60 : 0),
                        homeZ));
            }
        } else if (scene.startsWith("dh-")) {
            setRenderDistance(mc, savedRenderDistance);
            UpscaleConfig.jitter = !"dh-base".equals(scene);
            UpscaleConfig.debugMotion = !"dh-view".equals(scene) && !"dh-base".equals(scene);
            yawRate = "dh-turn".equals(scene) ? 30f : 0f;
            strafeSpeed = 0;
            pitch = 6f; // just below the horizon: near terrain, the render-distance edge, LODs, then sky
            if ("dh-strafe".equals(scene)) {
                strafeSpeed = 12.0;
                strafeX0 = mc.thePlayer.posX;
                strafeZ0 = mc.thePlayer.posZ;
            } else if (!"dh-turn".equals(scene)) {
                yaw = 135f;
                commands.add(String.format(Locale.ROOT, "/tp %s %.1f %.1f %.1f", me, homeX, homeY + 40, homeZ));
            }
            cameraClockNs = System.nanoTime();
            stageClockNs = System.nanoTime();
        } else if (scene.startsWith("dlss")) {
            setRenderDistance(mc, savedRenderDistance);
            UpscaleConfig.debugMotion = false;
            pitch = 12f;
            strafeSpeed = 0;
            yawRate = "dlss-turn".equals(scene) ? 30f : 0f;
            if ("dlss".equals(scene)) {
                commands.add(String.format(Locale.ROOT, "/tp %s %.1f %.1f %.1f", me, homeX, homeY, homeZ));
            }
            cameraClockNs = System.nanoTime();
            stageClockNs = System.nanoTime();
        } else if (scene.startsWith("motion")) {
            setRenderDistance(mc, savedRenderDistance);
            UpscaleConfig.jitter = true;
            UpscaleConfig.debugMotion = true;
            yawRate = 0;
            strafeSpeed = 0;
            pitch = 12f;
            UpscaleConfig.motionDepthSource = scene.endsWith("-dt1") ? 1 : scene.endsWith("-dt2") ? 2 : 0;
            if (scene.startsWith("motion-still")) {
                commands.add(String.format(Locale.ROOT, "/tp %s %.1f %.1f %.1f", me, homeX, homeY, homeZ));
            } else if ("motion-turn".equals(scene)) {
                yawRate = 30f;
            } else if ("motion-strafe".equals(scene)) {
                pitch = -35f; // look up: sky in the top part, ground in the bottom part
                strafeSpeed = 4.0;
                strafeX0 = mc.thePlayer.posX;
                strafeZ0 = mc.thePlayer.posZ;
            }
            cameraClockNs = System.nanoTime();
            stageClockNs = System.nanoTime();
        } else if ("bridge".equals(scene)) {
            pitch = 12f;
            setRenderDistance(mc, savedRenderDistance);
            UpscaleConfig.debugBridge = true;
            commands.add(String.format(Locale.ROOT, "/tp %s %.1f %.1f %.1f", me, homeX, homeY, homeZ));
        } else if ("mobs".equals(scene)) {
            pitch = 12f;
            setRenderDistance(mc, savedRenderDistance);
            commands.add(String.format(Locale.ROOT, "/tp %s %.1f %.1f %.1f", me, homeX, homeY, homeZ));
            // Facing yaw 135 = towards -X and -Z. Fill a block in front of the camera.
            String[] kinds = { "Pig", "Cow", "Sheep", "Chicken", "Villager" };
            int perRow = 12;
            for (int n = 0; n < mobCount; n++) {
                int dx = -(4 + n % perRow), dz = -(4 + n / perRow);
                commands.add(
                    String.format(
                        Locale.ROOT,
                        "/summon %s %.1f %.1f %.1f",
                        kinds[n % kinds.length],
                        homeX + dx,
                        homeY + 1,
                        homeZ + dz));
            }
        } else {
            pitch = 12f;
            commands.add(String.format(Locale.ROOT, "/tp %s %.1f %.1f %.1f", me, homeX, homeY, homeZ));
        }
        log(
            "SCENE " + scene
                + " renderDistance="
                + mc.gameSettings.renderDistanceChunks
                + " commands="
                + commands.size());
    }

    /** Judges the probe taken on the frame after measuring ended (it is read in endStage's next frames). */
    private void checkMotion(Stage st) {
        MotionVectors.Probe p = MotionVectors.lastProbe;
        if (p == null) {
            // the probe is filled during the next rendered frame; check again when the screenshot is done
            pendingMotionCheck = st;
            return;
        }
        judgeMotion(st, p);
    }

    private Stage pendingMotionCheck;

    private static boolean isDhMotion(Stage st) {
        return st.name.startsWith("dh-") && !st.name.startsWith("dh-view") && !st.name.equals("dh-shaderback");
    }

    private void judgeMotion(Stage st, MotionVectors.Probe p) {
        String d = p.toString();
        if (!"dh-base".equals(st.scene)) check(
            st.name + "-jitter",
            p.jitteredProjections >= 1,
            "jittered projections this frame=" + p.jitteredProjections
                + " jitter=("
                + p.jitterX
                + ","
                + p.jitterY
                + ")");
        check(
            st.name + "-hand",
            p.hand > 0 && p.handMaxAbs == 0f,
            "hand samples=" + p.hand + " handMaxAbs=" + p.handMaxAbs);
        if (st.scene != null && st.scene.startsWith("dh-")) {
            judgeDh(st, p);
            return;
        }
        if (st.scene != null && st.scene.startsWith("motion-still")) {
            check(st.name, p.ground > 0 && p.groundMaxAbs < 0.05f && p.skyMaxAbs < 0.05f, d);
        } else if (st.scene != null && st.scene.equals("motion-turn")) {
            // Pure rotation: every pixel moves by about W/2 * P00 * tan(yaw step) at the centre.
            double expected = p.renderW / 2.0 * p.p00 * Math.tan(Math.toRadians(Math.abs(p.yawDeltaDeg)));
            double got = Math.abs(p.centerX);
            boolean ok = expected > 0.2 && Math.abs(got - expected) <= 0.15 * expected + 0.05
                && p.groundSignFlipsX == 0
                && Math.abs(p.centerY) < 0.2 * got + 0.1;
            check(st.name, ok, d + String.format(Locale.ROOT, " expectedCenterX=%.3f", expected));
        } else if (st.scene != null && st.scene.equals("motion-strafe")) {
            boolean ok = p.sky > 0 && p.ground > 0 && p.skyMaxAbs < 0.05f && p.groundMaxAbs > 0.1f;
            check(st.name, ok, d);
        }
    }

    /** Distant Horizons checks on a motion probe (see MotionVectors.Probe: lod / border fields). */
    private void judgeDh(Stage st, MotionVectors.Probe p) {
        String d = p.toString();
        boolean shaders = !shadersOff;
        check(
            st.name + "-dh-found",
            DhCompat.available(),
            "DH support: " + (DhCompat.available() ? "on" : DhCompat.whyNot()));
        check(st.name + "-dh-lods", p.lod >= 20, "LOD samples=" + p.lod + " of " + p.samples + " " + p.dh);
        check(
            st.name + "-dh-fresh",
            DhCompat.freshFrames > 0 && DhCompat.staleFrames * 20 <= DhCompat.freshFrames,
            "fresh=" + DhCompat.freshFrames
                + " stale="
                + DhCompat.staleFrames
                + " notDrawn="
                + DhCompat.notDrawnFrames
                + " notOverridden="
                + DhCompat.notOverriddenFrames);
        if (shaders) check(
            st.name + "-dh-iris-overrides",
            DhCompat.irisOverridesDh(),
            "Iris draws the LODs with the pack's DH programs (shouldOverride)");
        if ("dh-base".equals(st.scene)) {
            // baseline: only whether LOD depth exists (checked above)
        } else if (shaders) {
            check(
                st.name + "-dh-jitter",
                DhCompat.irisUniformJittersLast >= 1 && DhCompat.irisLodJittersLast >= 1,
                "Iris LOD projections jittered last frame: dhProjection uniform=" + DhCompat.irisUniformJittersLast
                    + " gl_ProjectionMatrix="
                    + DhCompat.irisLodJittersLast);
        } else {
            check(
                st.name + "-dh-jitter",
                DhCompat.dhMatrixHadOurJitter,
                "DH's own projection carries our jitter: " + p.dh);
            check(
                st.name + "-dh-own-taa-off",
                !Boolean.TRUE.equals(DhCompat.ownTaaEnabled()),
                "DH's own anti-aliasing while our jitter runs: " + DhCompat.ownTaaEnabled());
        }
        if ("dh-still".equals(st.scene)) {
            check(st.name, p.lod > 0 && p.lodMaxAbs < 0.05f && p.groundMaxAbs < 0.05f && p.skyMaxAbs < 0.05f, d);
        } else if ("dh-strafe".equals(st.scene)) {
            // Sideways motion: LODs move a little (far away), sky not at all, and at the render-distance edge
            // the LOD motion matches the vanilla ground's (same depth scale) - as sky it would be 0.
            boolean ok = p.lod > 0 && p.lodMaxAbs > 0.01f
                && p.skyMaxAbs < 0.05f
                && p.borderPairs >= 3
                && p.borderRatio > 0.4f
                && p.borderRatio < 2.5f;
            check(st.name, ok, d);
        } else if ("dh-turn".equals(st.scene)) {
            // Pure rotation: motion depends only on screen position, so LODs and vanilla ground (both spread
            // across the width) must move alike, in the same direction.
            float ratio = Math.abs(p.groundMeanX) > 1e-4f ? p.lodMeanX / p.groundMeanX : 0f;
            boolean ok = p.lod > 0 && p.ground > 0 && Math.abs(p.lodMeanX) > 0.2f && ratio > 0.6f && ratio < 1.6f;
            check(st.name, ok, d + String.format(Locale.ROOT, " lod/ground meanX ratio=%.3f", ratio));
        }
    }

    private long stageClockNs;

    private long stageClock() {
        if (stageClockNs == 0) stageClockNs = System.nanoTime();
        return stageClockNs;
    }

    private void readOwnShaderOptions(Minecraft mc) {
        try {
            Properties cfg = new Properties();
            try (java.io.FileInputStream in = new java.io.FileInputStream(
                new File(mc.mcDataDir, "config/shaders.properties"))) {
                cfg.load(in);
            }
            String pack = cfg.getProperty("shaderPack", "");
            shaderOptionsFile = new File(mc.mcDataDir, "shaderpacks/" + pack + ".txt");
            ownShaderOptions = new Properties();
            if (shaderOptionsFile.isFile()) {
                try (java.io.FileInputStream in = new java.io.FileInputStream(shaderOptionsFile)) {
                    ownShaderOptions.load(in);
                }
            }
            log("own shader options: pack=" + pack + " " + ownShaderOptions);
        } catch (Exception e) {
            log("could not read own shader options: " + e);
        }
    }

    /** Applies a profile line from the pack's shaders.properties ("ULTRA"), or the player's own options. */
    private void applyShaderProfile(Minecraft mc, String profile) throws Exception {
        Properties opts = new Properties();
        if ("RESTORE".equals(profile)) {
            if (ownShaderOptions == null) return;
            for (String k : ownShaderOptions.stringPropertyNames())
                opts.setProperty(k, ownShaderOptions.getProperty(k));
        } else {
            String pack = shaderOptionsFile.getName()
                .replaceAll("\\.txt$", "");
            File props = new File(mc.mcDataDir, "shaderpacks/" + pack + "/shaders/shaders.properties");
            String line = null;
            for (String l : java.nio.file.Files.readAllLines(props.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                if (l.trim()
                    .startsWith("profile." + profile)) {
                    line = l.trim();
                    break;
                }
            }
            if (line == null) throw new IllegalStateException("profile " + profile + " not found in " + props);
            for (String tok : line.substring(line.indexOf('=') + 1)
                .trim()
                .split("\\s+")) {
                int eq = tok.indexOf('=');
                if (eq > 0) opts.setProperty(tok.substring(0, eq), tok.substring(eq + 1));
            }
        }
        Class<?> iris = Class.forName("net.coderbot.iris.Iris");
        iris.getMethod("queueShaderPackOptionsFromProperties", Properties.class)
            .invoke(null, opts);
        iris.getMethod("reload")
            .invoke(null);
        profileChanged = !"RESTORE".equals(profile);
        log("shader profile -> " + profile + " " + opts);
    }

    private static void setRenderDistance(Minecraft mc, int chunks) {
        if (mc.gameSettings.renderDistanceChunks == chunks) return;
        mc.gameSettings.renderDistanceChunks = chunks;
        mc.renderGlobal.loadRenderers();
    }

    private void endStage(Minecraft mc, Stage st) {
        double secs = (System.nanoTime() - measureStartNs) / 1e9;
        double fps = frames / secs;
        long upscaled = RenderScale.upscaledFrames - upscaledAtStart;
        long gs = RenderScale.gpuSamples - gpuSamplesAtStart, cs = RenderScale.cpuSamples - cpuSamplesAtStart;
        double gpuMs = gs > 0 ? (RenderScale.gpuNsTotal - gpuAtStart) / 1e6 / gs : -1;
        double cpuMs = cs > 0 ? (RenderScale.cpuNsTotal - cpuAtStart) / 1e6 / cs : -1;
        String size = mc.displayWidth + "x" + mc.displayHeight;
        String detail = String.format(
            Locale.ROOT,
            "worldGpuMs=%.2f worldCpuMs=%.2f fps=%.1f frames=%d menuFrames=%d secs=%.1f display=%s upscaled=%d small=%dx%d cfgScale=%d rd=%d",
            gpuMs,
            cpuMs,
            fps,
            frames,
            screenFrames,
            secs,
            size,
            upscaled,
            RenderScale.lastScaledW,
            RenderScale.lastScaledH,
            UpscaleConfig.renderScale,
            mc.gameSettings.renderDistanceChunks);
        if (st.name.startsWith("motion") || isDhMotion(st)) checkMotion(st);
        if (st.name.equals("warn-nofile")) {
            check(
                "warn-nofile-fallback",
                !dev.whalestorm.nhupscale.bridge.Dlss.active() && RenderScale.dlssFrames - dlssAtStart == 0,
                "DLSS active=" + dev.whalestorm.nhupscale.bridge.Dlss.active()
                    + " status="
                    + dev.whalestorm.nhupscale.bridge.Dlss.status
                    + " (expected: off, FSR 1 fallback)");
        }
        if (st.up == DLS && !st.name.equals("warn-nofile")) {
            long d = RenderScale.dlssFrames - dlssAtStart;
            check(
                st.name + "-dlss",
                !dev.whalestorm.nhupscale.bridge.Dlss.failed() && d > 0 && d >= frames - 2,
                "dlssFrames=" + d + " frames=" + frames + " status=" + dev.whalestorm.nhupscale.bridge.Dlss.status);
        }
        if (st.name.startsWith("bridge")) {
            long bridged = dev.whalestorm.nhupscale.bridge.VulkanBridge.bridgedFrames - bridgedAtStart;
            check(
                st.name + "-bridge",
                !dev.whalestorm.nhupscale.bridge.VulkanBridge.failed() && bridged >= frames - 2 && bridged > 0,
                "bridgedFrames=" + bridged
                    + " frames="
                    + frames
                    + " nativeFrames="
                    + dev.whalestorm.nhupscale.bridge.VulkanBridge.nativeFrames()
                    + " status="
                    + dev.whalestorm.nhupscale.bridge.VulkanBridge.status);
        }
        if (st.name.equals("p5-tp")) {
            int r = FrameState.resetCount - resetsAtStageStart;
            check(st.name + "-reset", r >= 1, "history resets during the teleport stage=" + r);
        }
        if (st.scale != 100) {
            int expW = (mc.displayWidth * st.scale + 99) / 100, expH = (mc.displayHeight * st.scale + 99) / 100;
            if (st.up == DLS && st.scale < 100) {
                long o = dev.whalestorm.nhupscale.bridge.Dlss
                    .optimalSize(mc, mc.displayWidth, mc.displayHeight, st.scale);
                if (o > 0) {
                    expW = (int) (o >>> 32);
                    expH = (int) (o & 0xffffffffL);
                }
            }
            boolean ok = UpscaleConfig.renderScale == st.scale && upscaled > 0
                && upscaled >= frames - 2
                && RenderScale.lastScaledW == expW
                && RenderScale.lastScaledH == expH;
            check(st.name, ok, detail + " expectedSmall=" + expW + "x" + expH);
        } else {
            check(st.name, upscaled == 0, detail);
        }
        table.append(
            String.format(
                Locale.ROOT,
                "%s gpu=%.2fms cpu=%.2fms fps=%.1f %s bias=%.2f | ",
                st.name,
                gpuMs,
                cpuMs,
                fps,
                size,
                MipBias.current));
        lastMeasured = st;
        pendingShotName = st.name;
        wantShot = true; // taken on a later render tick, with the HUD drawn and no menu open
    }

    private final Map<String, Double> sharpStats = new HashMap<>();

    /** Mean squared Laplacian of luminance over the lower middle (ground), a texture-detail measure. */
    private static double sharpness(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        double sum = 0;
        long n = 0;
        for (int y = (int) (h * 0.55); y < (int) (h * 0.80); y += 2) {
            for (int x = (int) (w * 0.25); x < (int) (w * 0.60); x += 2) {
                double c = lum(img.getRGB(x, y)) * 4 - lum(img.getRGB(x - 1, y))
                    - lum(img.getRGB(x + 1, y))
                    - lum(img.getRGB(x, y - 1))
                    - lum(img.getRGB(x, y + 1));
                sum += c * c;
                n++;
            }
        }
        return n == 0 ? 0 : sum / n;
    }

    private static double lum(int rgb) {
        return 0.2126 * ((rgb >> 16) & 255) + 0.7152 * ((rgb >> 8) & 255) + 0.0722 * (rgb & 255);
    }

    /** Brightness and dark-pixel share of the world area of the stage screenshot, vs. its reference. */
    private void compareImage(Stage st) {
        try {
            File f = new File(Minecraft.getMinecraft().mcDataDir, "screenshots/nhupscale-" + st.name + ".png");
            BufferedImage img = ImageIO.read(f);
            if (img == null) {
                check("image-" + st.name, false, "screenshot unreadable: " + f);
                return;
            }
            int w = img.getWidth(), h = img.getHeight();
            if (st.name.startsWith("bridge")) {
                // Pixels read inside the bridge, before the HUD and any menu draw (menus darken screenshots).
                int mag = dev.whalestorm.nhupscale.bridge.VulkanBridge.probeRight;
                int world = dev.whalestorm.nhupscale.bridge.VulkanBridge.probeLeft;
                int mr = (mag >> 16) & 255, mg = (mag >> 8) & 255, mb = mag & 255;
                int wr = (world >> 16) & 255, wg = (world >> 8) & 255, wb = world & 255;
                boolean magenta = mag >= 0 && mr > 230 && mg < 25 && mb > 230;
                boolean worldNotMagenta = world >= 0 && !(wr > 230 && wg < 25 && wb > 230);
                check(
                    "image-" + st.name,
                    magenta && worldNotMagenta,
                    String.format(
                        Locale.ROOT,
                        "boxRight=#%06X boxLeft=#%06X (want magenta / world, read before HUD)",
                        mag,
                        world));
                return;
            }
            long n = 0, dark = 0;
            double sum = 0;
            for (int y = (int) (h * 0.20); y < (int) (h * 0.70); y += 4) {
                for (int x = (int) (w * 0.15); x < (int) (w * 0.80); x += 4) {
                    int rgb = img.getRGB(x, y);
                    double lum = 0.2126 * ((rgb >> 16) & 255) + 0.7152 * ((rgb >> 8) & 255) + 0.0722 * (rgb & 255);
                    sum += lum;
                    if (lum < 20) dark++;
                    n++;
                }
            }
            double mean = sum / n, darkFrac = (double) dark / n;
            double sharp = sharpness(img);
            sharpStats.put(st.name, sharp);
            log(String.format(Locale.ROOT, "SHARPNESS %s %.2f (mip bias %.2f)", st.name, sharp, MipBias.current));
            if (st.name.equals("p5-sharp-native2") && sharpStats.containsKey("p5-sharp-native")) {
                double a = sharpStats.get("p5-sharp-native");
                log(
                    String.format(
                        Locale.ROOT,
                        "SHARPNESS native repeatability %.2f vs %.2f (%.1f%%)",
                        sharp,
                        a,
                        100 * Math.abs(sharp - a) / Math.max(1e-6, a)));
            }
            if (st.name.equals("p5-sharp-bias") && sharpStats.containsKey("p5-sharp-nobias")) {
                double nb = sharpStats.get("p5-sharp-nobias");
                check(
                    "p5-mipbias-sharper",
                    sharp > nb * 1.02,
                    String.format(
                        Locale.ROOT,
                        "bias=%.2f nobias=%.2f native=%.2f",
                        sharp,
                        nb,
                        sharpStats.getOrDefault("p5-sharp-native", -1.0)));
            }
            imageStats.put(st.name, new double[] { mean, darkFrac });
            String d = String.format(Locale.ROOT, "meanLum=%.1f dark=%.3f", mean, darkFrac);
            if (st.compareTo == null || !imageStats.containsKey(st.compareTo)) {
                log("IMAGE " + st.name + " " + d + " (reference)");
                return;
            }
            double[] ref = imageStats.get(st.compareTo);
            double ratio = mean / Math.max(1, ref[0]);
            boolean ok = Math.abs(darkFrac - ref[1]) <= 0.12 && ratio >= 0.75 && ratio <= 1.33;
            check(
                "image-" + st.name,
                ok,
                d + String.format(
                    Locale.ROOT,
                    " vs %s meanLum=%.1f dark=%.3f ratio=%.2f",
                    st.compareTo,
                    ref[0],
                    ref[1],
                    ratio));
        } catch (Throwable t) {
            check("image-" + st.name, false, t.toString());
        }
    }

    private void finish(Minecraft mc) {
        if (finished) return;
        finished = true;
        try {
            if (shadersOff) {
                Class.forName("net.coderbot.iris.Iris")
                    .getMethod("toggleShaders", Minecraft.class, boolean.class)
                    .invoke(null, mc, true);
            }
        } catch (Throwable ignored) {}
        try {
            if (profileChanged) applyShaderProfile(mc, "RESTORE");
        } catch (Throwable t) {
            log("could not restore shader options: " + t);
        }
        UpscaleConfig.renderScale = 100;
        UpscaleConfig.debugBridge = false;
        UpscaleConfig.upscaler = FSR;
        if (savedQuality != null) {
            // Put the player's own settings back into the config file.
            UpscaleConfig.config()
                .get(UpscaleConfig.CAT_MAIN, "quality", "Native")
                .set(savedQuality);
            UpscaleConfig.config()
                .get(UpscaleConfig.CAT_MAIN, "upscaler", "FSR1")
                .set(savedUpscaler);
            UpscaleConfig.config()
                .save();
            UpscaleConfig.sync();
            log("restored settings: upscaler=" + savedUpscaler + " quality=" + savedQuality);
        }
        UpscaleConfig.dlssJitterSignX = 1f;
        UpscaleConfig.dlssJitterSignY = 1f;
        UpscaleConfig.mipBias = true;
        UpscaleConfig.jitter = false;
        UpscaleConfig.debugMotion = false;
        yawRate = 0;
        strafeSpeed = 0;
        try {
            dev.whalestorm.nhupscale.bridge.VulkanBridge.shutdown();
            log("bridge shut down cleanly");
        } catch (Throwable t) {
            log("bridge shutdown failed: " + t);
        }
        mc.gameSettings.enableVsync = savedVsync;
        mc.gameSettings.limitFramerate = savedFps;
        mc.gameSettings.pauseOnLostFocus = savedPause;
        if (savedRenderDistance > 0) mc.gameSettings.renderDistanceChunks = savedRenderDistance;
        log("TABLE " + table);
        log("SUMMARY pass=" + pass + " fail=" + fail + " RESULT=" + (fail == 0 ? "ALL-PASS" : "FAILURES"));
        mc.shutdown();
    }

    // ------------------------------------------------------------------ render tick: count frames, screenshots

    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent e) {
        if (e.phase == TickEvent.Phase.START && inWorld && !finished) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.thePlayer != null && (yawRate != 0 || strafeSpeed != 0)) {
                long now = System.nanoTime();
                double dt = (now - cameraClockNs) / 1e9;
                if (yawRate != 0) {
                    yaw += (float) (yawRate * Math.min(dt, 0.1) / 1.0);
                }
                cameraClockNs = now;
                mc.thePlayer.rotationYaw = mc.thePlayer.prevRotationYaw = yaw;
                mc.thePlayer.rotationPitch = mc.thePlayer.prevRotationPitch = pitch;
                if (strafeSpeed != 0) {
                    // sideways relative to the view direction (yaw)
                    double r = Math.toRadians(yaw);
                    double sx = Math.cos(r), sz = Math.sin(r);
                    double t = (now - stageClock()) / 1e9;
                    double x = strafeX0 + sx * strafeSpeed * t, z = strafeZ0 + sz * strafeSpeed * t;
                    mc.thePlayer.setPosition(x, mc.thePlayer.posY, z);
                    mc.thePlayer.lastTickPosX = mc.thePlayer.prevPosX = x;
                    mc.thePlayer.lastTickPosZ = mc.thePlayer.prevPosZ = z;
                    mc.thePlayer.lastTickPosY = mc.thePlayer.prevPosY = mc.thePlayer.posY;
                }
            }
            return;
        }
        if (e.phase != TickEvent.Phase.END || !inWorld) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (measuring) {
            frames++;
            if (mc.currentScreen != null) screenFrames++;
        }
        if (!wantShot) return;
        if (mc.currentScreen != null && ++shotWait < 200) return;
        wantShot = false;
        shotWait = 0;
        try {
            ScreenShotHelper.saveScreenshot(
                mc.mcDataDir,
                "nhupscale-" + pendingShotName + ".png",
                mc.displayWidth,
                mc.displayHeight,
                mc.getFramebuffer());
            log("SHOT " + pendingShotName + " " + mc.displayWidth + "x" + mc.displayHeight);
        } catch (Throwable t) {
            check("screenshot-" + pendingShotName, false, t.toString());
        }
        shotDone = true;
    }
}
