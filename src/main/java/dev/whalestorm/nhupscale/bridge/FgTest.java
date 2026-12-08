package dev.whalestorm.nhupscale.bridge;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;

import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * Test-only driver for frame generation, armed by {@code <game>/nhupscale/fgtest.txt} (rename it away after a run).
 * Runs many configurations in ONE boot by switching settings at runtime. File format, one phase per line:
 * {@code name key=value ...}; keys: fg, gate, debugview, dynres, dyntarget, rd (render distance), spin (deg/s),
 * warm (s), secs (s), capture (true/false). A line {@code start=<seconds in world>} delays the first phase. After the
 * last phase the game quits (tests the clean exit). Results: {@code NHFG PHASE ...} lines in the log.
 */
public final class FgTest {

    private static boolean loaded, active;
    private static final List<Map<String, String>> phases = new ArrayList<>();
    private static int index = -1;
    private static long inWorldNs, phaseNs, sampleNs, lastNs;
    private static double startDelay = 90;
    private static long frames0, shown0;
    private static double presentMs;
    private static long presentN;
    private static boolean sampling, captured, quitting;
    private static float yaw;
    private static int menuFrames;
    /** Frame generation was asked for by the current phase (it may have switched itself off since). */
    private static boolean fgRequested;
    private static final List<Double> frameMs = new ArrayList<>();
    private static double gateBaseSum;

    private FgTest() {}

    /** While a test runs, phases read the native presentation timings (the 5 s stats line leaves them alone). */
    static boolean ownsTimings() {
        return active && !quitting && index >= 0;
    }

    /** Called every frame from FrameGen.beforeDisplayUpdate (render thread). */
    /** The test driver file was found (nhupscale/fgtest.txt): the present hook must run every frame. */
    static boolean armed() {
        if (!loaded) load(Minecraft.getMinecraft());
        return active;
    }

    public static void frame(Minecraft mc) {
        if (!loaded) load(mc);
        if (!active || quitting) return;
        long now = System.nanoTime();
        double dt = lastNs == 0 ? 0 : (now - lastNs) / 1e9;
        lastNs = now;
        if (mc.thePlayer == null || mc.theWorld == null) return;
        if (inWorldNs == 0) {
            inWorldNs = now;
            NHUpscale.LOG.info("NHFG TEST in world, {} phases, first in {} s", phases.size(), startDelay);
        }
        if (index < 0) {
            if ((now - inWorldNs) / 1e9 < startDelay) return;
            next(mc, now);
            return;
        }
        Map<String, String> p = phases.get(index);
        if (!sampling && mc.currentScreen != null) mc.displayGuiScreen(null);
        double spin = d(p, "spin", 0);
        if (spin != 0) {
            yaw += (float) (spin * dt);
            mc.thePlayer.rotationYaw = mc.thePlayer.prevRotationYaw = yaw;
            mc.thePlayer.rotationPitch = mc.thePlayer.prevRotationPitch = 5f;
        }
        double t = (now - phaseNs) / 1e9;
        if (!sampling && t >= d(p, "warm", 4)) {
            sampling = true;
            sampleNs = now;
            frames0 = FrameGen.realFrames();
            shown0 = FrameGen.shownFrames();
            presentMs = 0;
            presentN = 0;
            menuFrames = 0;
            frameMs.clear();
            gateBaseSum = 0;
            FrameGen.timings(); // reset the native accumulators
            if ("true".equals(p.get("trace"))) FrameGen.trace(true);
        }
        if (sampling) {
            presentMs += FrameGen.lastPresentCallMs;
            presentN++;
            if (mc.currentScreen != null) menuFrames++;
            if (dt > 0) frameMs.add(dt * 1000.0);
            gateBaseSum += FrameGen.gateBaseFps;
            double s = (now - sampleNs) / 1e9;
            if (!captured && "true".equals(p.get("capture")) && s >= 3) {
                captured = true;
                FrameGen.requestCapture(p.get("name"));
            }
            if (s >= d(p, "secs", 12)) {
                long real = FrameGen.realFrames() - frames0, shown = FrameGen.shownFrames() - shown0;
                String why = invalidReason(
                    menuFrames,
                    fgRequested,
                    FrameGen.status,
                    UpscaleConfig.fgGate,
                    FrameGen.gateIsOn(),
                    real / s,
                    shown / s);
                NHUpscale.LOG.info(
                    "NHFG PHASE {} valid={} why={} real={} shown={} p99FrameMs={} presentWaitMs={} menuFrames={} hotbarSlot={} renderDist={} dynres={} render={}x{} fg={} async={} gate={} gateOn={} mode={}",
                    p.get("name"),
                    why == null,
                    why == null ? "ok" : why,
                    String.format("%.1f", real / s),
                    String.format("%.1f", shown / s),
                    String.format("%.2f", p99()),
                    String.format("%.2f", presentN == 0 ? 0 : presentMs / presentN),
                    menuFrames,
                    mc.thePlayer.inventory.currentItem,
                    mc.gameSettings.renderDistanceChunks,
                    UpscaleConfig.dynamicResolution,
                    Dlss.lastCurW,
                    Dlss.lastCurH,
                    UpscaleConfig.frameGeneration,
                    UpscaleConfig.fgAsync,
                    UpscaleConfig.fgGate,
                    FrameGen.gateIsOn(),
                    FrameGen.status);
                NHUpscale.LOG.info(
                    "NHFG PHASE-DETAIL {} vsync={} mode={} threaded={} depth={} compute={} gateBaseFps={} timings=[{}]",
                    p.get("name"),
                    mc.gameSettings.enableVsync,
                    UpscaleConfig.presentMode,
                    UpscaleConfig.fgThreaded,
                    UpscaleConfig.fgQueueDepth,
                    UpscaleConfig.fgComputeQueue,
                    String.format("%.1f", presentN == 0 ? 0 : gateBaseSum / presentN),
                    FrameGen.timings());
                if ("true".equals(p.get("trace"))) {
                    try {
                        File out = new File(mc.mcDataDir, "logs/nhfg-trace-" + p.get("name") + ".csv");
                        Files.write(
                            out.toPath(),
                            FrameGen.trace(false)
                                .getBytes("UTF-8"));
                        NHUpscale.LOG.info("NHFG trace written to {}", out);
                    } catch (Exception e) {
                        NHUpscale.LOG.warn("NHFG trace not written", e);
                    }
                }
                next(mc, now);
            }
        }
    }

