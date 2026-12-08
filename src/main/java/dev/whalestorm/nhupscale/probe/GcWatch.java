package dev.whalestorm.nhupscale.probe;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;

import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;

import com.sun.management.GarbageCollectionNotificationInfo;

/** Records recent GC pauses as epoch-ms intervals. */
final class GcWatch implements NotificationListener {

    private static final int N = 256;
    private static final long[] start = new long[N], end = new long[N];
    private static int head;
    private static long jvmStart;

    private static final java.util.List<Object[]> installed = new java.util.ArrayList<>();

    /** Idempotent: one listener per collector. */
    static synchronized void install() {
        if (!installed.isEmpty()) return;
        jvmStart = ManagementFactory.getRuntimeMXBean()
            .getStartTime();
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (b instanceof NotificationEmitter) {
                GcWatch l = new GcWatch();
                ((NotificationEmitter) b).addNotificationListener(l, null, null);
                installed.add(new Object[] { b, l });
            }
        }
    }

    /** Profiler off: the listeners are removed, so a GC costs nothing here. */
    static synchronized void uninstall() {
        for (Object[] e : installed) {
            try {
                ((NotificationEmitter) e[0]).removeNotificationListener((GcWatch) e[1]);
            } catch (Exception ignored) {
                // already gone
            }
        }
        installed.clear();
    }

    public void handleNotification(Notification n, Object hb) {
        if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(n.getType())) return;
        GarbageCollectionNotificationInfo i = GarbageCollectionNotificationInfo.from((CompositeData) n.getUserData());
        long s = jvmStart + i.getGcInfo()
            .getStartTime();
        long e = jvmStart + i.getGcInfo()
            .getEndTime();
        synchronized (GcWatch.class) {
            start[head] = s;
            end[head] = e;
            head = (head + 1) % N;
        }
    }

    /** Total GC pause ms overlapping [a,b] (epoch ms). */
    static synchronized double overlapMs(double a, double b) {
        double t = 0;
        for (int i = 0; i < N; i++) {
            if (end[i] == 0) continue;
            double lo = Math.max(a, start[i]), hi = Math.min(b, end[i]);
            if (hi > lo) t += hi - lo;
        }
        return t;
    }
}
