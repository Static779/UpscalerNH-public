package dev.whalestorm.nhupscale.fold;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import net.coderbot.iris.shaderpack.StringPair;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * PhotonicsNH + GTNH-HDR define-list fix (module photonicsHdrFix).
 * <p>
 * Both mods {@code @Inject(RETURN, cancellable = true)} into Iris
 * {@code StandardMacros.createStandardEnvironmentDefines}
 * and call {@code setReturnValue}; the callback that runs first cancels, so the other never runs. GTNH-HDR 0.2.1 runs
 * first: {@code PHOTONICS} is never defined and Photonics stays idle without any error.
 * <p>
 * Fix, without cancelling anything: (1) add PhotonicsNH's own defines (its {@code ShaderHooks.standardDefines}, gated
 * on its own boot state) to the list the method passes to {@code ImmutableList.copyOf}, before any RETURN callback;
 * HDR's callback copies the incoming list ({@code builder.addAll}) and appends its entries, so they survive. (2) HDR
 * returns an ImmutableList, but PhotonicsNH later appends its PH_ defines to the SAME list
 * ({@code ShaderHooks.appendDefines}, "read only" error otherwise): in {@code Iris.loadExternalShaderpack} the list is
 * copied into an ArrayList before it reaches {@code new ShaderPack}. (The prepared-pack path already copies.)
 */
public final class PhotonicsHdrFix {

    private static final Logger LOG = LogManager.getLogger("NH Upscale");
    private static final String PHOTONICS = "PHOTONICS";
    private static Method standardDefines;
    private static boolean lookupFailed;
    private static String lastAddLog, lastCopyLog;
    /** Counters for test drivers / the module report. */
    public static volatile int added, copied;

    /** Fallback reloads PhotonicsNH asked for (one per newly blocked feature) / repeat reloads suppressed. */
    public static volatile int fallbackReloads, reloadsSuppressed;
    private static Method giBlocked, lampsBlocked, restirBlocked;
    private static boolean blockLookupFailed;
    private static String stateBefore = "";

    private PhotonicsHdrFix() {}

    /*
     * PhotonicsNH fallback reloads (Engine.passesFailed): it records the failed feature (ShaderHooks.blockGi /
     * blockLamps /
     * blockRestir) and calls Iris.reload() on the next tick. The block only takes effect when the pack is PARSED
     * (ShaderHooks.parseDirectives), but Angelica reuses a pack it parsed earlier when the settings key
     * (Iris.describeSettings) is unchanged ("Reusing shaderpack ... nothing it was read from has changed"), and the key
     * does not include PhotonicsNH's block state. The reload then gets the same pack, the same passes fail, and the GI
     * branch (no "already blocked" check) reloads again forever: 1,335 reloads, 3-5 FPS with Complementary HDR.
     * Fix: (1) the block state is part of the settings key, so a pack parsed before the block is never reused;
     * (2) a passesFailed call that blocks nothing new does not reload (at most one reload per fallback step).
     */

    /** "" when PhotonicsNH has no fallback active, else e.g. "gi,lamps". */
    public static String fallbackState() {
        if (giBlocked == null && !blockLookupFailed) {
            try {
                Class<?> c = Class.forName("obs07.photonics.hooks.ShaderHooks");
                giBlocked = c.getMethod("giBlocked");
                lampsBlocked = c.getMethod("lampsBlocked");
                restirBlocked = c.getMethod("restirBlocked");
            } catch (Throwable t) {
                blockLookupFailed = true;
                LOG.warn("NH Upscale module photonicsHdrFix: PhotonicsNH block state not readable: {}", t);
            }
        }
        if (blockLookupFailed) return "";
        StringBuilder sb = new StringBuilder();
        try {
            if ((Boolean) giBlocked.invoke(null)) sb.append("gi");
            if ((Boolean) lampsBlocked.invoke(null)) sb.append(sb.length() > 0 ? "," : "")
                .append("lamps");
            if ((Boolean) restirBlocked.invoke(null)) sb.append(sb.length() > 0 ? "," : "")
                .append("restir");
        } catch (Throwable t) {
            return "";
        }
        return sb.toString();
    }

