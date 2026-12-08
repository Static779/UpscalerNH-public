package dev.whalestorm.nhupscale.perf;

import java.util.Locale;
import java.util.WeakHashMap;

import net.coderbot.iris.shadows.ShadowRenderingState;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.client.MinecraftForgeClient;

import com.gtnewhorizons.angelica.glsm.DisplayListManager;
import com.gtnewhorizons.angelica.glsm.GLSMAttribStack;
import com.gtnewhorizons.angelica.glsm.GLSMDraws;
import com.gtnewhorizons.angelica.glsm.GLSMTextures;
import com.gtnewhorizons.angelica.glsm.streaming.TessellatorStreamingDrawer;
import com.gtnewhorizons.angelica.rendering.tesr.ModelPartBatcher;
import com.gtnewhorizons.angelica.rendering.tesr.SectionBuiltBlockEntity;

import dev.whalestorm.nhupscale.NHUpscale;

/**
 * perf.tesrThrottle: "static" block-entity renderers that draw nothing (measured at the user's base: 1,104 Railcraft
 * multi-tank walls + 389 iron-tank walls whose renderer returns at once unless the block is the tank's master/valve)
 * still cost Angelica's per-entity dispatch every frame. A call that produced no GL work at all (no draw call, display
 * list, streamed draw, attrib push, texture bind, batched model part or batched template) marks that block entity
 * "empty"; it is then skipped until a re-check {@link PerfTweaks#tesrThrottleInterval} frames later (spread over
 * frames by position). Entities closer than {@link PerfTweaks#tesrThrottleDistance} and section-built ones are never
 * skipped. Visual risk: an entity that starts drawing (tank filled/formed) shows up at most one interval late.
 */
public final class TesrThrottle {

    private static final WeakHashMap<TileEntity, int[]> MEMO0 = new WeakHashMap<>(), MEMO1 = new WeakHashMap<>();
    private static int frame, pass;
    private static long sigBefore;
    private static boolean measuring;
    /** Counted by a mixin in TesrBatchRenderer.queue (batched templates draw later, so they count as work here). */
    public static long queued;
    // statistics
    public static long calls, skipped, empties, frames;
    private static long lastLog;

    private TesrThrottle() {}

    /** perf.tesrThrottle, and the master switch (off = pure Angelica path). */
    private static boolean enabled() {
        return PerfTweaks.tesrThrottle && dev.whalestorm.nhupscale.Features.master;
    }

    /** Mixin: CeleritasWorldRenderer.renderBlockEntities HEAD. */
    public static void beginPass() {
        pass = MinecraftForgeClient.getRenderPass();
        if (pass == 0) {
            frame++;
            frames++;
            if (enabled()) logStats();
            if (profile) logProfile();
            else if (!PROF.isEmpty()) PROF.clear();
        }
        if (!enabled() && (!MEMO0.isEmpty() || !MEMO1.isEmpty())) {
            MEMO0.clear();
            MEMO1.clear();
        }
    }

    private static long signature() {
        return GLSMDraws.drawCalls + DisplayListManager.listPlaybacks
            + TessellatorStreamingDrawer.streamDraws
            + GLSMAttribStack.attribPushes
            + GLSMTextures.texBindMisses
            + ModelPartBatcher.INSTANCE.statParts()
            + queued;
    }

    /** Test: per-class CPU time of block-entity dispatches (logged every 10 s as TESRPROFILE). */
    public static volatile boolean profile;
    private static long profT0;
    private static final java.util.HashMap<Class<?>, long[]> PROF = new java.util.HashMap<>();
    private static long profFrames0, lastProf;

