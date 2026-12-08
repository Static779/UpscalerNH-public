package dev.whalestorm.nhupscale.fold;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.launchwrapper.Launch;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.common.MinecraftForge;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import dev.whalestorm.nhupscale.NHUpscale;

/**
 * Runtime side of the folded modules: the Chroma HUD font fix (an event handler, no mixin) and the one-line-per-module
 * status report, printed once a world has rendered for a few seconds. "active" means every mixin the module queued
 * was reported applied by Mixin (target classes are force-loaded first so the answer is final).
 */
public final class FoldRuntime {

    private static final FoldRuntime INSTANCE = new FoldRuntime();
    private static Method chromaRestore;
    private static long chromaCalls;
    private static String chromaReason;
    private int worldTicks;
    private boolean reported;

    private FoldRuntime() {}

    private static boolean initDone, chromaRegistered, reportRegistered;

    public static void init() {
        // Chroma HUD font fix (was chromahudfix 1.0.0)
        FoldModules.Module chroma = FoldModules.module("chromaHudFix");
        if (!FoldConfig.moduleChromaHudFix) {
            chroma.inactiveReason = "disabled in config/nhupscale.cfg (modules.chromaHudFix=false)";
        } else {
            try {
                chromaRestore = Class.forName("obs07.chroma.forge1710.TextAA")
                    .getDeclaredMethod("restore");
                chromaRestore.setAccessible(true);
            } catch (Throwable t) {
                chromaRestore = null;
                chroma.inactiveReason = "Chroma Patch not loaded (" + t + ")";
            }
        }
        chromaReason = chroma.inactiveReason;
        initDone = true;
        refresh();
    }

    /**
     * Handlers follow the feature switches: the Chroma restore handler only while chromaHudFix is on (and Chroma
     * Patch is there), the one-shot module report only until it has printed (and while NH Upscale is on). Client
     * thread.
     */
    public static void refresh() {
        if (!initDone) return;
        boolean chromaWant = chromaRestore != null && dev.whalestorm.nhupscale.Features.chromaHudFix;
        if (chromaWant != chromaRegistered) {
            if (chromaWant) MinecraftForge.EVENT_BUS.register(INSTANCE);
            else MinecraftForge.EVENT_BUS.unregister(INSTANCE);
            chromaRegistered = chromaWant;
        }
        boolean reportWant = !INSTANCE.reported && dev.whalestorm.nhupscale.Features.master;
        if (reportWant != reportRegistered) {
            if (reportWant) FMLCommonHandler.instance()
                .bus()
                .register(INSTANCE);
            else FMLCommonHandler.instance()
                .bus()
                .unregister(INSTANCE);
            reportRegistered = reportWant;
        }
    }