    /**
     * Iris.describeSettings RETURN: the pack cache key includes PhotonicsNH's fallback state (unchanged if none).
     * Before that, the fallback is made per pack (see {@link #choosePack}).
     */
    public static String settingsKey(String key) {
        if (key != null) choosePack(key);
        String s = fallbackState();
        return s.isEmpty() || key == null ? key : key + "\nphotonicsFallback=" + s;
    }

    /*
     * Per-pack fallback memory. PhotonicsNH keeps its blocks (ShaderHooks.giBlocked/lampsBlocked/restirBlocked) for
     * the whole session and for every pack, and finds them again on every game start by failing: with Complementary
     * Unbound + Euphoria Patches its lighting pass never compiles (the pack's
     * photonics/modifiers/handheld_light_pulse_modifier.glsl includes heldLighting.glsl, which calls
     * GetTweakedSmoothLightmap from smoothLighting.glsl that is not included there), so every join loaded the pack 3
     * times (lamps fail -> reload, indirect light fails -> reload). Here the blocks are recorded per pack key (the
     * describeSettings key: pack name, its files' times, its settings, the environment defines; PH_ defines left out)
     * and applied before the pack is read: (1) a compile failure is remembered across sessions in
     * config/nhupscale-photonics-fallback.properties, so the next load starts in the fallback; (2) switching to a
     * pack with another name and nothing remembered clears the blocks, so Eclipse after Complementary gets its
     * indirect light back. A changed pack setting or pack file is a new key and retries.
     */
    private static final String MEMORY_FILE = "nhupscale-photonics-fallback.properties";
    private static final int MEMORY_MAX = 32;
    private static java.util.Properties memory;
    private static String curKey = "", curName = "";
    private static Field fGiReason, fLampsReason, fRestirReason;
    private static Method blockGiM, blockLampsM, blockRestirM;
    /** Counters for the module report: loads started from a remembered fallback / blocks cleared on a pack change. */
    public static volatile int fallbacksRemembered, fallbacksCleared, fallbacksStored;

    static String recordKey(String key) {
        StringBuilder sb = new StringBuilder();
        for (String line : key.split("\n")) {
            if (line.startsWith("#PH_")) continue; // PhotonicsNH appends these to the define list itself
            sb.append(line)
                .append('\n');
        }
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-1")
                .digest(
                    sb.toString()
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder h = new StringBuilder();
            for (byte b : d) h.append(String.format("%02x", b & 0xff));
            return h.toString();
        } catch (Exception e) {
            return Integer.toHexString(
                sb.toString()
                    .hashCode());
        }
    }

    private static boolean reflectBlocks() {
        if (blockGiM != null) return true;
        try {
            Class<?> c = Class.forName("obs07.photonics.hooks.ShaderHooks");
            blockGiM = c.getMethod("blockGi", String.class);
            blockLampsM = c.getMethod("blockLamps", String.class);
            blockRestirM = c.getMethod("blockRestir", String.class);
            fGiReason = c.getDeclaredField("giBlocked");
            fLampsReason = c.getDeclaredField("lampsBlocked");
            fRestirReason = c.getDeclaredField("restirBlocked");
            fGiReason.setAccessible(true);
            fLampsReason.setAccessible(true);
            fRestirReason.setAccessible(true);
            return true;
        } catch (Throwable t) {
            blockGiM = null;
            LOG.warn(
                "NH Upscale module photonicsHdrFix: PhotonicsNH fallback memory off, block methods not found: {}",
                t);
            return false;
        }
    }

    private static java.io.File memoryFile() {
        return new java.io.File("config", MEMORY_FILE);
    }

    private static java.util.Properties memory() {
        if (memory == null) {
            memory = new java.util.Properties();
            java.io.File f = memoryFile();
            if (f.isFile()) {
                try (java.io.Reader r = new java.io.InputStreamReader(
                    new java.io.FileInputStream(f),
                    java.nio.charset.StandardCharsets.UTF_8)) {
                    memory.load(r);
                } catch (Exception e) {
                    LOG.warn("NH Upscale module photonicsHdrFix: cannot read {}: {}", f, e.toString());
                }
            }
        }
        return memory;
    }

