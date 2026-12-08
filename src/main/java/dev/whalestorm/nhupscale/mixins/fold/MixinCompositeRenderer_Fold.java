package dev.whalestorm.nhupscale.mixins.fold;

import net.coderbot.iris.postprocess.CompositeRenderer;
import net.coderbot.iris.rendertarget.RenderTargets;
import net.coderbot.iris.shaderpack.texture.TextureStage;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.google.common.collect.ImmutableSet;
import com.gtnewhorizons.angelica.glsm.GLSMRasterizer;

import dev.whalestorm.nhupscale.fold.DynresPin;
import dev.whalestorm.nhupscale.fold.FoldModules;
import dev.whalestorm.nhupscale.fold.VrsManager;

/**
 * CompositeRenderer.renderAll hooks shared by VRS (fork 58ede9a6 + f00144bc) and dynres pinning: both need the pass
 * viewport, and two redirects of one call would conflict. Applied when either module is on; each part checks its own
 * module switch.
 */
@Mixin(value = CompositeRenderer.class, remap = false)
public abstract class MixinCompositeRenderer_Fold {

    @Shadow
    @Final
    private RenderTargets renderTargets;

    @Shadow
    @Final
    private TextureStage textureStage;

    @Unique
    private Object nhupscale$pass;
    @Unique
    private ImmutableSet<Integer> nhupscale$readsFromAlt;
    @Unique
    private int nhupscale$vx, nhupscale$vy, nhupscale$vw, nhupscale$vh;

    /** First read of the pass's viewWidth (the scaledWidth computation): remember the pass. */
    @Redirect(
        method = "renderAll",
        at = @At(
            value = "FIELD",
            target = "Lnet/coderbot/iris/postprocess/CompositeRenderer$Pass;viewWidth:I",
            opcode = 180, // GETFIELD
            ordinal = 0),
        require = 1)
    private int nhupscale$capturePass(@Coerce Object pass) {
        if (dev.whalestorm.nhupscale.Features.vrs || dev.whalestorm.nhupscale.Features.dynresPin) nhupscale$pass = pass;
        return ((CompositePassAccessor) pass).nhupscale$viewWidth();
    }

    @Redirect(
        method = "renderAll",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/rendertarget/RenderTargets;parityResolve(Lcom/google/common/collect/ImmutableSet;)Lcom/google/common/collect/ImmutableSet;"),
        require = 1)
    private ImmutableSet<Integer> nhupscale$captureAlt(RenderTargets targets, ImmutableSet<Integer> stageReadsFromAlt) {
        ImmutableSet<Integer> r = targets.parityResolve(stageReadsFromAlt);
        if (dev.whalestorm.nhupscale.Features.vrs) nhupscale$readsFromAlt = r;
        return r;
    }

    @Redirect(
        method = "renderAll",
        at = @At(value = "INVOKE", target = "Lcom/gtnewhorizons/angelica/glsm/GLSMRasterizer;glViewport(IIII)V"),
        require = 1)
    private void nhupscale$viewport(int x, int y, int w, int h) {
        if (dev.whalestorm.nhupscale.Features.vrs) {
            nhupscale$vx = x;
            nhupscale$vy = y;
            nhupscale$vw = w;
            nhupscale$vh = h;
        }
        if (FoldModules.dynresPinning && dev.whalestorm.nhupscale.Features.dynresPin) {
            dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.DYNRES_PIN]++;
            int[] v = DynresPin.viewport(x, y, w, h);
            if (v != null) {
                GLSMRasterizer.glViewport(v[0], v[1], v[2], v[3]);
                return;
            }
        }
        GLSMRasterizer.glViewport(x, y, w, h);
    }

    @Inject(
        method = "renderAll",
        at = @At(value = "INVOKE", target = "Lnet/coderbot/iris/postprocess/FullScreenQuadRenderer;renderQuad()V"),
        require = 1)
    private void nhupscale$vrsBegin(CallbackInfo ci) {
        if (!dev.whalestorm.nhupscale.Features.vrs || !FoldModules.vrs
            || nhupscale$pass == null
            || !VrsManager.configured()) return;
        dev.whalestorm.nhupscale.Features.calls[dev.whalestorm.nhupscale.Features.VRS]++;
        CompositePassAccessor p = (CompositePassAccessor) nhupscale$pass;
        int fullW = p.nhupscale$viewWidth(), fullH = p.nhupscale$viewHeight();
        // The fork passed renderPass.viewportScale.scale(); the viewport width is (int) (viewWidth * scale).
        float scale = fullW > 0 && nhupscale$vw != fullW ? (float) nhupscale$vw / fullW : 1f;
        ImmutableSet<Integer> alt = nhupscale$readsFromAlt;
        int color = alt != null && alt.contains(0) ? renderTargets.get(0)
            .getAltTexture()
            : renderTargets.get(0)
                .getMainTexture();
        int hand = VrsManager.handDepthCopied() && renderTargets.getDepthTextureNoHand() != null
            ? renderTargets.getDepthTextureNoHand()
                .getTextureId()
            : 0;
        VrsManager.beginFullscreenPass(
            nhupscale$stageName(),
            p.nhupscale$name(),
            scale,
            nhupscale$vx != 0 || nhupscale$vy != 0,
            fullW,
            fullH,
            nhupscale$vw,
            nhupscale$vh,
            renderTargets.getDepthTexture(),
            hand,
            color);
    }

    @Inject(
        method = "renderAll",
        at = @At(
            value = "INVOKE",
            target = "Lnet/coderbot/iris/postprocess/FullScreenQuadRenderer;renderQuad()V",
            shift = At.Shift.AFTER),
        require = 1)
    private void nhupscale$vrsEnd(CallbackInfo ci) {
        if (dev.whalestorm.nhupscale.Features.vrs && FoldModules.vrs) VrsManager.endPass();
    }

    /** The stage name the fork stored from the constructor: begin, prepare, deferred, composite. */
    @Unique
    private String nhupscale$stageName() {
        if (textureStage == TextureStage.DEFERRED) return "deferred";
        if (textureStage == TextureStage.COMPOSITE_AND_FINAL) return "composite";
        if (textureStage == TextureStage.BEGIN) return "begin";
        if (textureStage == TextureStage.PREPARE) return "prepare";
        return "";
    }
}
