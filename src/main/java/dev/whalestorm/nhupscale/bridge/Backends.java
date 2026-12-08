package dev.whalestorm.nhupscale.bridge;

import java.util.Locale;

import org.lwjgl.opengl.GL11;

import dev.whalestorm.nhupscale.NHUpscale;
import dev.whalestorm.nhupscale.UpscaleConfig;

/**
 * Picks the temporal upscaler backend: config {@code backend} = Auto | DLSS | FSR. Auto: an NVIDIA RTX card gets
 * DLSS; every other GPU (AMD, Intel, NVIDIA GTX) gets FSR, whose API then picks the newest version the GPU can run
 * (FSR 4 on Radeon RX 6000 and newer). Same on Linux, where FSR comes from the libraries {@link FsrBackend} lists
 * (player's own FSR 4, bundled FSR 4, bundled FSR 3.1).
 *
 * <p>
 * Decided before the Vulkan bridge starts (the FSR device asks for extra Vulkan features) from the OpenGL vendor and
 * renderer strings, on the render thread.
 */
public final class Backends {

    private static UpscalerBackend current;
    private static String chosenFor;
    public static String reason = "not chosen yet";

    private Backends() {}

    /** The backend for the current setting (decides on first use). */
    public static UpscalerBackend current() {
        if (current == null || !UpscaleConfig.backend.equals(chosenFor)) choose();
        return current;
    }

    /** True when the backend already chosen is FSR; never chooses (no GL calls), false before the first choice. */
    public static boolean chosenFsr() {
        return current == FsrBackend.INSTANCE;
    }

    public static boolean isFsr() {
        return current() == FsrBackend.INSTANCE;
    }

    private static void choose() {
        UpscalerBackend before = current;
        current = wanted();
        chosenFor = UpscaleConfig.backend;
        if (current != before) NHUpscale.LOG.info("Upscaler backend: {} ({})", current.name(), reason);
    }

    private static UpscalerBackend wanted() {
        String setting = UpscaleConfig.backend.toLowerCase(Locale.ROOT);
        boolean supported = NativeBridge.platform() != null; // Windows x64 or Linux x86_64
        if (setting.equals("dlss")) {
            reason = "set to DLSS";
            return DlssBackend.INSTANCE;
        }
        if (setting.equals("fsr")) {
            if (!supported) {
                reason = "set to FSR, but this OS has no FSR library: using DLSS";
                return DlssBackend.INSTANCE;
            }
            reason = "set to FSR";
            return FsrBackend.INSTANCE;
        }
        String vendor = glString(GL11.GL_VENDOR), renderer = glString(GL11.GL_RENDERER);
        boolean nvidia = vendor.toLowerCase(Locale.ROOT)
            .contains("nvidia");
        boolean rtx = nvidia && renderer.toUpperCase(Locale.ROOT)
            .contains("RTX");
        if (rtx || !supported) {
            reason = "auto: " + vendor + " / " + renderer + (rtx ? " is an NVIDIA RTX card" : " (no FSR on this OS)");
            return DlssBackend.INSTANCE;
        }
        reason = "auto: " + vendor + " / " + renderer + " is not an NVIDIA RTX card";
        return FsrBackend.INSTANCE;
    }

    private static String glString(int name) {
        try {
            String s = GL11.glGetString(name);
            return s == null ? "?" : s;
        } catch (Throwable t) {
            return "?";
        }
    }
}