    /** Mixin: dispatchTE HEAD. True = skip this block entity this frame. */
    public static boolean skip(TileEntity te) {
        if (profile) profT0 = System.nanoTime();
        measuring = false;
        if (!enabled() || te instanceof SectionBuiltBlockEntity
            || ShadowRenderingState.areShadowsCurrentlyBeingRendered()) return false;
        int d = PerfTweaks.tesrThrottleDistance;
        if (d > 0) {
            double dx = te.xCoord + 0.5 - TileEntityRendererDispatcher.staticPlayerX,
                dy = te.yCoord + 0.5 - TileEntityRendererDispatcher.staticPlayerY,
                dz = te.zCoord + 0.5 - TileEntityRendererDispatcher.staticPlayerZ;
            if (dx * dx + dy * dy + dz * dz < (double) d * d) return false;
        }
        calls++;
        WeakHashMap<TileEntity, int[]> memo = pass == 1 ? MEMO1 : MEMO0;
        int[] until = memo.get(te);
        if (until != null && frame < until[0]) {
            skipped++;
            return true;
        }
        measuring = true;
        sigBefore = signature();
        return false;
    }

    /** Mixin: dispatchTE RETURN. */
    public static void after(TileEntity te) {
        if (profile && profT0 != 0) {
            long[] a = PROF.get(te.getClass());
            if (a == null) PROF.put(te.getClass(), a = new long[2]);
            a[0] += System.nanoTime() - profT0;
            a[1]++;
            profT0 = 0;
        }
        if (!measuring) return;
        measuring = false;
        WeakHashMap<TileEntity, int[]> memo = pass == 1 ? MEMO1 : MEMO0;
        if (signature() == sigBefore) {
            int iv = Math.max(2, PerfTweaks.tesrThrottleInterval);
            // spread re-checks so they do not all land on the same frame
            int jitter = Math.floorMod(te.xCoord * 31 + te.yCoord * 17 + te.zCoord * 7, Math.max(1, iv / 2));
            int[] u = memo.get(te);
            if (u == null) memo.put(te, new int[] { frame + iv + jitter });
            else u[0] = frame + iv + jitter;
            empties++;
        } else {
            memo.remove(te);
        }
    }

    public static String status() {
        return String.format(
            Locale.ROOT,
            "TESRTHROTTLE on=%s dist=%d interval=%d frames=%d calls=%d skipped=%d empties=%d memo=%d/%d",
            PerfTweaks.tesrThrottle,
            PerfTweaks.tesrThrottleDistance,
            PerfTweaks.tesrThrottleInterval,
            frames,
            calls,
            skipped,
            empties,
            MEMO0.size(),
            MEMO1.size());
    }

    private static void logProfile() {
        long now = System.nanoTime();
        if (lastProf == 0) {
            lastProf = now;
            profFrames0 = frames;
            return;
        }
        if (now - lastProf < 10_000_000_000L) return;
        long n = Math.max(1, frames - profFrames0);
        java.util.List<java.util.Map.Entry<Class<?>, long[]>> es = new java.util.ArrayList<>(PROF.entrySet());
        es.sort((x, y) -> Long.compare(y.getValue()[0], x.getValue()[0]));
        StringBuilder sb = new StringBuilder();
        long total = 0, count = 0;
        for (java.util.Map.Entry<Class<?>, long[]> e : es) {
            total += e.getValue()[0];
            count += e.getValue()[1];
        }
        sb.append(
            String.format(
                Locale.ROOT,
                "TESRPROFILE frames=%d total %.3f ms/frame %.0f calls/frame |",
                n,
                total / 1e6 / n,
                count / (double) n));
        for (int i = 0; i < Math.min(12, es.size()); i++) {
            long[] v = es.get(i)
                .getValue();
            sb.append(
                String.format(
                    Locale.ROOT,
                    " %s %.3f ms %.0f calls;",
                    es.get(i)
                        .getKey()
                        .getSimpleName(),
                    v[0] / 1e6 / n,
                    v[1] / (double) n));
        }
        NHUpscale.LOG.info(sb.toString());
        PROF.clear();
        lastProf = now;
        profFrames0 = frames;
    }

    private static void logStats() {
        long now = System.nanoTime();
        if (now - lastLog < 10_000_000_000L) return;
        lastLog = now;
        NHUpscale.LOG.info("NH Upscale: {}", status());
    }
}
