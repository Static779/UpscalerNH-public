package dev.whalestorm.nhupscale.settings;

import java.util.List;

import net.minecraft.client.resources.I18n;

import dev.whalestorm.nhupscale.NHUpscale;
import me.jellysquid.mods.sodium.client.gui.options.OptionPage;

/** Called by the video-settings mixin; isolates the mixin from the page's dependencies. */
public final class PerfPlusHook {

    private static boolean logged;

    private PerfPlusHook() {}

    /** An option of the Performance+ page (its storage is the page's own). */
    public static boolean ours(Object option) {
        try {
            return option instanceof me.jellysquid.mods.sodium.client.gui.options.Option
                && ((me.jellysquid.mods.sodium.client.gui.options.Option<?>) option)
                    .getStorage() instanceof PerfPlusPage.Storage;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Removes the strikethrough code (section sign + m) Angelica adds to unavailable rows; the grey stays. */
    public static String unstrike(String s) {
        return s == null ? null : s.replace((char) 0xA7 + "m", "");
    }

    @SuppressWarnings({ "rawtypes", "unchecked" })
    public static void addPage(List pages) {
        try {
            OptionPage page = PerfPlusPage.build();
            if (page == null) return;
            String perf = I18n.format("sodium.options.pages.performance");
            int at = pages.size();
            for (int i = 0; i < pages.size(); i++) {
                Object p = pages.get(i);
                if (p instanceof OptionPage && perf.equals(((OptionPage) p).getName())) at = i + 1;
            }
            pages.add(at, page);
            if (!logged) {
                logged = true;
                NHUpscale.LOG.info(
                    "Performance+ page added to Video Settings at tab {} ({} options)",
                    at,
                    page.getOptions()
                        .size());
            }
        } catch (Throwable t) {
            NHUpscale.LOG.error("Performance+ page not added", t);
        }
    }
}
