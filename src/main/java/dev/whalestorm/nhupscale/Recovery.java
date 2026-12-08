package dev.whalestorm.nhupscale;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.minecraft.client.Minecraft;

import dev.whalestorm.nhupscale.bridge.Dlss;
import dev.whalestorm.nhupscale.bridge.VulkanBridge;

/**
 * "Try again" instead of "off for the whole session".
 *
 * <p>
 * When a part turns itself off it calls {@link #failed}. That puts a warning in chat and schedules ONE
 * automatic retry 10 s later. If the retry fails as well the part stays off, and the chat line says how
 * to retry by hand: changing any NH Upscale setting or pressing an NH Upscale key calls
 * {@link #requestManualRetry}, which retries every part that is off AND in use (DLSS parts only while
 * the upscaler is DLSS, and so on). Failures that can't be fixed while the game runs (wrong OS, a driver
 * without a needed feature, a GPU without DLSS) are never retried; a manual retry only repeats why.
 *
 * <p>
 * A part that has run for {@link #STABLE_MS} after its automatic retry gets a fresh automatic retry for
 * its next, unrelated failure. A few seconds after any retry, chat says which parts are working again.
 *
 * <p>
 * Retries only ever run in {@link #tick}, which is called on the render thread (GL context current) at
 * the start of each world frame, never from another thread. Manual retries are at least 2 s apart.
 */
public final class Recovery {

    public enum Part {

        RENDER_SCALE("render scale"),
        MOTION("motion vectors"),
        BRIDGE("DLSS bridge"),
        DLSS("DLSS"),
        MIP_BIAS("sharp textures");

        public final String label;

        Part(String label) {
            this.label = label;
        }
    }

    static final long AUTO_RETRY_MS = 10_000L;
    static final long MANUAL_GAP_MS = 2_000L;
    /** Running this long after an automatic retry gives the part a fresh automatic retry. */
    static final long STABLE_MS = 120_000L;
    /** How long after a retry we look whether the part is back, for the "working again" line. */
    static final long OUTCOME_MS = 3_000L;
    static final String HOW_TO_RETRY = "To try again, change any NH Upscale setting (Mod Options) or press an NH Upscale key.";

    private static final int N = Part.values().length;
    private static final long[] failedAtMs = new long[N];
    private static final boolean[] autoPending = new boolean[N];
    private static final int[] autoAttempts = new int[N];
    /** Last failure can't be fixed while the game runs: never retried. */
    private static final boolean[] permanent = new boolean[N];
    private static final String[] lastReason = new String[N];
    /** Since when the part has been running again after an automatic retry (0 = not running / not tracked). */
    private static final long[] upSinceMs = new long[N];
    /** When to check whether a retried part is back (0 = no check pending). */
    private static final long[] outcomeAtMs = new long[N];
    private static volatile boolean manualRequested;
    private static volatile boolean automaticRetries = true;
    private static long lastManualMs;

    private Recovery() {}

    /**
     * The self-test turns automatic retries off, so a failure stays visible to its checks (a retry that
     * worked would otherwise hide it). Manual retries still work.
     */
    public static void setAutomaticRetries(boolean on) {
        automaticRetries = on;
        NHUpscale.LOG.info("NH Upscale: automatic retries {}", on ? "on" : "off");
    }

    /**
     * A part just turned itself off. Schedules its one automatic retry (if it may still have one) and puts
     * {@code reason} in chat with what happens next.
     *
     * @param reason    plain-language "what broke and what it means", or null for log only (another part
     *                  already explained it)
     * @param retryable false when retrying can't help (wrong OS, driver without a needed feature); the reason
     *                  must then carry its own hint
     */
    public static void failed(Part part, String reason, boolean retryable) {
        int i = part.ordinal();
        boolean auto;
        int attempts;
        synchronized (Recovery.class) {
            attempts = autoAttempts[i];
            auto = retryable && automaticRetries && attempts == 0;
            failedAtMs[i] = System.currentTimeMillis();
            autoPending[i] = auto;
            permanent[i] = !retryable;
            upSinceMs[i] = 0;
            outcomeAtMs[i] = 0; // a retry that fails is not "working again"
            if (reason != null) lastReason[i] = reason;
        }
        if (auto) NHUpscale.LOG.info("NH Upscale: {} will be retried once in {} s", part.label, AUTO_RETRY_MS / 1000);
        else if (!retryable)
            NHUpscale.LOG.info("NH Upscale: {} stays off (can't be fixed while the game runs)", part.label);
        else NHUpscale.LOG.info("NH Upscale: {} stays off until the player changes a setting", part.label);
        if (reason == null) return;
        String next;
        if (!retryable) next = "";
        else if (auto) next = " Trying again in 10 s.";
        else if (attempts == 0) next = " It stays off. " + HOW_TO_RETRY; // automatic retries are off (self-test)
        else next = " It failed again, so it stays off. " + HOW_TO_RETRY;
        ChatWarn.warn(part.name() + (auto ? ".first" : ".again"), reason + next + " " + ChatWarn.DETAILS);
    }

    /** The player changed a setting or pressed a key: retry what is off on the next world frame. */
    public static void requestManualRetry() {
        manualRequested = true;
    }

