package dev.whalestorm.nhupscale.settings;

import java.lang.reflect.Method;
import java.util.Locale;

import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.RenderScale;
import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * Optional top-left text (UpscaleConfig.perfOverlay): FPS, average frame time, and the 3 slowest GPU passes from
 * frameprobe when it runs. Lines are rebuilt twice a second; when off, the two handlers return at once.
 */
public final class PerfOverlay {

    private static long windowStart, frames, lastNs;
    private static double msSum;
    private static String line1 = "", line2 = "";
    private static Method probeTop;
    private static boolean probeLooked;
    private static long gpuNsAt, gpuSamplesAt;

    private PerfOverlay() {}

    private static PerfOverlay instance;
    private static boolean registered;

    /** Creates the handler; it is registered only while the overlay is shown (see {@link #refresh}). */
    public static void register() {
        if (instance == null) instance = new PerfOverlay();
        refresh();
    }

    /**
     * Registers the two handlers while the overlay is on (setting + feature switch), unregisters them otherwise, so
     * an overlay that is off costs no event call at all. Client thread; called after every settings change.
     */
    public static void refresh() {
        if (instance == null) return;
        boolean want = UpscaleConfig.perfOverlay && dev.whalestorm.nhupscale.Features.perfOverlay;
        if (want == registered) return;
        if (want) {
            MinecraftForge.EVENT_BUS.register(instance);
            FMLCommonHandler.instance()
                .bus()
                .register(instance);
        } else {
            MinecraftForge.EVENT_BUS.unregister(instance);
            FMLCommonHandler.instance()
                .bus()
                .unregister(instance);
            lastNs = 0;
            windowStart = 0;
            frames = 0;
            msSum = 0;
            line1 = "";
            line2 = "";
        }
        registered = want;
    }

    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent e) {
        if (e.phase != TickEvent.Phase.START) return;
        if (!UpscaleConfig.perfOverlay || !dev.whalestorm.nhupscale.Features.perfOverlay) {
            lastNs = 0;
            return;
        }
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.PERF_OVERLAY]++;
        dev.whalestorm.nhupscale.perf.DhTimer.frame();
        long now = System.nanoTime();
        if (lastNs != 0) {
            msSum += (now - lastNs) / 1e6;
            frames++;
        }
        lastNs = now;
        if (windowStart == 0) windowStart = now;
        if (now - windowStart >= 500_000_000L && frames > 0) {
            double avg = msSum / frames;
            line1 = String.format(Locale.ROOT, "%.0f FPS  %.1f ms", 1000.0 / avg, avg);
            String pass = passLine();
            if (!pass.isEmpty()) line1 += "  " + pass;
            line2 = gpuLine();
            windowStart = now;
            frames = 0;
            msSum = 0;
        }
    }

    @SubscribeEvent
    public void onText(RenderGameOverlayEvent.Text e) {
        if (!UpscaleConfig.perfOverlay || !dev.whalestorm.nhupscale.Features.perfOverlay || line1.isEmpty()) return;
        e.left.add(0, "§e" + line1);
        if (!line2.isEmpty()) e.left.add(1, "§7" + line2);
    }

    /** Distant Horizons GPU ms (own timestamps) and PhotonicsNH's world / screen pass ms (its own timer). */
    private static String passLine() {
        StringBuilder sb = new StringBuilder();
        double dh = dev.whalestorm.nhupscale.perf.DhTimer.takeAverageMs();
        if (dh >= 0) sb.append(String.format(Locale.ROOT, "DH %.1f", dh));
        double[] ph = dev.whalestorm.nhupscale.perf.PhotonicsStats.worldScreen();
        if (ph != null) {
            if (sb.length() > 0) sb.append("  ");
            sb.append("Photonics");
            if (!Double.isNaN(ph[0])) sb.append(String.format(Locale.ROOT, " world %.1f", ph[0]));
            if (!Double.isNaN(ph[1])) sb.append(String.format(Locale.ROOT, " screen %.1f", ph[1]));
        }
        if (sb.length() > 0) sb.append(" ms");
        return sb.toString();
    }

    /** frameprobe's top GPU passes if it offers them, else NH Upscale's own world+upscale GPU time. */
    private static String gpuLine() {
        if (!probeLooked) {
            probeLooked = true;
            Class<?> c = PerfPlusPage.probeClass();
            if (c != null) {
                try {
                    probeTop = c.getMethod("overlayTopGpu");
                    NHUpscale.LOG.info("Overlay: GPU passes from {}", c.getName());
                } catch (Throwable ignored) {
                    probeTop = null;
                }
            }
        }
        if (probeTop != null) {
            try {
                Object s = probeTop.invoke(null);
                if (s != null && !s.toString()
                    .isEmpty()) return "GPU " + s;
            } catch (Throwable ignored) {
                // fall back below
            }
        }
        long n = RenderScale.gpuSamples - gpuSamplesAt;
        long ns = RenderScale.gpuNsTotal - gpuNsAt;
        gpuSamplesAt = RenderScale.gpuSamples;
        gpuNsAt = RenderScale.gpuNsTotal;
        if (n > 0) return String.format(Locale.ROOT, "GPU world+upscale %.1f ms", ns / 1e6 / n);
        return "";
    }
}
