package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.Iris;
import net.coderbot.iris.gl.program.RetainedPrograms;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import com.gtnewhorizons.angelica.glsm.shader.ProgramBinaryCache;

import dev.whalestorm.nhupscale.fold.FoldConfig;

/**
 * Dynres pinning needs every Iris program compiled from source, because the sampling rewrite happens at
 * GlShader.createShader. Two Angelica caches skip that step: RetainedPrograms (linked programs kept across reloads,
 * keyed by the unrewritten sources) and the on-disk ProgramBinaryCache. While pinTargets is on, the retained-program
 * configuration gets a pin marker (a change flushes the pools) and the binary cache is not used for the pack, so
 * pinned programs are neither loaded from nor written to it. With pinTargets off, both calls are unchanged.
 */
@Mixin(value = Iris.class, remap = false)
public class MixinIris_Pin {

    @Redirect(
        method = "loadExternalShaderpack",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/gl/program/RetainedPrograms;useConfiguration(Ljava/lang/String;)V"),
        require = 1)
    private static void nhupscale$pinRetained(String settings) {
        RetainedPrograms.useConfiguration(
            dev.whalestorm.nhupscale.Features.dynresPin && FoldConfig.pinTargets && settings != null
                ? settings + "|nhu_pin"
                : settings);
    }

    @Redirect(
        method = "loadExternalShaderpack",
        at = @At(
            value = "INVOKE",
            target = "Lcom/gtnewhorizons/angelica/glsm/shader/ProgramBinaryCache;usePack(Ljava/lang/String;)V"),
        require = 1)
    private static void nhupscale$pinBinaryCache(String name) {
        ProgramBinaryCache.usePack(dev.whalestorm.nhupscale.Features.dynresPin && FoldConfig.pinTargets ? null : name);
    }
}