    private static void saveMemory() {
        java.io.File f = memoryFile();
        try (java.io.Writer w = new java.io.OutputStreamWriter(
            new java.io.FileOutputStream(f),
            java.nio.charset.StandardCharsets.UTF_8)) {
            memory.store(
                w,
                "NH Upscale: PhotonicsNH passes that failed to compile, per pack + settings key (time|blocks|pack|reason). Delete to retry.");
        } catch (Exception e) {
            LOG.warn("NH Upscale module photonicsHdrFix: cannot write {}: {}", f, e.toString());
        }
    }

    /** Session records (all failures) on top of the persisted ones (compile failures only). */
    private static final java.util.Map<String, String> session = new java.util.HashMap<>();

    /** describeSettings: a different pack (key) is about to be read; set PhotonicsNH's blocks for it. */
    private static synchronized void choosePack(String key) {
        if (!FoldConfig.photonicsRememberFallback || !reflectBlocks()) return;
        int nl = key.indexOf('\n');
        String name = nl < 0 ? key : key.substring(0, nl);
        String rk = recordKey(key);
        if (rk.equals(curKey)) return;
        boolean samePack = name.equals(curName);
        curKey = rk;
        curName = name;
        String rec = session.get(rk);
        boolean persisted = false;
        if (rec == null) {
            rec = memory().getProperty(rk);
            persisted = rec != null;
        }
        try {
            if (rec != null) {
                // time|blocks|pack|reason
                String[] p = rec.split("\\|", 4);
                String blocks = p.length > 1 ? p[1] : "", reason = p.length > 3 ? p[3] : "remembered";
                String why = reason + (persisted ? "; remembered by NH Upscale from an earlier session" : "");
                java.util.List<String> want = java.util.Arrays.asList(blocks.split(","));
                // exactly the recorded blocks (a block left from another pack is cleared); keep a live reason
                blockGiM.invoke(null, want.contains("gi") ? orElse(fGiReason.get(null), why) : null);
                blockLampsM.invoke(null, want.contains("lamps") ? orElse(fLampsReason.get(null), why) : null);
                blockRestirM.invoke(null, want.contains("restir") ? orElse(fRestirReason.get(null), why) : null);
                fallbacksRemembered++;
                LOG.info(
                    "NH Upscale module photonicsHdrFix: pack {}: PhotonicsNH fallback [{}] applied before the pack is read ({}, key {}); no fallback reloads needed",
                    name,
                    fallbackState(),
                    persisted ? "remembered in config/" + MEMORY_FILE : "failed earlier in this session",
                    rk.substring(0, 8));
            } else if (!samePack && !fallbackState().isEmpty()) {
                String was = fallbackState();
                blockGiM.invoke(null, (Object) null);
                blockLampsM.invoke(null, (Object) null);
                blockRestirM.invoke(null, (Object) null);
                fallbacksCleared++;
                LOG.info(
                    "NH Upscale module photonicsHdrFix: pack {}: PhotonicsNH fallback [{}] belonged to another pack, cleared (nothing remembered for this one)",
                    name,
                    was);
            }
        } catch (Throwable t) {
            LOG.warn("NH Upscale module photonicsHdrFix: PhotonicsNH fallback memory failed: {}", t.toString());
        }
    }

    /**
     * Test hook (claudetest "call"): forget this session's records and the current key, so the next load of a pack
     * takes its fallback from the file only, as at a game start.
     */
    public static synchronized String forgetSession() {
        int n = session.size();
        session.clear();
        memory = null; // re-read from disk
        curKey = "";
        return "forgot " + n
            + " session records; file "
            + memoryFile().getAbsolutePath()
            + (memoryFile().isFile() ? " exists" : " missing");
    }

    private static Object orElse(Object live, String why) {
        return live != null ? live : why;
    }

