package dev.whalestorm.nhupscale.probe;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Per-section CPU/GPU frame profiler (folded in from frameprobe 1.0.0). All hooks run on the client thread; zero work
 * when enable=false.
 *
 * <p>
 * Fix over 1.0.0: methods wrapped from outside (Iris renderShadows, renderAll, ...) are timed on their OWN stack, not
 * on the profiler stack. renderShadows opens with profiler.endStartSection("iris_shadows"), which in 1.0.0 popped the
 * wrapper node instead of the caller's section whenever the wrapper was recorded (depth large enough): the probe stack
 * then stayed one level deeper than the real one every shadow frame, root.tick was never seen at depth 1 again and
 * recording stopped right after world load. Also, the stacks are re-synchronised at every "root" section.
 */
public final class Probe {

    public static final Logger LOG = LogManager.getLogger("FrameProbe");
    static final int MAXN = 2048, MAXQ = 256, RING = 8, MAXD = 64;

    // config
    public static boolean ENABLED, gpuWanted, csvAll, measure = true;
    static int depth = 3, gpuDepth = 2;
    static double spikeMs = 25, spikeMult = 2.5;
    private static boolean loaded;

    static final class Node {

        int id, depth;
        String name, path;
        boolean anchor;
        final HashMap<String, Node> kids = new HashMap<String, Node>();
        long cpu;
        boolean touched;
        float[] cs = new float[64], gs = new float[64];
        int ncs, ngs;
    }

    static final class Rec {

        long seq, startNs, totalNs, hookNs, hookCalls;
        int chunks, nt, nEv;
        final int[] ids = new int[MAXN];
        final long[] cpu = new long[MAXN], gpu = new long[MAXN];
        final int[] evNode = new int[MAXQ], evPair = new int[MAXQ];
        final long[] ts = new long[MAXQ];
        boolean pending;
    }

    // state
    private static final Node ROOT = new Node();
    private static final ArrayList<Node> all = new ArrayList<Node>();
    private static final Node[] stack = new Node[MAXD];
    private static final long[] startNs = new long[MAXD];
    private static final int[] gev = new int[MAXD];
    private static final long[] gevSeq = new long[MAXD];
    private static final Node[] touched = new Node[MAXN];
    private static int nt, sp, overflow;
    // wrapped foreign methods: their own stack (null node = not recorded)
    private static final Node[] wNode = new Node[MAXD];
    private static final String[] wName = new String[MAXD];
    private static final long[] wStart = new long[MAXD], wGevSeq = new long[MAXD];
    private static final int[] wGev = new int[MAXD];
    private static int wsp;
    private static long resyncs, totalResyncs;
    private static Thread client;
    private static final Rec[] ring = new Rec[RING];
    private static int cur = 0, oldest = 0;
    private static long seq = 0, frameStart = 0;
    public static volatile int chunkUpdates;
    private static long hookNs, hookCalls;
    private static boolean gpuOn, gpuTried;
    private static double epochOffsetMs;

    // stats
    private static float[] totals = new float[1024];
    private static int nTotals;
    private static final float[] win = new float[240];
    private static int winN, winPos;
    private static double median = 0;
    private static int sinceMed;
    private static long lastSummary;
    private static double hookMsSum;
    private static long hookCallSum, summaryFrames;

