package dev.whalestorm.nhupscale.mixins.fold;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads the package-private CompositeRenderer$Pass fields the VRS hook needs. */
@Mixin(targets = "net.coderbot.iris.postprocess.CompositeRenderer$Pass", remap = false)
public interface CompositePassAccessor {

    @Accessor("name")
    String nhupscale$name();

    @Accessor("viewWidth")
    int nhupscale$viewWidth();

    @Accessor("viewHeight")
    int nhupscale$viewHeight();
}
