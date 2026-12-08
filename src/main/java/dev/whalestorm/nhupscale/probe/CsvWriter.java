package dev.whalestorm.nhupscale.probe;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Frame probe CSV output on its own daemon thread. The render thread only queues copied numbers (never blocks: when
 * the queue is full the frame is dropped and counted); formatting, file writes and flushes happen here. Before this,
 * csvAll's per-frame String.format + writes on the render thread caused 105-153 ms hitches (liveprof, 2026-12-02).
 */
final class CsvWriter implements Runnable {

    private static final class Frame {

        long seq;
        float total, gc;
        int chunks;
        String[] paths;
        float[] cpu, gpu;
        String spike; // non-null: a spikes.csv line instead of a frame
    }

    private static final ArrayBlockingQueue<Frame> Q = new ArrayBlockingQueue<>(1024);
    private static volatile long dropped;
    private static Thread thread;

    private BufferedWriter allW, spikesW;

    private CsvWriter() {}

    static void frame(long seq, float total, float gc, int chunks, String[] paths, float[] cpu, float[] gpu) {
        Frame f = new Frame();
        f.seq = seq;
        f.total = total;
        f.gc = gc;
        f.chunks = chunks;
        f.paths = paths;
        f.cpu = cpu;
        f.gpu = gpu;
        offer(f);
    }

    static void spike(String line) {
        Frame f = new Frame();
        f.spike = line;
        offer(f);
    }

    static long takeDropped() {
        long d = dropped;
        dropped = 0;
        return d;
    }

    private static void offer(Frame f) {
        ensureThread();
        if (!Q.offer(f)) dropped++;
    }

    private static synchronized void ensureThread() {
        if (thread != null) return;
        thread = new Thread(new CsvWriter(), "NH Upscale frame-probe CSV");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    @Override
    public void run() {
        StringBuilder sb = new StringBuilder(1 << 16);
        long lastFlush = System.nanoTime();
        while (true) {
            Frame f;
            try {
                f = Q.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            try {
                if (f != null) {
                    if (f.spike != null) {
                        if (spikesW == null) spikesW = Probe.open(
                            new File("logs/frameprobe/spikes.csv"),
                            "time,frame,total_ms,gc_ms,chunks,median_ms,top");
                        spikesW.write(f.spike);
                        spikesW.flush();
                    } else {
                        if (allW == null) allW = Probe.open(
                            new File(
                                "logs/frameprobe/" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date())
                                    + ".csv"),
                            "frame,total_ms,gc_ms,chunks,section,cpu_ms,gpu_ms");
                        sb.setLength(0);
                        for (int i = 0; i < f.paths.length; i++) {
                            sb.append(f.seq)
                                .append(',');
                            fix(sb, f.total, 3).append(',');
                            fix(sb, f.gc, 2).append(',')
                                .append(f.chunks)
                                .append(',')
                                .append(f.paths[i])
                                .append(',');
                            fix(sb, f.cpu[i], 3).append(',');
                            fix(sb, f.gpu[i], 3).append('\n');
                        }
                        allW.append(sb);
                    }
                }
                long now = System.nanoTime();
                if (f == null || now - lastFlush > 1_000_000_000L) {
                    if (allW != null) allW.flush();
                    lastFlush = now;
                }
            } catch (IOException e) {
                Probe.LOG.warn("csv: " + e);
                Probe.csvAll = false;
            } catch (Throwable t) {
                Probe.LOG.warn("csv writer: " + t);
            }
        }
    }

    /** Fixed-point formatting (same text as String.format("%.Nf") for these ranges), without Formatter garbage. */
    static StringBuilder fix(StringBuilder sb, double v, int decimals) {
        if (Double.isNaN(v)) return sb.append("NaN");
        if (v < 0) {
            sb.append('-');
            v = -v;
        }
        long scale = decimals == 3 ? 1000 : decimals == 2 ? 100 : 10;
        long x = Math.round(v * scale);
        sb.append(x / scale)
            .append('.');
        String frac = Long.toString(x % scale);
        for (int i = frac.length(); i < decimals; i++) sb.append('0');
        return sb.append(frac);
    }
}
