package dev.whalestorm.nhupscale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;

import cpw.mods.fml.client.registry.ClientRegistry;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.InputEvent;

/**
 * Two keybinds, unbound by default (set them in Options > Controls, category "NH Upscale"):
 * cycle the render scale preset, and switch FSR1 / bilinear for side-by-side comparison.
 */
public class KeyHandler {

    private static final String CATEGORY = "NH Upscale";
    private final KeyBinding cycleScale = new KeyBinding("Cycle render scale", 0, CATEGORY);
    private final KeyBinding switchUpscaler = new KeyBinding("Switch upscaler (FSR1 / DLSS / bilinear)", 0, CATEGORY);

    public void register() {
        ClientRegistry.registerKeyBinding(cycleScale);
        ClientRegistry.registerKeyBinding(switchUpscaler);
        instance = this;
        refresh();
    }

    private static KeyHandler instance;
    private static boolean registered;

    /** The key-input handler is registered only while NH Upscale is on (master switch). Client thread. */
    public static void refresh() {
        if (instance == null) return;
        boolean want = Features.master;
        if (want == registered) return;
        if (want) cpw.mods.fml.common.FMLCommonHandler.instance()
            .bus()
            .register(instance);
        else cpw.mods.fml.common.FMLCommonHandler.instance()
            .bus()
            .unregister(instance);
        registered = want;
    }

    @SubscribeEvent
    public void onKey(InputEvent.KeyInputEvent event) {
        if (cycleScale.isPressed()) {
            // Native -> Ultra Quality -> Quality -> Balanced -> Performance -> Ultra Performance -> Native
            int i = 0;
            for (int k = 0; k < 6; k++)
                if (UpscaleConfig.QUALITY_NAMES[k].equalsIgnoreCase(UpscaleConfig.quality)) i = k;
            int next = (i + 1) % 6;
            UpscaleConfig.quality = UpscaleConfig.QUALITY_NAMES[next];
            UpscaleConfig.renderScale = UpscaleConfig.QUALITY_SCALES[next];
            UpscaleConfig.save();
            say("Quality: " + UpscaleConfig.quality + " (" + UpscaleConfig.renderScale + "%)");
            Recovery.requestManualRetry();
        }
        if (switchUpscaler.isPressed()) {
            // FSR1 -> DLSS -> BILINEAR -> FSR1. DLSS at 100% render scale = DLAA.
            UpscaleConfig.upscaler = UpscaleConfig.upscaler == UpscaleConfig.Upscaler.FSR1 ? UpscaleConfig.Upscaler.DLSS
                : UpscaleConfig.upscaler == UpscaleConfig.Upscaler.DLSS ? UpscaleConfig.Upscaler.BILINEAR
                    : UpscaleConfig.Upscaler.FSR1;
            UpscaleConfig.save();
            say("Upscaler: " + UpscaleConfig.upscaler.name());
            Recovery.requestManualRetry();
        }
    }

    private static void say(String msg) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer != null) {
            mc.thePlayer.addChatMessage(new ChatComponentText(EnumChatFormatting.AQUA + "[NH Upscale] " + msg));
        }
    }
}