    /**
     * Chroma Patch 1.1.0 turns Angelica font antialiasing off at the start of each render tick and back on only in
     * RenderGameOverlayEvent.Pre(ALL), which with HUD caching fires only on cache-refresh frames. Restore the AA mode
     * at the end of the world pass (lowest priority), which runs every frame before the HUD.
     */
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void worldLast(RenderWorldLastEvent e) {
        if (chromaRestore == null || !dev.whalestorm.nhupscale.Features.chromaHudFix) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.CHROMA_HUD_FIX]++;
        try {
            chromaRestore.invoke(null);
            if (chromaCalls++ == 0) NHUpscale.LOG.info("NH Upscale module chromaHudFix: first restore done");
        } catch (Throwable t) {
            if (chromaCalls++ < 3)
                NHUpscale.LOG.info("NH Upscale module chromaHudFix: restore failed: {}", t.toString());
        }
    }

    @SubscribeEvent
    public void clientTick(TickEvent.ClientTickEvent e) {
        if (reported || e.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.theWorld == null || mc.thePlayer == null) return;
        if (++worldTicks < 100) return; // ~5 s in world: the shader pipeline exists
        reported = true;
        report();
        refresh(); // nothing left to do on the tick: unregister
    }

    /** One line per module. Public for test drivers. */
    public static void report() {
        List<String> lines = new ArrayList<>();
        synchronized (FoldModules.MODULES) {
            for (Map.Entry<String, FoldModules.Module> en : FoldModules.MODULES.entrySet()) {
                lines.add(status(en.getValue()));
            }
        }
        for (String l : lines) NHUpscale.LOG.info(l);
        NHUpscale.LOG.info(dev.whalestorm.nhupscale.Features.report());
    }

    private static String status(FoldModules.Module m) {
        if ("chromaHudFix".equals(m.name)) {
            if (chromaReason == null && !dev.whalestorm.nhupscale.Features.chromaHudFix)
                return "NH Upscale module chromaHudFix inactive (feature switch off: features.featureChromaHudFix / master)";
            return chromaReason == null
                ? "NH Upscale module chromaHudFix active (Chroma TextAA.restore after the world pass, " + chromaCalls
                    + " restores so far)"
                : "NH Upscale module chromaHudFix inactive (" + chromaReason + ")";
        }
        if (m.inactiveReason != null) return "NH Upscale module " + m.name + " inactive (" + m.inactiveReason + ")";
        for (String t : m.targets) {
            try {
                Class.forName(t, false, Launch.classLoader);
            } catch (Throwable ignored) {
                // reported below as not applied
            }
        }
        List<String> missing = new ArrayList<>(), ok = new ArrayList<>();
        for (String mixin : m.mixins) {
            Set<String> targets = FoldModules.APPLIED.get(mixin);
            if (targets == null || targets.isEmpty()) missing.add(mixin);
            else ok.add(mixin + "->" + shortNames(targets));
        }
        String extra = "";
        if ("holoFogFix".equals(m.name)) {
            // The late config has no plugin (no postApply record): the merged field is the proof of application.
            String f = holoField();
            if (f.startsWith("field "))
                return "NH Upscale module holoFogFix active (MixinHoloRenderer_Fog applied: " + f + ")";
            return "NH Upscale module holoFogFix inactive (" + f + ")";
        }
        if ("shadowThrottle".equals(m.name)) extra = ", shadowUpdateInterval=" + FoldConfig.shadowUpdateInterval
            + ", skipped="
            + ShadowThrottle.framesSkipped
            + ", rendered="
            + ShadowThrottle.framesRendered
            + ", forcedBySnap="
            + ShadowThrottle.framesForcedBySnap;
        if ("vrs".equals(m.name)) extra = ", enableVRS=" + FoldConfig.enableVRS;
        if ("dynresPinning".equals(m.name)) extra = ", pinTargets=" + FoldConfig.pinTargets;
        if ("photonicsHdrFix".equals(m.name)) extra = ", defineListsPatched=" + PhotonicsHdrFix.added
            + ", listsCopied="
            + PhotonicsHdrFix.copied
            + ", fallbackReloads="
            + PhotonicsHdrFix.fallbackReloads
            + ", reloadsSuppressed="
            + PhotonicsHdrFix.reloadsSuppressed
            + ", fallbacksRemembered="
            + PhotonicsHdrFix.fallbacksRemembered
            + ", fallbacksStored="
            + PhotonicsHdrFix.fallbacksStored
            + ", fallbacksCleared="
            + PhotonicsHdrFix.fallbacksCleared
            + ", idlePipelines="
            + PhotonicsHdrFix.idlePipelines
            + ", idleFrames="
            + PhotonicsHdrFix.idleFrames;
        if (missing.isEmpty()) return "NH Upscale module " + m.name + " active (applied " + ok + extra + ")";
        return "NH Upscale module " + m.name
            + " inactive (mixins NOT applied: "
            + missing
            + "; applied "
            + ok
            + extra
            + ")";
    }

    private static String shortNames(Set<String> targets) {
        List<String> s = new ArrayList<>();
        for (String t : targets) s.add(t.substring(t.lastIndexOf('.') + 1));
        return s.toString();
    }

    private static String holoField() {
        try {
            Class<?> c = Class.forName("net.dries007.holoInventory.client.Renderer", false, Launch.classLoader);
            Field f = c.getDeclaredField("holofogfix$fogWas");
            return "field " + f.getType() + " " + f.getName() + " present on " + c.getName();
        } catch (Throwable t) {
            return "holofogfix field NOT found: " + t;
        }
    }
}
