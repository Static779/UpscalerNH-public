package dev.whalestorm.nhupscale.fold;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Module switches (config/nhupscale.cfg, category "modules") read at coremod time. No Forge or Minecraft types. */
public final class ModuleSwitches {

    private ModuleSwitches() {}

    /**
     * Module switches read straight from the file at coremod time (Forge's config class is not used that early).
     * Missing file or key = default (on).
     */
    public static Map<String, Boolean> readModulesEarly(File cfg) {
        return readCategoryEarly(cfg, "modules");
    }

    /** Boolean keys of one category of the Forge config file, read without Forge (coremod time). */
    public static Map<String, Boolean> readCategoryEarly(File cfg, String category) {
        Map<String, Boolean> out = new HashMap<>();
        if (cfg == null || !cfg.isFile()) return out;
        try (BufferedReader r = new BufferedReader(
            new InputStreamReader(new FileInputStream(cfg), StandardCharsets.UTF_8))) {
            boolean in = false;
            for (String line; (line = r.readLine()) != null;) {
                String t = line.trim();
                if (!in) {
                    if (t.endsWith("{") && t.substring(0, t.length() - 1)
                        .trim()
                        .equals(category)) in = true;
                    continue;
                }
                if (t.startsWith("}")) break;
                if (t.startsWith("B:")) {
                    int eq = t.indexOf('=');
                    if (eq > 2) out.put(
                        t.substring(2, eq)
                            .trim(),
                        "true".equalsIgnoreCase(
                            t.substring(eq + 1)
                                .trim()));
                }
            }
        } catch (Exception e) {
            System.out.println("[NH Upscale] cannot read module switches from " + cfg + ": " + e);
        }
        return out;
    }

    public static boolean early(Map<String, Boolean> m, String key) {
        Boolean b = m.get(key);
        return b == null || b;
    }

    /** Master switch key in the features category ("NH Upscale: everything off" when false). */
    public static final String MASTER = "nhupscaleOn";

    private static Map<String, Boolean> startupFeatures;

    /**
     * Feature switches as they were when the game started (features category). A feature that is off at startup gets
     * no hooks at all (its mixins are not applied); turning it on later needs a restart.
     */
    public static synchronized Map<String, Boolean> startupFeatures() {
        if (startupFeatures == null)
            startupFeatures = readCategoryEarly(new File("config", "nhupscale.cfg"), "features");
        return startupFeatures;
    }

    /** True when the master switch and this feature's switch were both on at startup (missing = on). */
    public static boolean featureAtStartup(String featureKey) {
        Map<String, Boolean> f = startupFeatures();
        return early(f, MASTER) && (featureKey == null || early(f, featureKey));
    }

    /** Why a feature's hooks were left out at startup, or null. */
    public static String startupOffReason(String featureKey) {
        Map<String, Boolean> f = startupFeatures();
        if (!early(f, MASTER)) return "NH Upscale was switched off (features." + MASTER
            + "=false) when the game started - restart after turning it on";
        if (featureKey != null && !early(f, featureKey))
            return "off in nhupscale.cfg when the game started (features." + featureKey
                + "=false) - restart after turning it on";
        return null;
    }
}
