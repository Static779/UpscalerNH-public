package dev.whalestorm.nhupscale;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;

/**
 * Short "[NH Upscale] ..." lines in chat when part of the mod turns itself off (and how to fix it).
 *
 * <p>
 * Any thread may call {@link #warn} / {@link #info}: the line is logged at once and queued. The queue
 * is shown on the client tick, only once a player exists, so lines raised while a world loads (or on
 * the render thread) are not lost and never touch a null player. Limits: the same key at most once per
 * 30 s, and at most 6 chat lines per 60 s; everything that is dropped is still in the log. With
 * {@code chatWarnings=false} nothing goes to chat, only to the log.
 */
public final class ChatWarn {

    /** Ending for warnings without a more specific hint. */
    public static final String DETAILS = "(details: logs/fml-client-latest.log)";

    static final long KEY_GAP_MS = 30_000L;
    static final long WINDOW_MS = 60_000L;
    static final int MAX_PER_WINDOW = 6;
    /** Queue cap and age limit, so a long stay in the main menu can't pile lines up. */
    private static final int MAX_QUEUED = 12;
    private static final long MAX_AGE_MS = 5 * 60_000L;

    private static final Object LOCK = new Object();
    private static final ArrayDeque<Line> QUEUE = new ArrayDeque<>();
    private static final Map<String, Long> LAST_BY_KEY = new HashMap<>();
    private static final ArrayDeque<Long> SHOWN = new ArrayDeque<>();

    private static final class Line {

        final boolean warn;
        final String text;
        final long queuedMs;

        Line(boolean warn, String text, long queuedMs) {
            this.warn = warn;
            this.text = text;
            this.queuedMs = queuedMs;
        }
    }

    private ChatWarn() {}

    /** Registers the tick handler that shows the queued lines (client side, once). */
    public static void register() {
        if (instance == null) instance = new ChatWarn();
        refresh();
    }

    private static ChatWarn instance;
    private static boolean registered;

    /**
     * The tick handler is registered only while chat lines can be shown (setting chatWarnings and the feature switch
     * on); otherwise it is unregistered and lines go to the log only. Client thread.
     */
    public static void refresh() {
        if (instance == null) return;
        boolean want = UpscaleConfig.chatWarnings && Features.chatWarnings;
        if (want == registered) return;
        if (want) FMLCommonHandler.instance()
            .bus()
            .register(instance);
        else {
            FMLCommonHandler.instance()
                .bus()
                .unregister(instance);
            synchronized (LOCK) {
                QUEUE.clear();
            }
        }
        registered = want;
    }

    /** Something turned itself off or is broken. */
    public static void warn(String key, String message) {
        add(true, key, message);
    }

    /** Good news / status (aqua). */
    public static void info(String key, String message) {
        add(false, key, message);
    }

    /**
     * Forgets when lines whose key starts with {@code prefix} were last shown, so the next one is shown even
     * within 30 s (used when the player retries: the outcome must not be swallowed). The 6-per-minute cap
     * still applies.
     */
    public static void forget(String prefix) {
        synchronized (LOCK) {
            LAST_BY_KEY.keySet()
                .removeIf(k -> k.startsWith(prefix));
        }
    }

    /** Short form of an exception for chat: class name and the start of its message. */
    public static String brief(Throwable t) {
        if (t == null) return "unknown error";
        String msg = t.getMessage();
        String name = t.getClass()
            .getSimpleName();
        if (msg == null || msg.isEmpty()) return name;
        if (msg.length() > 90) msg = msg.substring(0, 87) + "...";
        return name + ": " + msg;
    }

    private static void add(boolean warn, String key, String message) {
        if (warn) NHUpscale.LOG.warn("[chat] {}", message);
        else NHUpscale.LOG.info("[chat] {}", message);
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            Long last = LAST_BY_KEY.get(key);
            if (last != null && now - last < KEY_GAP_MS) {
                NHUpscale.LOG.info("[chat] not shown (same message less than 30 s ago): {}", key);
                return;
            }
            LAST_BY_KEY.put(key, now);
            if (!UpscaleConfig.chatWarnings || !Features.chatWarnings) return; // log only
            QUEUE.addLast(new Line(warn, message, now));
            while (QUEUE.size() > MAX_QUEUED) {
                NHUpscale.LOG.info("[chat] not shown (too many waiting): {}", QUEUE.pollFirst().text);
            }
        }
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent e) {
        if (e.phase != TickEvent.Phase.END) return;
        Features.calls[Features.CHAT_WARNINGS]++;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.thePlayer == null) return;
        List<Line> show = null;
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            if (QUEUE.isEmpty()) return;
            if (!UpscaleConfig.chatWarnings || !Features.chatWarnings) {
                QUEUE.clear(); // switched off while lines were waiting; they are in the log already
                return;
            }
            for (Iterator<Long> it = SHOWN.iterator(); it.hasNext();) {
                if (now - it.next() >= WINDOW_MS) it.remove();
            }
            while (!QUEUE.isEmpty()) {
                Line l = QUEUE.pollFirst();
                if (now - l.queuedMs > MAX_AGE_MS) {
                    NHUpscale.LOG.info("[chat] not shown (too old): {}", l.text);
                } else if (SHOWN.size() >= MAX_PER_WINDOW) {
                    NHUpscale.LOG.info("[chat] not shown (more than {} lines a minute): {}", MAX_PER_WINDOW, l.text);
                } else {
                    SHOWN.addLast(now);
                    if (show == null) show = new ArrayList<>();
                    show.add(l);
                }
            }
        }
        if (show == null) return;
        for (Line l : show) {
            String prefix = l.warn ? EnumChatFormatting.YELLOW + "[NH Upscale] " + EnumChatFormatting.RESET
                : EnumChatFormatting.AQUA + "[NH Upscale] ";
            try {
                mc.thePlayer.addChatMessage(new ChatComponentText(prefix + l.text));
            } catch (Throwable t) {
                NHUpscale.LOG.warn("could not show a chat line", t);
            }
        }
    }
}