    /** passesFailed added a block: record it for the current pack key (persist compile/link failures). */
    private static synchronized void remember(String reason, Throwable error) {
        if (!FoldConfig.photonicsRememberFallback || curKey.isEmpty()) return;
        String blocks = fallbackState();
        String why = reason == null ? ""
            : reason.replace('|', '/')
                .replace('\n', ' ');
        String rec = System.currentTimeMillis() + "|" + blocks + "|" + curName.replace('|', '/') + "|" + why;
        session.put(curKey, rec);
        boolean compile = false;
        for (Throwable t = error; t != null && !compile; t = t.getCause()) {
            String m = String.valueOf(t.getMessage());
            compile = m.contains("Failed to compile") || m.contains("Failed to link");
        }
        if (!compile) return; // a runtime failure (memory, driver hiccup) is retried next session
        java.util.Properties m = memory();
        m.setProperty(curKey, rec);
        while (m.size() > MEMORY_MAX) { // drop the oldest
            String oldest = null;
            long t0 = Long.MAX_VALUE;
            for (String k : m.stringPropertyNames()) {
                long t;
                try {
                    t = Long.parseLong(
                        m.getProperty(k)
                            .split("\\|", 2)[0]);
                } catch (Exception e) {
                    t = 0;
                }
                if (t < t0) {
                    t0 = t;
                    oldest = k;
                }
            }
            m.remove(oldest);
        }
        saveMemory();
        fallbacksStored++;
        LOG.info(
            "NH Upscale module photonicsHdrFix: pack {}: compile failure, fallback [{}] remembered in config/{} (key {})",
            curName,
            blocks,
            MEMORY_FILE,
            curKey.substring(0, 8));
    }

    /*
     * Idle when unused. PhotonicsNH Engine.frame activates for every pack with photonics support: it allocates the
     * structure (GpuStore.create: 384 MiB for the 13-bit palette) and captures sections every frame (2 ms CPU, 40-100
     * MB/s garbage, TESR capture spikes) even when nothing reads the structure: indirect light and traced lamps off
     * (Directives.passesActive false, e.g. after the fallback above) and no pack program uses it
     * (Directives.structureReaders = programs whose source has root_uniform, counted while the pack is preprocessed,
     * before any frame). Engine.frame then takes the same path as for a pack without photonics: deactivate (frees the
     * buffers) and return.
     */
    private static Field fStructureReaders;
    private static Method mPassesActive, mIsEnabled;
    private static boolean idleLookupFailed;
    private static Object lastIdleLogged;
    /** Frames Engine.frame was skipped / pipelines found idle (module report). */
    public static volatile long idleFrames;
    public static volatile int idlePipelines;

    /** Engine.frame HEAD: true when this pipeline's Photonics structure would have no reader. */
    public static boolean structureUnused(Object directives) {
        if (directives == null || !FoldConfig.photonicsIdleWhenUnused || idleLookupFailed) return false;
        try {
            if (fStructureReaders == null) {
                Class<?> c = directives.getClass();
                fStructureReaders = c.getField("structureReaders");
                mPassesActive = c.getMethod("passesActive");
                mIsEnabled = c.getMethod("isEnabled");
            }
            // a pack without photonics: PhotonicsNH's own path already does the same
            if (!(Boolean) mIsEnabled.invoke(directives) || (Boolean) mPassesActive.invoke(directives)) return false;
            int readers = ((java.util.concurrent.atomic.AtomicInteger) fStructureReaders.get(directives)).get();
            if (readers > 0) return false;
            idleFrames++;
            if (lastIdleLogged != directives) {
                lastIdleLogged = directives;
                idlePipelines++;
                LOG.info(
                    "NH Upscale module photonicsHdrFix: Photonics idle for this pipeline: indirect light and traced lamps off and no program of the pack reads the structure (0 readers): no structure buffers, no section capture");
            }
            return true;
        } catch (Throwable t) {
            idleLookupFailed = true;
            LOG.warn("NH Upscale module photonicsHdrFix: Photonics idle check off: {}", t.toString());
            return false;
        }
    }

    /** Engine.frame HEAD: an active Photonics was switched off by the idle check (its buffers are freed). */
    public static void onIdleDeactivate() {
        LOG.info(
            "NH Upscale module photonicsHdrFix: Photonics deactivated (structure buffers and section capture freed): nothing reads the structure");
    }

    /** Engine.passesFailed HEAD. */
    public static void beforePassesFailed() {
        stateBefore = fallbackState();
    }

