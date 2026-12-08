package dev.whalestorm.nhupscale.perf;

import java.lang.reflect.Field;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PhotonicsNH's own GPU frame-part timings (Engine.INSTANCE.frames.last, the text of its "Photonics frame:" log
 * line, e.g. "8.7 ms (115 fps): world 3.43 translucent 0.20 screen 3.89 ..."), read by reflection for the perf
 * overlay. Returns null when PhotonicsNH is absent, inactive or has measured nothing yet.
 */
public final class PhotonicsStats {

    private static final Pattern PART = Pattern.compile("(?:^|[ :])(world|screen) ([0-9]+(?:\\.[0-9]+)?)");
    private static Field engine, frames, last;
    private static boolean missing;

    private PhotonicsStats() {}

    /** {world ms, screen ms} (NaN where absent), or null. */
    public static double[] worldScreen() {
        String s = report();
        if (s == null) return null;
        int colon = s.indexOf("):");
        if (colon < 0) return null;
        double[] out = { Double.NaN, Double.NaN };
        Matcher m = PART.matcher(s.substring(colon + 1));
        while (m.find()) {
            double v = Double.parseDouble(m.group(2));
            if ("world".equals(m.group(1))) out[0] = v;
            else out[1] = v;
        }
        return Double.isNaN(out[0]) && Double.isNaN(out[1]) ? null : out;
    }

    private static String report() {
        if (missing) return null;
        try {
            if (engine == null) {
                Class<?> e = Class.forName("obs07.photonics.runtime.Engine");
                engine = e.getField("INSTANCE");
                frames = e.getDeclaredField("frames");
                frames.setAccessible(true);
                last = Class.forName("obs07.photonics.runtime.FrameTimer")
                    .getDeclaredField("last");
                last.setAccessible(true);
            }
            Object en = engine.get(null);
            Object ft = en == null ? null : frames.get(en);
            Object s = ft == null ? null : last.get(ft);
            return s instanceof String ? (String) s : null;
        } catch (Throwable t) {
            missing = true;
            return null;
        }
    }
}
