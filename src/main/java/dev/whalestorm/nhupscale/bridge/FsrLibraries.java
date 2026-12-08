package dev.whalestorm.nhupscale.bridge;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Which FSR library the FSR backend loads, and the fall-through from one to the next. No Minecraft classes, so the
 * headless Linux test (native/test-linux) runs this exact code against the real native bridge.
 *
 * <p>
 * Windows: AMD's signed FSR SDK 2.4 loader from the jar (FSR 4 where AMD offers it, else 3.1), nothing else.
 * <br>
 * Linux, best first: (1) the player's own FSR 4 library (config {@code fsrLibraryDir}, then {@code $NHUPSCALE_FSR_DIR},
 * {@code $RX_FSR4_DIR}, {@code <game>/nhupscale/fsr/}), (2) the FSR 4 provider bundled in the jar (fsr4-vk), (3) the
 * bundled FSR 3.1 build of AMD's FidelityFX SDK 1.1.4 source. A library that is missing, does not load, offers no
 * upscaler or (see {@link FsrBackend#create}) cannot create one is logged with its reason and the next one is tried.
 */
public final class FsrLibraries {

    private FsrLibraries() {}

    /** Log sink (the game's logger, or System.out in the headless test). */
    public interface Log {

        void info(String message);

        void warn(String message);
    }

    /** One FSR library to try. legacy = the FidelityFX SDK 1.1 API (our FSR 3.1 build). */
    public static final class Candidate {

        public final File file;
        public final boolean legacy;
        public final String label;
        /** Why it can't be tried (missing file or folder); null = it can be tried. */
        public final String skip;

        Candidate(File file, boolean legacy, String label, String skip) {
            this.file = file;
            this.legacy = legacy;
            this.label = label;
            this.skip = skip;
        }
    }

    /** File names a player's FSR 4 folder may hold, in the order they are tried (a loader first, as on Windows). */
    public static final String[] OWN_FSR4_NAMES = { "amd_fidelityfx_loader_vk.so", "amd_fidelityfx_upscaler_vk.so" };

    /**
     * The libraries to try, best first.
     *
     * @param configDir   config {@code fsrLibraryDir} (may be empty)
     * @param env         environment variables (System.getenv())
     * @param bundledFsr4 extracted Linux FSR 4 library of the jar, or null
     * @param bundledFsr3 extracted Linux FSR 3.1 library of the jar, or null
     * @param winLoader   extracted Windows FSR SDK 2.4 loader, or null
     * @param fsr4Blocker why FSR 4 must not be tried on this GPU (null = it may): see {@link #fsr4Blocker}
     */
    public static List<Candidate> candidates(String platform, File gameDir, String configDir, Map<String, String> env,
        File bundledFsr4, File bundledFsr3, File winLoader, String fsr4Blocker) {
        List<Candidate> list = new ArrayList<>();
        if (!"linux".equals(platform)) {
            list.add(
                new Candidate(
                    winLoader,
                    false,
                    "AMD FSR (SDK 2.4 loader)",
                    winLoader == null ? "this NH Upscale build has no AMD FSR library (amd_fidelityfx_loader_vk.dll)"
                        : null));
            return list;
        }
        String[][] dirs = { { configDir, "config fsrLibraryDir" },
            { env.get("NHUPSCALE_FSR_DIR"), "$NHUPSCALE_FSR_DIR" }, { env.get("RX_FSR4_DIR"), "$RX_FSR4_DIR" },
            { gameDir == null ? null : new File(gameDir, "nhupscale/fsr").getPath(), "<game>/nhupscale/fsr" } };
        for (String[] d : dirs) {
            if (d[0] == null || d[0].trim()
                .isEmpty()) continue;
            File dir = new File(d[0].trim());
            String label = "your own FSR 4 library from " + d[1] + " (" + dir + ")";
            if (!dir.isDirectory()) {
                // The game folder is only a suggestion: say nothing when it simply does not exist.
                if (!d[1].startsWith("<game>"))
                    list.add(new Candidate(null, false, label, "the folder does not exist"));
                continue;
            }
            File found = null;
            for (String n : OWN_FSR4_NAMES) {
                File f = new File(dir, n);
                if (f.isFile()) {
                    found = f;
                    break;
                }
            }
            list.add(
                new Candidate(
                    found,
                    false,
                    label,
                    found == null ? "no " + String.join(" or ", OWN_FSR4_NAMES) + " in it" : fsr4Blocker));
        }
        list.add(
            new Candidate(
                bundledFsr4,
                false,
                "bundled FSR 4 (fsr4-vk, third-party)",
                bundledFsr4 == null ? "this NH Upscale build has no Linux FSR 4 library" : fsr4Blocker));
        list.add(
            new Candidate(
                bundledFsr3,
                true,
                "bundled FSR 3.1 (built from AMD's FidelityFX SDK 1.1.4 source)",
                bundledFsr3 == null ? "this NH Upscale build has no Linux FSR 3.1 library" : null));
        return list;
    }

    /**
     * Why FSR 4 (a Linux FSR 4 provider .so) must not be tried on this Vulkan device, or null. FSR 4 needs an AMD
     * Radeon with cooperative-matrix support (RX 7000 / 9000). Not just a speed question: fsr4-vk's capability probe
     * calls vkGetPhysicalDeviceCooperativeMatrixPropertiesKHR unchecked, which crashed the process on a device without
     * it (measured on lavapipe, SIGSEGV at address 0), so a crash-free fallback to FSR 3.1 needs this check BEFORE
     * loading it.
     *
     * @param bridgeInfo NativeBridge.info() of an FSR-enabled context ("... coopMatrix=yes")
     */
    public static String fsr4Blocker(int vendorId, String bridgeInfo) {
        boolean coop = bridgeInfo != null && bridgeInfo.contains("coopMatrix=yes");
        if (vendorId == 0x1002 && coop) return null;
        return "FSR 4 needs an AMD Radeon with cooperative-matrix support (RX 7000 / 9000); this GPU: vendor 0x"
            + Integer.toHexString(vendorId)
            + ", cooperative matrix "
            + (coop ? "yes" : "no");
    }

    /** Walks the candidate list on one bridge context. */
    public static final class Chain {

        public final List<Candidate> list;
        private final boolean linux;
        private int index = -1;
        private boolean anyFile;
        private final StringBuilder reasons = new StringBuilder();
        /** Label of the loaded library, "" when none. */
        public String label = "";
        /** Long reason when nothing works (null while a library is loaded). */
        public String problem;
        /** A few words for the Performance+ status. */
        public String shortProblem;

        public Chain(List<Candidate> list, boolean linux) {
            this.list = list;
            this.linux = linux;
        }

        /** The library loaded right now, or null. */
        public Candidate current() {
            return index >= 0 && index < list.size() && !label.isEmpty() ? list.get(index) : null;
        }

        /** True when a library after the current one is left to try. */
        public boolean hasNext() {
            return index + 1 < list.size();
        }

        /**
         * Gives up the loaded library (why = the reason; null at the start) and loads the next one that loads and
         * offers an upscaler. False (problem set) when none is left.
         */
        public boolean next(long ctx, String why, Log log) {
            if (why != null && index >= 0 && index < list.size()) {
                Candidate c = list.get(index);
                NativeBridge.fsrUnload(ctx);
                log.warn("FSR: giving up " + c.label + ": " + why);
                append(c.label, why);
            }
            label = "";
            while (++index < list.size()) {
                Candidate c = list.get(index);
                String reason = c.skip;
                if (reason == null) {
                    anyFile = true;
                    if (NativeBridge.fsrLoad(ctx, c.file.getAbsolutePath(), c.legacy)) {
                        String status = NativeBridge.fsrStatus(ctx);
                        if (!status.contains("versions offered for this GPU: none")
                            && !status.contains("version query failed")) {
                            label = c.label;
                            problem = null;
                            shortProblem = null;
                            log.info("FSR: using " + c.label + ": " + status + " (" + c.file + ")");
                            return true;
                        }
                        reason = "it offers no upscaler for this GPU (" + status + ")";
                        NativeBridge.fsrUnload(ctx);
                    } else {
                        reason = "it could not be loaded (" + NativeBridge.error(ctx) + ")";
                    }
                }
                log.warn("FSR: not using " + c.label + ": " + reason);
                append(c.label, reason);
            }
            problem = linux ? "no working Linux FSR library (" + reasons + ")." : reasons + ".";
            shortProblem = !anyFile ? (linux ? "no Linux FSR library in this jar" : "no FSR library in this jar")
                : "FSR library failed (see log)";
            log.warn("FSR: " + problem);
            return false;
        }

        private void append(String what, String why) {
            if (reasons.length() > 0) reasons.append("; ");
            reasons.append(what)
                .append(": ")
                .append(why);
        }
    }
}