    /**
     * Engine.passesFailed RETURN: returns false when the reload it asked for must be cancelled (nothing new blocked).
     */
    public static boolean allowReload(String reason, Throwable error) {
        String after = fallbackState();
        if (!after.equals(stateBefore)) {
            fallbackReloads++;
            LOG.info(
                "NH Upscale module photonicsHdrFix: PhotonicsNH fallback [{}] -> [{}] ({}); the pack is re-read on reload (fallback key in the settings)",
                stateBefore,
                after,
                reason);
            remember(reason, error);
            return true;
        }
        reloadsSuppressed++;
        if (reloadsSuppressed <= 3 || Integer.bitCount(reloadsSuppressed) == 1) LOG.warn(
            "NH Upscale module photonicsHdrFix: PhotonicsNH asked for another reload with nothing new to switch off ([{}], {}); not reloading (suppressed {}x)",
            after,
            reason,
            reloadsSuppressed);
        return false;
    }

    private static boolean hasPhotonics(Iterable<?> list) {
        if (list == null) return false;
        for (Object o : list) {
            if (o instanceof StringPair && PHOTONICS.equals(((StringPair) o).getKey())) return true;
        }
        return false;
    }

    private static Method hook() {
        if (standardDefines == null && !lookupFailed) {
            try {
                standardDefines = Class.forName("obs07.photonics.hooks.ShaderHooks")
                    .getMethod("standardDefines", Iterable.class);
            } catch (Throwable t) {
                lookupFailed = true;
                LOG.warn("NH Upscale module photonicsHdrFix: PhotonicsNH ShaderHooks.standardDefines not found: {}", t);
            }
        }
        return standardDefines;
    }

    /** ModifyArg on the method's ImmutableList.copyOf(Collection): add PhotonicsNH's defines (no duplicates). */
    @SuppressWarnings("unchecked")
    public static Collection<StringPair> addDefines(Collection<StringPair> in) {
        if (in == null || hasPhotonics(in)) return in;
        Method m = hook();
        if (m == null) return in;
        try {
            Object out = m.invoke(null, in);
            if (out == in || !(out instanceof Iterable)) {
                logAdd(
                    "NH Upscale module photonicsHdrFix: PhotonicsNH is not ready (its Vulkan boot failed or is off), no defines added");
                return in;
            }
            Set<String> before = new HashSet<>();
            for (StringPair p : in) before.add(p.getKey());
            List<StringPair> result = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (Object o : (Iterable<Object>) out) {
                StringPair p = (StringPair) o;
                result.add(p);
                if (!before.contains(p.getKey())) {
                    names.add(
                        p.getValue() == null || p.getValue()
                            .isEmpty() ? p.getKey() : p.getKey() + "=" + p.getValue());
                }
            }
            added++;
            logAdd(
                "NH Upscale module photonicsHdrFix: added PhotonicsNH defines " + names
                    + " to the shader define list (GTNH-HDR's cancelling handler keeps them)");
            return result;
        } catch (Throwable t) {
            logAdd("NH Upscale module photonicsHdrFix: PhotonicsNH standardDefines failed: " + t);
            return in;
        }
    }

    /** ModifyVariable at the STORE of Iris.loadExternalShaderpack's environmentDefines: keep the list mutable. */
    public static Iterable<StringPair> mutable(Iterable<StringPair> defines) {
        if (defines == null || defines instanceof ArrayList || !hasPhotonics(defines)) return defines;
        List<StringPair> copy = new ArrayList<>();
        for (StringPair p : defines) copy.add(p);
        copied++;
        String msg = "NH Upscale module photonicsHdrFix: copied the define list (" + defines.getClass()
            .getSimpleName()
            + ", "
            + copy.size()
            + " entries) into an ArrayList so PhotonicsNH can add its PH_ defines";
        if (!msg.equals(lastCopyLog)) {
            lastCopyLog = msg;
            LOG.info(msg);
        }
        return copy;
    }

    private static void logAdd(String msg) {
        // Once per distinct outcome: the method runs on every pack (re)load, often twice.
        if (msg.equals(lastAddLog)) return;
        lastAddLog = msg;
        if (msg.contains("failed") || msg.contains("not ready")) LOG.warn(msg);
        else LOG.info(msg);
    }
}
