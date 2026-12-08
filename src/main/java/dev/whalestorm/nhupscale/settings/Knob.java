package dev.whalestorm.nhupscale.settings;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import net.minecraftforge.common.config.ConfigCategory;
import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * One setting the Performance+ page can show, found by a soft lookup so the page works whichever build is installed:
 * <ol>
 * <li>a property with that key in ANY category of {@code nhupscale.cfg} (where the fold work moves shadows, VRS and
 * frameprobe);</li>
 * <li>otherwise a public static field of an optional class (the Angelica fork's {@code AngelicaConfig}, standalone
 * frameprobe's {@code Probe});</li>
 * <li>otherwise absent: the option is shown greyed out with the reason.</li>
 * </ol>
 * Values are converted to/from strings so one type covers boolean, int, double and string lists.
 */
public final class Knob {

    /** Where the value lives. */
    enum Kind {
        NH_CONFIG,
        STATIC_FIELD,
        ABSENT
    }

    final String key;
    final Kind kind;
    private final Property prop;
    private final Field field;
    private final Runnable saver;

    private Knob(String key, Kind kind, Property prop, Field field, Runnable saver) {
        this.key = key;
        this.kind = kind;
        this.prop = prop;
        this.field = field;
        this.saver = saver;
    }

    public boolean present() {
        return kind != Kind.ABSENT;
    }

    /** Short "where it is stored" text for tooltips. */
    public String where() {
        switch (kind) {
            case NH_CONFIG:
                return "nhupscale.cfg";
            case STATIC_FIELD:
                return field.getDeclaringClass()
                    .getSimpleName() + "."
                    + field.getName();
            default:
                return "not in this build";
        }
    }

    // ---------------------------------------------------------------- lookup

    /** First property named {@code key} (case-insensitive) in any category of nhupscale.cfg, else null. */
    static Property findProp(String... keys) {
        Configuration c = UpscaleConfig.config();
        if (c == null) return null;
        for (String key : keys) {
            for (String cat : c.getCategoryNames()) {
                ConfigCategory cc = c.getCategory(cat);
                for (String k : cc.keySet()) {
                    if (k.equalsIgnoreCase(key)) return cc.get(k);
                }
            }
        }
        return null;
    }

    static Field findStatic(String[] classes, String name) {
        for (String cn : classes) {
            try {
                Class<?> c = Class.forName(cn, false, Knob.class.getClassLoader());
                Field f = c.getField(name);
                if (Modifier.isStatic(f.getModifiers())) return f;
            } catch (Throwable ignored) {
                // not this one
            }
        }
        return null;
    }

    public static Knob of(String key, String[] nhKeys, String[] classes, String fieldName, Runnable saver) {
        Property p = findProp(nhKeys);
        if (p != null) return new Knob(key, Kind.NH_CONFIG, p, null, null);
        Field f = classes == null ? null : findStatic(classes, fieldName);
        if (f != null) return new Knob(key, Kind.STATIC_FIELD, null, f, saver);
        return new Knob(key, Kind.ABSENT, null, null, null);
    }

    /** A property of this NH Upscale build (always present unless the key is wrong). */
    public static Knob nh(String key) {
        return of(key, new String[] { key }, null, null, null);
    }

    // ---------------------------------------------------------------- values

    public boolean getBool(boolean def) {
        try {
            if (kind == Kind.NH_CONFIG) return prop.getBoolean(def);
            if (kind == Kind.STATIC_FIELD) return field.getBoolean(null);
        } catch (Throwable ignored) {}
        return def;
    }

    public int getInt(int def) {
        try {
            if (kind == Kind.NH_CONFIG) return prop.getInt(def);
            if (kind == Kind.STATIC_FIELD) return ((Number) field.get(null)).intValue();
        } catch (Throwable ignored) {}
        return def;
    }

    public double getDouble(double def) {
        try {
            if (kind == Kind.NH_CONFIG) return prop.getDouble(def);
            if (kind == Kind.STATIC_FIELD) return ((Number) field.get(null)).doubleValue();
        } catch (Throwable ignored) {}
        return def;
    }

    public String getString(String def) {
        try {
            if (kind == Kind.NH_CONFIG) return prop.getString();
            if (kind == Kind.STATIC_FIELD) {
                Object v = field.get(null);
                return v == null ? def : v.toString();
            }
        } catch (Throwable ignored) {}
        return def;
    }

    public String[] getList() {
        try {
            if (kind == Kind.NH_CONFIG) return prop.isList() ? prop.getStringList()
                : prop.getString()
                    .split(",");
            if (kind == Kind.STATIC_FIELD) {
                Object v = field.get(null);
                if (v instanceof String[]) return (String[]) v;
                if (v != null) return v.toString()
                    .split(",");
            }
        } catch (Throwable ignored) {}
        return new String[0];
    }

    /** Sets the value; for static fields also runs the owner's saver later (see {@link #flush}). */
    public void set(Object v) {
        try {
            if (kind == Kind.NH_CONFIG && v instanceof String[]) {
                prop.set((String[]) v);
                return;
            }
            if (kind == Kind.NH_CONFIG) {
                if (v instanceof Boolean) prop.set((Boolean) v);
                else if (v instanceof Integer) prop.set((Integer) v);
                else if (v instanceof Double) prop.set((Double) v);
                else prop.set(String.valueOf(v));
            } else if (kind == Kind.STATIC_FIELD) {
                Class<?> t = field.getType();
                if (t == boolean.class) field.setBoolean(null, (Boolean) v);
                else if (t == int.class) field.setInt(null, ((Number) v).intValue());
                else if (t == double.class) field.setDouble(null, ((Number) v).doubleValue());
                else if (t == float.class) field.setFloat(null, ((Number) v).floatValue());
                else if (t == String.class) field.set(null, String.valueOf(v));
                else if (t.isEnum()) {
                    for (Object c : t.getEnumConstants()) if (c.toString()
                        .equalsIgnoreCase(String.valueOf(v))) field.set(null, c);
                } else return;
                if (saver != null) PENDING_SAVERS.add(saver);
            }
        } catch (Throwable t) {
            NHUpscale.LOG.warn("Performance+: cannot set {} ({}): {}", key, where(), t.toString());
        }
    }

    private static final List<Runnable> PENDING_SAVERS = new ArrayList<>();

    /** Runs each distinct saver queued by {@link #set} once. */
    static void flush() {
        List<Runnable> done = new ArrayList<>();
        for (Runnable r : PENDING_SAVERS) {
            if (done.contains(r)) continue;
            done.add(r);
            try {
                r.run();
            } catch (Throwable t) {
                NHUpscale.LOG.warn("Performance+: saving failed: {}", t.toString());
            }
        }
        PENDING_SAVERS.clear();
    }

    // ---------------------------------------------------------------- savers for optional owners

    /** Angelica fork: GTNHLib ConfigurationManager.save(AngelicaConfig.class), by reflection. */
    static final Runnable SAVE_ANGELICA = () -> {
        try {
            Class<?> cfg = Class.forName("com.gtnewhorizons.angelica.config.AngelicaConfig");
            Class<?> mgr = Class.forName("com.gtnewhorizon.gtnhlib.config.ConfigurationManager");
            Method save = mgr.getMethod("save", Class[].class);
            save.invoke(null, (Object) new Class<?>[] { cfg });
            NHUpscale.LOG.info("Performance+: saved Angelica config (angelica-modules.cfg)");
        } catch (Throwable t) {
            NHUpscale.LOG.warn("Performance+: cannot save Angelica config: {}", t.toString());
        }
    };

    /** Standalone frameprobe: rewrite the enable= line of config/frameprobe.cfg (other lines kept). */
    static void writeFrameprobeCfg(String key, String value) {
        try {
            File f = new File("config", "frameprobe.cfg");
            List<String> lines = f.isFile() ? new ArrayList<>(Files.readAllLines(f.toPath(), StandardCharsets.UTF_8))
                : new ArrayList<>();
            boolean found = false;
            for (int i = 0; i < lines.size(); i++) {
                String l = lines.get(i)
                    .trim();
                if (l.startsWith(key + "=") || l.startsWith(key + " =")) {
                    lines.set(i, key + "=" + value);
                    found = true;
                }
            }
            if (!found) lines.add(key + "=" + value);
            Files.write(f.toPath(), lines, StandardCharsets.UTF_8);
            NHUpscale.LOG.info("Performance+: frameprobe.cfg {}={}", key, value);
        } catch (Throwable t) {
            NHUpscale.LOG.warn("Performance+: cannot write frameprobe.cfg: {}", t.toString());
        }
    }
}