    private static void next(Minecraft mc, long now) {
        index++;
        sampling = false;
        captured = false;
        phaseNs = now;
        if (index >= phases.size()) {
            NHUpscale.LOG.info("NHFG TEST DONE - quitting");
            quitting = true;
            mc.shutdown();
            return;
        }
        Map<String, String> p = phases.get(index);
        UpscaleConfig.frameGeneration = b(p, "fg", UpscaleConfig.frameGeneration);
        fgRequested = UpscaleConfig.frameGeneration;
        UpscaleConfig.fgGate = b(p, "gate", UpscaleConfig.fgGate);
        UpscaleConfig.fgDebugView = b(p, "debugview", false);
        UpscaleConfig.dynamicResolution = b(p, "dynres", false);
        if (p.containsKey("dyntarget")) UpscaleConfig.dynTargetFps = (int) d(p, "dyntarget", 60);
        UpscaleConfig.fgAsync = b(p, "async", true);
        UpscaleConfig.fgEarlyFlush = b(p, "flush", true);
        UpscaleConfig.fgOnlyGenerated = b(p, "onlygen", false);
        UpscaleConfig.fgImages = (int) d(p, "images", 0);
        UpscaleConfig.fgThreaded = b(p, "threaded", true);
        UpscaleConfig.fgQueueDepth = (int) d(p, "depth", 0);
        UpscaleConfig.fgComputeQueue = b(p, "compute", false);
        UpscaleConfig.fgPopup = b(p, "popup", false);
        if (p.containsKey("upscaler")) UpscaleConfig.upscaler = UpscaleConfig.Upscaler.valueOf(p.get("upscaler"));
        UpscaleConfig.presentMode = (int) d(p, "mode", 0);
        UpscaleConfig.fgPaceSafetyMs = (float) d(p, "pace", 0.1);
        UpscaleConfig.fgPaceVariance = (float) d(p, "var", 0.1);
        if (p.containsKey("maxfps")) mc.gameSettings.limitFramerate = (int) d(p, "maxfps", 260);
        if (p.containsKey("vsync")) {
            boolean v = b(p, "vsync", true);
            mc.gameSettings.enableVsync = v;
            try {
                org.lwjgl.opengl.Display.setVSyncEnabled(v);
            } catch (Throwable t) {
                NHUpscale.LOG.warn("NHFG TEST: cannot set vsync", t);
            }
        }
        int rd = (int) d(p, "rd", mc.gameSettings.renderDistanceChunks);
        if (rd != mc.gameSettings.renderDistanceChunks) {
            mc.gameSettings.renderDistanceChunks = rd;
            mc.renderGlobal.loadRenderers();
        }
        if (p.containsKey("time")) {
            try {
                net.minecraft.server.MinecraftServer.getServer().worldServers[0]
                    .setWorldTime((long) d(p, "time", 6000));
            } catch (Throwable t) {
                NHUpscale.LOG.warn("NHFG TEST: cannot set time", t);
            }
        }
        if (p.containsKey("pack")) {
            try {
                Class<?> iris = Class.forName("net.coderbot.iris.Iris");
                Object cfg = iris.getMethod("getIrisConfig")
                    .invoke(null);
                String name = p.get("pack")
                    .replace('|', ' ');
                cfg.getClass()
                    .getMethod("setShaderPackName", String.class)
                    .invoke(cfg, name);
                iris.getMethod("reload")
                    .invoke(null);
                NHUpscale.LOG.info("NHFG TEST: shader pack {}", name);
            } catch (Throwable t) {
                NHUpscale.LOG.warn("NHFG TEST: cannot switch shader pack", t);
            }
        }
        if (p.containsKey("shaders")) {
            try {
                Class.forName("net.coderbot.iris.Iris")
                    .getMethod("toggleShaders", Minecraft.class, boolean.class)
                    .invoke(null, mc, b(p, "shaders", true));
                NHUpscale.LOG.info("NHFG TEST: shaders {}", b(p, "shaders", true));
            } catch (Throwable t) {
                NHUpscale.LOG.warn("NHFG TEST: cannot toggle shaders", t);
            }
        }
        if (p.containsKey("shaderopts")) {
            try {
                java.util.Properties o = new java.util.Properties();
                for (String kv : p.get("shaderopts")
                    .split(",")) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) o.setProperty(kv.substring(0, eq), kv.substring(eq + 1));
                }
                Class<?> iris = Class.forName("net.coderbot.iris.Iris");
                iris.getMethod("queueShaderPackOptionsFromProperties", java.util.Properties.class)
                    .invoke(null, o);
                iris.getMethod("reload")
                    .invoke(null);
                NHUpscale.LOG.info("NHFG TEST: shader options {}", o);
            } catch (Throwable t) {
                NHUpscale.LOG.warn("NHFG TEST: cannot set shader options", t);
            }
        }
        if (mc.currentScreen != null) mc.displayGuiScreen(null);
        yaw = mc.thePlayer.rotationYaw;
        NHUpscale.LOG.info("NHFG PHASE START {} {}", p.get("name"), p);
    }

    private static void load(Minecraft mc) {
        loaded = true;
        File f = new File(mc.mcDataDir, "nhupscale/fgtest.txt");
        if (!f.isFile()) return;
        try {
            for (String line : Files.readAllLines(f.toPath())) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("start=")) {
                    startDelay = Double.parseDouble(line.substring(6));
                    continue;
                }
                String[] parts = line.split("\\s+");
                Map<String, String> m = new HashMap<>();
                m.put("name", parts[0]);
                for (int i = 1; i < parts.length; i++) {
                    int eq = parts[i].indexOf('=');
                    if (eq > 0) m.put(parts[i].substring(0, eq), parts[i].substring(eq + 1));
                }
                phases.add(m);
            }
            active = !phases.isEmpty();
            NHUpscale.LOG.info("NHFG TEST armed by {}: {} phases", f, phases.size());
        } catch (Exception e) {
            NHUpscale.LOG.error("NHFG TEST: cannot read {}", f, e);
        }
    }

    /**
     * Why a phase's numbers do not measure what it asked for, or null when they do. External testers (fgperf b2) read
     * "valid=true fg=true" on a phase whose presenter had FAILED (CreateWindowEx), shown == real: a menu was the only
     * thing that made a phase invalid. Now also: frame generation asked for but the presenter FAILED, off while the
     * gate is open, or not generating (shown/real below 1.5 with the gate open). Gate closed = OpenGL presents by
     * design: valid.
     */
    static String invalidReason(int menuFrames, boolean fgRequested, String status, boolean gateEnabled, boolean gateOn,
        double realFps, double shownFps) {
        if (menuFrames > 0) return "menu open for " + menuFrames + " frames";
        if (!fgRequested) return null;
        String st = status == null ? "" : status;
        if (st.startsWith("FAILED")) return "frame generation " + st;
        boolean shouldGenerate = !gateEnabled || gateOn;
        if (!shouldGenerate) return null;
        if (st.isEmpty() || st.equals("off")) return "frame generation requested but the presenter is off";
        if (realFps > 0 && shownFps / realFps < 1.5) return String
            .format("frame generation requested, gate open, but not generating (shown/real %.2f)", shownFps / realFps);
        return null;
    }

    private static double p99() {
        if (frameMs.isEmpty()) return 0;
        List<Double> c = new ArrayList<>(frameMs);
        java.util.Collections.sort(c);
        return c.get(Math.min(c.size() - 1, (int) Math.ceil(c.size() * 0.99) - 1));
    }

    private static double d(Map<String, String> p, String k, double def) {
        String v = p.get(k);
        return v == null ? def : Double.parseDouble(v);
    }

    private static boolean b(Map<String, String> p, String k, boolean def) {
        String v = p.get(k);
        return v == null ? def : Boolean.parseBoolean(v);
    }
}