    /** Render thread, start of each world frame (before anything of ours draws). */
    public static void tick(Minecraft mc) {
        long now = System.currentTimeMillis();
        boolean manual = false;
        List<Part> due = null;
        synchronized (Recovery.class) {
            if (manualRequested && now - lastManualMs >= MANUAL_GAP_MS) {
                manualRequested = false;
                lastManualMs = now;
                manual = true;
                Arrays.fill(autoPending, false);
                Arrays.fill(autoAttempts, 0);
                Arrays.fill(upSinceMs, 0);
            } else {
                for (Part p : Part.values()) {
                    int i = p.ordinal();
                    if (autoPending[i] && now - failedAtMs[i] >= AUTO_RETRY_MS) {
                        autoPending[i] = false;
                        if (due == null) due = new ArrayList<>();
                        due.add(p);
                    }
                }
            }
        }
        if (manual) {
            manualRetry(mc, now);
            return;
        }
        if (due != null) {
            for (Part p : due) {
                // Already back (a setting change fixed it), or no longer used (the next setting change that
                // uses it again retries it): the slot is not spent.
                if (!isOff(p) || !inUse(p)) continue;
                synchronized (Recovery.class) {
                    autoAttempts[p.ordinal()]++;
                    outcomeAtMs[p.ordinal()] = now + OUTCOME_MS;
                }
                NHUpscale.LOG.info("NH Upscale: automatic retry of {}", p.label);
                reset(mc, p);
            }
        }
        watch(now);
    }

    private static void manualRetry(Minecraft mc, long now) {
        List<Part> retry = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Part p : Part.values()) {
            if (!isOff(p)) continue;
            if (!inUse(p)) {
                NHUpscale.LOG.info("NH Upscale: {} is off but not in use - not retried", p.label);
                continue;
            }
            String reason;
            boolean perm;
            synchronized (Recovery.class) {
                perm = permanent[p.ordinal()];
                reason = lastReason[p.ordinal()];
            }
            if (perm) {
                // Retrying can't help (and restarting the bridge for it would only stall the game): say why again.
                NHUpscale.LOG.info("NH Upscale: {} can't be fixed while the game runs - not retried", p.label);
                if (reason != null) ChatWarn.warn(p.name() + ".again", reason + " " + ChatWarn.DETAILS);
                continue;
            }
            retry.add(p);
            names.add(p.label);
        }
        if (retry.isEmpty()) return;
        // Let the outcome of this retry through even if the same lines were shown less than 30 s ago.
        for (Part p : retry) ChatWarn.forget(p.name() + ".");
        ChatWarn.forget("retry");
        ChatWarn.forget("backon");
        NHUpscale.LOG.info("NH Upscale: settings changed, retrying {}", names);
        ChatWarn.info("retry", "Retrying " + String.join(", ", names) + " ...");
        for (Part p : retry) {
            synchronized (Recovery.class) {
                outcomeAtMs[p.ordinal()] = now + OUTCOME_MS;
            }
            reset(mc, p);
        }
    }

    /** "Working again" lines, and a fresh automatic retry for parts that have run fine for a while. */
    private static void watch(long now) {
        List<String> back = null;
        for (Part p : Part.values()) {
            int i = p.ordinal();
            boolean off = isOff(p);
            synchronized (Recovery.class) {
                if (outcomeAtMs[i] != 0 && now >= outcomeAtMs[i]) {
                    outcomeAtMs[i] = 0;
                    if (!off) {
                        if (back == null) back = new ArrayList<>();
                        back.add(p.label);
                    }
                }
                if (autoAttempts[i] > 0 && !autoPending[i]) {
                    if (off) upSinceMs[i] = 0;
                    else if (upSinceMs[i] == 0) upSinceMs[i] = now;
                    else if (now - upSinceMs[i] >= STABLE_MS) {
                        autoAttempts[i] = 0;
                        upSinceMs[i] = 0;
                        NHUpscale.LOG
                            .info("NH Upscale: {} has run fine for a while - next failure retries again", p.label);
                    }
                }
            }
        }
        if (back != null) ChatWarn.info("backon", "Working again: " + String.join(", ", back) + ".");
    }

    /** Is this part currently turned off by a failure? */
    public static boolean isOff(Part p) {
        switch (p) {
            case RENDER_SCALE:
                return RenderScale.disabled();
            case MOTION:
                return MotionVectors.failed();
            case BRIDGE:
                return VulkanBridge.failed();
            case DLSS:
                return Dlss.failed();
            case MIP_BIAS:
                return MipBias.failed();
            default:
                return false;
        }
    }

    /** Would this part run with the current settings? Parts not in use are left alone. */
    static boolean inUse(Part p) {
        boolean dlss = UpscaleConfig.upscaler == UpscaleConfig.Upscaler.DLSS;
        switch (p) {
            case RENDER_SCALE:
                return UpscaleConfig.renderScale != 100;
            case MOTION:
                return dlss || UpscaleConfig.debugMotion;
            case BRIDGE:
                return dlss || UpscaleConfig.debugBridge;
            case DLSS:
                return dlss;
            case MIP_BIAS:
                return UpscaleConfig.mipBias;
            default:
                return false;
        }
    }

    private static void reset(Minecraft mc, Part p) {
        try {
            switch (p) {
                case RENDER_SCALE:
                    RenderScale.resetFailure();
                    break;
                case MOTION:
                    MotionVectors.resetFailure();
                    break;
                case BRIDGE:
                    VulkanBridge.restart(mc);
                    break;
                case DLSS:
                    // Only the missing NVIDIA file can change while the game runs; a fresh bridge context looks
                    // for it again. (GPU/driver problems are permanent and never get here.)
                    if (VulkanBridge.dlssProblem() != null && VulkanBridge.dlssProblemFixable()) {
                        VulkanBridge.restart(mc);
                    }
                    Dlss.resetFailure();
                    break;
                case MIP_BIAS:
                    MipBias.resetFailure();
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            NHUpscale.LOG.error("NH Upscale: retrying {} failed", p.label, t);
        }
    }
}
