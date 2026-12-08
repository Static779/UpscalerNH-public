package dev.whalestorm.nhupscale.bridge;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Headless Linux test of the real JNI bridge + the real FSR library chain (FsrLibraries), run by headless_host
 * (native/test-linux/run.sh) with an EGL/llvmpipe GL context current on this thread and lavapipe as the Vulkan device.
 *
 * <p>
 * args: libnhupscale_native.so, bundled FSR 4 .so (or "-"), bundled FSR 3.1 .so (or "-"), own-FSR-4 dir for
 * $RX_FSR4_DIR (or "-"). Prints "NHLT ..." lines; exit 0 = every check passed.
 */
public final class BridgeHeadlessTest {

    static native void fillInputs(int fbo, int w, int h);

    static native double[] readOutput(int fbo, int w, int h);

    static native String renderer();

    static int failures;

    static void check(String name, boolean ok, String detail) {
        System.out.println("NHLT " + (ok ? "PASS " : "FAIL ") + name + " | " + detail);
        if (!ok) failures++;
    }

    static File opt(String a) {
        return "-".equals(a) ? null : new File(a);
    }

    public static int run(String[] args) {
        System.out.println("NHLT GL " + renderer());
        System.load(new File(args[0]).getAbsolutePath());
        Map<String, String> env = new HashMap<>();
        if (args.length > 3 && !"-".equals(args[3])) env.put("RX_FSR4_DIR", args[3]);
        List<FsrLibraries.Candidate> list = FsrLibraries
            .candidates("linux", new File("build-linux/game"), "", env, opt(args[1]), opt(args[2]), null,
                FsrLibraries.fsr4Blocker(0, null));
        for (FsrLibraries.Candidate c : list) System.out.println(
            "NHLT candidate " + c.label + " file=" + c.file + " legacy=" + c.legacy + (c.skip == null ? "" : " skip=" + c.skip));
        NativeBridge.upscalerSupport(true);
        long ctx = NativeBridge.create(new File("build-linux/ngx-data").getAbsolutePath());
        String err = NativeBridge.error(ctx);
        System.out.println("NHLT info " + NativeBridge.info(ctx));
        System.out.println("NHLT ngx " + NativeBridge.ngxStatus(ctx));
        check("bridge create (GL memory/semaphore fd import, Vulkan device by UUID)", err.isEmpty(), err);
        if (!err.isEmpty()) return 1;
        System.out.println("NHLT vendor 0x" + Integer.toHexString(NativeBridge.vendorId(ctx)));

        int rw = 640, rh = 360, ow = 1280, oh = 720;
        boolean resized = NativeBridge.resize(ctx, rw, rh, ow, oh);
        check("shared images " + rw + "x" + rh + " -> " + ow + "x" + oh, resized, NativeBridge.error(ctx));
        if (!resized) return 1;

        FsrLibraries.Log log = new FsrLibraries.Log() {

            @Override
            public void info(String m) {
                System.out.println("NHLT log INFO " + m);
            }

            @Override
            public void warn(String m) {
                System.out.println("NHLT log WARN " + m);
            }
        };
        FsrLibraries.Chain chain = new FsrLibraries.Chain(list, true);
        boolean loaded = chain.next(ctx, null, log);
        // Same fall-through as FsrBackend.create: a library that loads but cannot create gives way to the next.
        boolean created = false;
        while (loaded) {
            long size = NativeBridge.fsrRenderSize(ctx, ow, oh, 1);
            System.out.println("NHLT renderSize(Quality) " + (size >>> 32) + "x" + (size & 0xffffffffL));
            created = NativeBridge.createFsr(ctx, 0, "");
            System.out.println("NHLT messages " + NativeBridge.fsrMessages(ctx).replace('\n', '|'));
            if (created || !chain.hasNext()) break;
            loaded = chain.next(ctx, "creating the upscaler failed: " + NativeBridge.error(ctx), log);
        }
        check("an FSR library loaded", loaded, chain.label.isEmpty() ? String.valueOf(chain.problem) : chain.label);
        check("FSR context created", created, created ? NativeBridge.fsrStatus(ctx) : NativeBridge.error(ctx));
        if (!created) return 1;

        int prepareFbo = NativeBridge.glObject(ctx, 4), outputFbo = NativeBridge.glObject(ctx, 5);
        float[] v = new float[12];
        boolean allOk = true;
        int frames = 4;
        for (int f = 0; f < frames; f++) {
            fillInputs(prepareFbo, rw, rh);
            v[0] = 0.25f * (f % 2 == 0 ? 1 : -1); // jitter
            v[1] = -0.25f;
            v[2] = 16.7f;
            v[3] = f == 0 ? 1 : 0; // reset
            v[4] = rw;
            v[5] = rh;
            v[6] = 0.05f;
            v[7] = 1000f;
            v[8] = 1.2f;
            v[9] = -1f; // no sharpening
            v[10] = 0;
            v[11] = 1f;
            boolean ok = NativeBridge.evaluateFsr(ctx, v);
            if (!ok) System.out.println("NHLT evaluate error " + NativeBridge.error(ctx));
            allOk &= ok;
        }
        System.out.println("NHLT messages " + NativeBridge.fsrMessages(ctx).replace('\n', '|'));
        check(frames + " FSR dispatches submitted", allOk, "frames=" + NativeBridge.frames(ctx));
        double[] o = readOutput(outputFbo, ow, oh);
        String stats = String.format(
            "mean R=%.3f G=%.3f B=%.3f, R>0.5 %.1f%%, R<0.1 %.1f%%, glError=%d",
            o[0],
            o[1],
            o[2],
            100 * o[3],
            100 * o[4],
            (int) o[5]);
        // Input: half the pixels orange (1, 0.5, 0), half black. An upscaled image keeps roughly that balance.
        boolean looksUpscaled = o[0] > 0.3 && o[0] < 0.7 && o[2] < 0.1 && o[3] > 0.25 && o[4] > 0.25 && o[5] == 0;
        check("FSR output is the upscaled checkerboard (not black, not garbage)", looksUpscaled, stats);
        NativeBridge.destroyFsr(ctx);
        NativeBridge.fsrUnload(ctx);
        NativeBridge.destroy(ctx);
        check("teardown", true, "destroyed");
        System.out.println("NHLT SUMMARY failures=" + failures + " library=" + chain.label);
        return failures == 0 ? 0 : 1;
    }
}