    private static synchronized void load() {
        if (loaded) return;
        loaded = true;
        File f = new File("config", "frameprobe.cfg");
        Properties p = new Properties();
        if (f.isFile()) {
            try (InputStream in = new FileInputStream(f)) {
                p.load(in);
            } catch (IOException e) {
                LOG.warn("cannot read " + f, e);
            }
        } else {
            try {
                f.getParentFile()
                    .mkdirs();
                try (PrintWriter w = new PrintWriter(new OutputStreamWriter(new FileOutputStream(f), "UTF-8"))) {
                    w.println(
                        "# FrameProbe. enable=false makes every hook an immediate return (no queries, no recording).");
                    w.println("enable=true");
                    w.println("# Max section depth recorded; root=0, root.gameRenderer.level.terrain=3");
                    w.println("depth=3");
                    w.println("# GPU timestamp queries (ARB_timer_query), only sections with depth <= gpuDepth");
                    w.println("gpu=true");
                    w.println("gpuDepth=2");
                    w.println("# Spike = frame above max(spikeMs, spikeMult * rolling median)");
                    w.println("spikeMs=25");
                    w.println("spikeMult=2.5");
                    w.println(
                        "# Write every frame to logs/frameprobe/<timestamp>.csv (large). spikes.csv is always written.");
                    w.println("csvAll=false");
                    w.println(
                        "# Time spent inside the hooks, reported as FPROBE OVERHEAD (costs two nanoTime per hook)");
                    w.println("overhead=true");
                }
            } catch (IOException e) {
                LOG.warn("cannot write default cfg", e);
            }
        }
        ENABLED = bool(p, "enable", true);
        gpuWanted = bool(p, "gpu", true);
        csvAll = bool(p, "csvAll", false);
        measure = bool(p, "overhead", true);
        depth = Math.max(0, Math.min(MAXD - 2, (int) num(p, "depth", 3)));
        gpuDepth = Math.max(0, Math.min(depth, (int) num(p, "gpuDepth", 2)));
        spikeMs = num(p, "spikeMs", 25);
        spikeMult = num(p, "spikeMult", 2.5);
        wanted = ENABLED;
        hot = ENABLED;
        if (!ENABLED) {
            LOG.info("FPROBE disabled by config (hooks are no-ops)");
            return;
        }
        initRuntime();
        LOG.info(
            "FPROBE enabled depth=" + depth
                + " gpu="
                + gpuWanted
                + " gpuDepth="
                + gpuDepth
                + " spikeMs="
                + spikeMs
                + " csvAll="
                + csvAll);
    }

    private static boolean runtimeReady;
    private static volatile boolean wanted;

    private static void initRuntime() {
        if (runtimeReady) return;
        runtimeReady = true;
        epochOffsetMs = System.currentTimeMillis() - System.nanoTime() / 1e6;
        for (int i = 0; i < RING; i++) ring[i] = new Rec();
        try {
            GcWatch.install();
        } catch (Throwable t) {
            LOG.warn("GC watch unavailable: " + t);
        }
    }

    /**
     * Switch recording on/off at runtime (settings screen). Takes effect at the next frame start ("root"), with a
     * clean stack, so no section is left half-open. Does not write frameprobe.cfg; the caller does.
     */
    public static void setEnabled(boolean on) {
        if (!loaded) load();
        wanted = on;
        hot = on || ENABLED;
        LOG.info("FPROBE " + (on ? "enable" : "disable") + " requested (applies at the next frame)");
    }

    /** Feature switch off (Features): recording stops at once, GC listener removed; frameprobe.cfg is untouched. */
    private static volatile boolean suspended;

    public static void suspend() {
        if (!loaded) load();
        suspended = true;
        ENABLED = false;
        sp = 0;
        wsp = 0;
        overflow = 0;
        try {
            GcWatch.uninstall();
        } catch (Throwable t) {
            LOG.warn("GC watch uninstall failed: " + t);
        }
        LOG.info("FPROBE suspended (NH Upscale feature switch off): hooks are no-ops");
    }

    /** Feature switch on again: the frameprobe.cfg / Performance+ choice applies at the next frame start. */
    public static void resume() {
        if (!suspended) return;
        suspended = false;
        LOG.info("FPROBE resumed (recording " + (wanted ? "on" : "off") + " per frameprobe.cfg, from the next frame)");
    }

