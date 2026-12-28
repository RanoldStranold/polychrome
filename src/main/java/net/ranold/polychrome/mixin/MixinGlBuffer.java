package net.ranold.polychrome.mixin;

import net.ranold.polychrome.gpu.GlHandle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlBuffer")
public abstract class MixinGlBuffer implements GlHandle {

    @Shadow
    public abstract int handle();

    @Override
    public int polychrome$handle() {
        return this.handle();
    }
}
