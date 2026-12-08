package dev.whalestorm.nhupscale.mixins.early;

import net.minecraft.client.Minecraft;
import net.minecraft.client.shader.Framebuffer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Lets us swap Minecraft's main framebuffer (the private field framebufferMc) during the world pass. */
@Mixin(Minecraft.class)
public interface MinecraftAccessor {

    @Accessor("framebufferMc")
    Framebuffer nhupscale$getMainFramebuffer();

    @Accessor("framebufferMc")
    void nhupscale$setMainFramebuffer(Framebuffer framebuffer);
}