    private static void applyWanted() {
        boolean on = wanted;
        if (on == ENABLED) return;
        if (!on) {
            try {
                GcWatch.uninstall(); // recording off: no GC notification work either
            } catch (Throwable t) {
                LOG.warn("GC watch uninstall failed: " + t);
            }
        }
        if (on) {
            initRuntime();
            try {
                GcWatch.install();
            } catch (Throwable t) {
                LOG.warn("GC watch unavailable: " + t);
            }
            sp = 0;
            overflow = 0;
            nt = 0;
            client = null;
            frameStart = 0;
            for (int i = 0; i < RING; i++) {
                ring[i].pending = false;
                ring[i].nEv = 0;
            }
            cur = 0;
            oldest = 0;
            for (Node n : all) {
                n.cpu = 0;
                n.touched = false;
            }
        }
        ENABLED = on;
        hot = on || wanted;
        LOG.info("FPROBE " + (on ? "enabled" : "disabled") + " at runtime");
    }

    /** Last ~0.5 s: the 3 slowest GPU-timed leaf sections, e.g. "level 6.1, gui 0.8, tick 0.2" (ms). "" if none. */
    public static String overlayTopGpu() {
        return overlayTop;
    }

    private static volatile String overlayTop = "";
    private static long overlayAt;

    private static void updateOverlay(final Rec r) {
        long now = System.nanoTime();
        if (now - overlayAt < 500_000_000L) return;
        overlayAt = now;
        // leaves only: a section whose GPU-timed child is also present would double count
        ArrayList<Integer> idx = new ArrayList<Integer>();
        for (int i = 0; i < r.nt; i++) if (r.gpu[i] >= 0 && all.get(r.ids[i]).depth > 0) idx.add(i);
        ArrayList<Integer> leaves = new ArrayList<Integer>();
        for (int a : idx) {
            String pa = all.get(r.ids[a]).path + ".";
            boolean parent = false;
            for (int b : idx) if (all.get(r.ids[b]).path.startsWith(pa)) {
                parent = true;
                break;
            }
            if (!parent) leaves.add(a);
        }
        Collections.sort(leaves, new Comparator<Integer>() {

            public int compare(Integer a, Integer b) {
                return Long.compare(r.gpu[b], r.gpu[a]);
            }
        });
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(3, leaves.size()); i++) {
            int j = leaves.get(i);
            if (i > 0) sb.append(", ");
            sb.append(all.get(r.ids[j]).name)
                .append(String.format(Locale.ROOT, " %.1f", r.gpu[j] / 1e6));
        }
        overlayTop = sb.toString();
    }

    private static boolean bool(Properties p, String k, boolean d) {
        String v = p.getProperty(k);
        return v == null ? d
            : v.trim()
                .equalsIgnoreCase("true");
    }

    private static double num(Properties p, String k, double d) {
        try {
            return Double.parseDouble(
                p.getProperty(k)
                    .trim());
        } catch (Exception e) {
            return d;
        }
    }

    // ---------------------------------------------------------------- hooks
    /**
     * Plain (non-volatile) fast-path flag = recording on or requested. The vanilla profiler hooks call begin/end about
     * 250,000 times a second; with recording off they now return after this one static read (no volatile read, no
     * string compare). Kept in step by load / setEnabled / applyWanted.
     */
    private static boolean hot;

    public static void begin(String name) {
        if (!hot) {
            if (loaded) return;
            load();
            if (!hot) return;
        }
        if (suspended) return;
        if (wanted != ENABLED && sp == 0
            && "root".equals(name)
            && (client == null || client == Thread.currentThread())
            && !Thread.currentThread()
                .getName()
                .contains("Server"))
            applyWanted();
        if (!ENABLED) return;
        Thread t = Thread.currentThread();
        if (t != client) {
            if (client != null || sp != 0
                || !"root".equals(name)
                || t.getName()
                    .contains("Server"))
                return;
            client = t;
        }
        if (dev.whalestorm.nhupscale.perf.PerfDiag.statFrames > 0)
            dev.whalestorm.nhupscale.perf.PerfDiag.onSection(name);
        long t0 = measure ? System.nanoTime() : 0;
        if ("root".equals(name) && (sp != 0 || overflow != 0 || wsp != 0)) {
            // The game loop's root section always starts with an empty stack: anything left is an unbalanced
            // section somewhere in the last frame. Drop it so recording continues.
            sp = 0;
            overflow = 0;
            wsp = 0;
            resyncs++;
            totalResyncs++;
        }
        if (overflow > 0 || sp > depth) {
            overflow++;
        } else {
            Node parent = sp == 0 ? ROOT : stack[sp - 1];
            Node n = parent.kids.get(name);
            if (n == null) {
                if (all.size() >= MAXN) {
                    overflow++;
                    hookDone(t0);
                    return;
                }
                n = new Node();
                n.id = all.size();
                n.name = name;
                n.depth = sp;
                n.path = sp == 0 ? name : parent.path + "." + name;
                n.anchor = sp == 1 && n.path.equals("root.tick");
                parent.kids.put(name, n);
                all.add(n);
            }
            if (n.anchor) flip();
            stack[sp] = n;
            gev[sp] = -1;
            if (gpuOn && sp <= gpuDepth) gev[sp] = event(n, -1);
            gevSeq[sp] = seq;
            startNs[sp] = System.nanoTime();
            sp++;
        }
        hookDone(t0);
    }

    public static void end() {
        if (!ENABLED || Thread.currentThread() != client) return;
        long t0 = measure ? System.nanoTime() : 0;
        if (overflow > 0) overflow--;
        else if (sp > 0) {
            sp--;
            Node n = stack[sp];
            n.cpu += System.nanoTime() - startNs[sp];
            if (!n.touched) {
                n.touched = true;
                touched[nt++] = n;
            }
            if (gpuOn && gev[sp] >= 0 && gevSeq[sp] == seq) event(n, gev[sp]);
        }
        hookDone(t0);
    }

    /** HEAD of a wrapped foreign method: timed as a child of the current profiler section, on its own stack. */
    public static void beginWrap(String name) {
        if (!loaded) load();
        if (!ENABLED || Thread.currentThread() != client) return;
        long t0 = measure ? System.nanoTime() : 0;
        if (wsp >= MAXD) {
            hookDone(t0);
            return;
        }
        Node n = null;
        if (overflow == 0 && sp <= depth) {
            Node parent = sp == 0 ? ROOT : stack[sp - 1];
            n = parent.kids.get(name);
            if (n == null && all.size() < MAXN) {
                n = new Node();
                n.id = all.size();
                n.name = name;
                n.depth = sp;
                n.path = sp == 0 ? name : parent.path + "." + name;
                parent.kids.put(name, n);
                all.add(n);
            }
        }
        wNode[wsp] = n;
        wName[wsp] = name;
        wGev[wsp] = -1;
        wGevSeq[wsp] = seq;
        if (n != null && gpuOn && sp <= gpuDepth) wGev[wsp] = event(n, -1);
        wStart[wsp] = System.nanoTime();
        wsp++;
        hookDone(t0);
    }

    /** RETURN of a wrapped foreign method. Unknown names are ignored; entries above a match are dropped. */
    public static void endWrap(String name) {
        if (!ENABLED || Thread.currentThread() != client) return;
        long t0 = measure ? System.nanoTime() : 0;
        int i = wsp - 1;
        while (i >= 0 && !name.equals(wName[i])) i--;
        if (i >= 0) {
            wsp = i;
            Node n = wNode[i];
            if (n != null) {
                n.cpu += System.nanoTime() - wStart[i];
                if (!n.touched && nt < MAXN) {
                    n.touched = true;
                    touched[nt++] = n;
                }
                if (gpuOn && wGev[i] >= 0 && wGevSeq[i] == seq) event(n, wGev[i]);
            }
        }
        hookDone(t0);
    }

    public static void chunk() {
        if (!ENABLED) return; // volatile increment only while recording
        chunkUpdates++;
    }

    private static void hookDone(long t0) {
        if (measure) {
            hookNs += System.nanoTime() - t0;
            hookCalls++;
        }
    }

    /** Issue a timestamp; startEv=-1 for a start event. Returns event index or -1. */
    private static int event(Node n, int startEv) {
        Rec r = ring[cur];
        if (r.nEv >= MAXQ) return -1;
        int e = r.nEv++;
        try {
            GpuTimer.stamp(GpuTimer.pool[cur * MAXQ + e]);
        } catch (Throwable t) {
            gpuFail(t);
            return -1;
        }
        r.evNode[e] = n.id;
        r.evPair[e] = startEv;
        return e;
    }

    private static void gpuFail(Throwable t) {
        gpuOn = false;
        LOG.warn("FPROBE GPU timing disabled: " + t);
    }

    // ---------------------------------------------------------------- frame handling
    private static void flip() {
        long now = System.nanoTime();
        if (!gpuTried) {
            gpuTried = true;
            if (gpuWanted) {
                try {
                    gpuOn = GpuTimer.init(RING * MAXQ);
                } catch (Throwable t) {
                    gpuOn = false;
                    LOG.warn("FPROBE GPU init failed: " + t);
                }
                LOG.info(
                    "FPROBE GPU timing "
                        + (gpuOn ? "ON (timestamp queries)" : "OFF (extension missing or init failed)"));
            }
        }
        if (frameStart != 0) {
            Rec r = ring[cur];
            r.seq = seq;
            r.startNs = frameStart;
            r.totalNs = now - frameStart;
            r.chunks = chunkUpdates;
            chunkUpdates = 0;
            r.hookNs = hookNs;
            r.hookCalls = hookCalls;
            hookNs = 0;
            hookCalls = 0;
            r.nt = nt;
            for (int i = 0; i < nt; i++) {
                Node n = touched[i];
                r.ids[i] = n.id;
                r.cpu[i] = n.cpu;
                r.gpu[i] = -1;
                n.cpu = 0;
                n.touched = false;
            }
            nt = 0;
            r.pending = true;
            cur = (cur + 1) % RING;
            if (ring[cur].pending) finalizeRec(ring[cur], false); // ring full: drop GPU data, never stall
            ring[cur].nEv = 0;
            seq++;
        } else {
            for (int i = 0; i < nt; i++) {
                touched[i].cpu = 0;
                touched[i].touched = false;
            }
            nt = 0;
            ring[cur].nEv = 0;
            hookNs = 0;
            hookCalls = 0;
            chunkUpdates = 0;
        }
        frameStart = now;
        while (true) {
            Rec r = ring[oldest];
            if (!r.pending) break;
            boolean ready = true, readGpu = false;
            if (gpuOn && r.nEv > 0) {
                try {
                    ready = GpuTimer.available(GpuTimer.pool[oldest * MAXQ + r.nEv - 1]);
                    readGpu = ready;
                } catch (Throwable t) {
                    gpuFail(t);
                    ready = true;
                }
            }
            if (!ready && seq - r.seq < RING - 2) break;
            finalizeRec(r, readGpu);
        }
        if (now - lastSummary > 10_000_000_000L) {
            if (lastSummary != 0) summary();
            lastSummary = now;
        }
    }

    private static void finalizeRec(Rec r, boolean readGpu) {
        int slot = -1;
        for (int i = 0; i < RING; i++) if (ring[i] == r) slot = i;
        if (readGpu && r.nEv > 0) {
            try {
                for (int e = 0; e < r.nEv; e++) r.ts[e] = GpuTimer.result(GpuTimer.pool[slot * MAXQ + e]);
                long[] acc = new long[all.size()];
                boolean[] has = new boolean[all.size()];
                for (int e = 0; e < r.nEv; e++) {
                    if (r.evPair[e] < 0) continue;
                    int id = r.evNode[e];
                    if (id < acc.length) {
                        acc[id] += r.ts[e] - r.ts[r.evPair[e]];
                        has[id] = true;
                    }
                }
                for (int i = 0; i < r.nt; i++) if (r.ids[i] < acc.length && has[r.ids[i]]) r.gpu[i] = acc[r.ids[i]];
            } catch (Throwable t) {
                gpuFail(t);
            }
        }
        r.pending = false;
        oldest = (slot + 1) % RING;
        emit(r);
    }

    private static void emit(Rec r) {
        double totalMs = r.totalNs / 1e6;
        double sMs = r.startNs / 1e6 + epochOffsetMs;
        double gcMs = GcWatch.overlapMs(sMs, sMs + totalMs);
        if (nTotals == totals.length) totals = Arrays.copyOf(totals, nTotals * 2);
        totals[nTotals++] = (float) totalMs;
        hookMsSum += r.hookNs / 1e6;
        hookCallSum += r.hookCalls;
        summaryFrames++;
        for (int i = 0; i < r.nt; i++) {
            Node n = all.get(r.ids[i]);
            if (n.ncs == n.cs.length) n.cs = Arrays.copyOf(n.cs, n.ncs * 2);
            n.cs[n.ncs++] = (float) (r.cpu[i] / 1e6);
            if (r.gpu[i] >= 0) {
                if (n.ngs == n.gs.length) n.gs = Arrays.copyOf(n.gs, n.ngs * 2);
                n.gs[n.ngs++] = (float) (r.gpu[i] / 1e6);
            }
        }
        updateOverlay(r);
        win[winPos] = (float) totalMs;
        winPos = (winPos + 1) % win.length;
        if (winN < win.length) winN++;
        if (sinceMed++ >= 8 || median == 0) {
            sinceMed = 0;
            float[] c = Arrays.copyOf(win, winN);
            Arrays.sort(c);
            median = c[winN / 2];
        }
        double thr = Math.max(spikeMs, spikeMult * median);
        if (winN >= 30 && totalMs > thr) {
            String top = topString(r, 8);
            LOG.info(
                String.format(
                    Locale.ROOT,
                    "FPROBE SPIKE frame=%d total=%.1f ms gc=%.1f ms chunks=%d median=%.1f top: %s",
                    r.seq,
                    totalMs,
                    gcMs,
                    r.chunks,
                    median,
                    top));
            CsvWriter.spike(
                String.format(
                    Locale.ROOT,
                    "%d,%d,%.2f,%.2f,%d,%.2f,\"%s\"%n",
                    System.currentTimeMillis(),
                    r.seq,
                    totalMs,
                    gcMs,
                    r.chunks,
                    median,
                    top));
        }
        if (csvAll) {
            // Formatting and file writes run on CsvWriter's own thread (they caused 105-153 ms hitches on the
            // render thread); here only the numbers and the (shared, immutable) path strings are copied.
            String[] paths = new String[r.nt];
            float[] cpu = new float[r.nt], gpu = new float[r.nt];
            for (int i = 0; i < r.nt; i++) {
                paths[i] = all.get(r.ids[i]).path;
                cpu[i] = (float) (r.cpu[i] / 1e6);
                gpu[i] = r.gpu[i] < 0 ? -1f : (float) (r.gpu[i] / 1e6);
            }
            CsvWriter.frame(r.seq, (float) totalMs, (float) gcMs, r.chunks, paths, cpu, gpu);
        }
    }

    private static String topString(final Rec r, int k) {
        Integer[] ix = new Integer[r.nt];
        int m = 0;
        for (int i = 0; i < r.nt; i++) if (all.get(r.ids[i]).depth > 0) ix[m++] = i;
        Arrays.sort(ix, 0, m, new Comparator<Integer>() {

            public int compare(Integer a, Integer b) {
                return Long.compare(Math.max(r.cpu[b], r.gpu[b]), Math.max(r.cpu[a], r.gpu[a]));
            }
        });
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(k, m); i++) {
            int j = ix[i];
            if (i > 0) sb.append(", ");
            sb.append(all.get(r.ids[j]).path)
                .append(
                    String.format(
                        Locale.ROOT,
                        " %.2f/%s",
                        r.cpu[j] / 1e6,
                        r.gpu[j] < 0 ? "n/a" : String.format(Locale.ROOT, "%.2f", r.gpu[j] / 1e6)));
        }
        return sb.toString();
    }

    static BufferedWriter open(File f, String header) throws IOException {
        f.getParentFile()
            .mkdirs();
        boolean fresh = !f.isFile() || f.length() == 0;
        BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8"));
        if (fresh) {
            w.write(header);
            w.write("\n");
        }
        return w;
    }

    private static float pct(float[] a, int n, double p) {
        if (n == 0) return 0;
        float[] c = Arrays.copyOf(a, n);
        Arrays.sort(c);
        return c[Math.max(0, Math.min(n - 1, (int) Math.ceil(p * n) - 1))];
    }

    private static float avg(float[] a, int n) {
        double s = 0;
        for (int i = 0; i < n; i++) s += a[i];
        return n == 0 ? 0 : (float) (s / n);
    }

    private static float max(float[] a, int n) {
        float m = 0;
        for (int i = 0; i < n; i++) m = Math.max(m, a[i]);
        return m;
    }

    private static void summary() {
        try {
            int n = nTotals;
            final Map<Node, Float> p99 = new HashMap<Node, Float>();
            ArrayList<Node> cand = new ArrayList<Node>();
            for (Node x : all) if (x.depth > 0 && x.ncs > 0) {
                p99.put(x, pct(x.cs, x.ncs, 0.99));
                cand.add(x);
            }
            Collections.sort(cand, new Comparator<Node>() {

                public int compare(Node a, Node b) {
                    return Float.compare(p99.get(b), p99.get(a));
                }
            });
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(10, cand.size()); i++) {
                Node x = cand.get(i);
                sb.append(i == 0 ? "" : " | ")
                    .append(x.path)
                    .append(
                        String.format(
                            Locale.ROOT,
                            " cpu %.2f/%.2f/%.2f",
                            avg(x.cs, x.ncs),
                            p99.get(x),
                            max(x.cs, x.ncs)));
                if (x.ngs > 0) sb.append(
                    String.format(
                        Locale.ROOT,
                        " gpu %.2f/%.2f/%.2f",
                        avg(x.gs, x.ngs),
                        pct(x.gs, x.ngs, 0.99),
                        max(x.gs, x.ngs)));
            }
            LOG.info(
                String.format(
                    Locale.ROOT,
                    "FPROBE SUMMARY frames=%d total avg/p99/max=%.2f/%.2f/%.2f ms (sections avg/p99/max) :: %s",
                    n,
                    avg(totals, n),
                    pct(totals, n, 0.99),
                    max(totals, n),
                    sb));
            if (resyncs > 0) LOG.info(
                "FPROBE SYNC unbalanced profiler sections dropped at frame start: " + resyncs
                    + " (total "
                    + totalResyncs
                    + ")");
            resyncs = 0;
            if (measure && summaryFrames > 0) LOG.info(
                String.format(
                    Locale.ROOT,
                    "FPROBE OVERHEAD hooks %.4f ms/frame (%.0f calls/frame, %.0f ns/call) = %.2f%% of avg frame",
                    hookMsSum / summaryFrames,
                    hookCallSum / (double) summaryFrames,
                    hookCallSum == 0 ? 0 : hookMsSum * 1e6 / hookCallSum,
                    100.0 * (hookMsSum / summaryFrames) / Math.max(0.001, avg(totals, n))));
            for (Node x : all) {
                x.ncs = 0;
                x.ngs = 0;
            }
            nTotals = 0;
            hookMsSum = 0;
            hookCallSum = 0;
            summaryFrames = 0;
            long dropped = CsvWriter.takeDropped();
            if (dropped > 0)
                LOG.info("FPROBE CSV queue full: " + dropped + " frames not written (writer thread behind)");
        } catch (Throwable t) {
            LOG.warn("summary failed: " + t);
        }
    }
}
