package net.ranold.polychrome.mixin;

import com.mojang.renderpearl.backend.opengl.GlProgram;
import net.ranold.polychrome.gpu.TexelBinds;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// new programs may get texture ids of closed ones
@Mixin(GlProgram.class)
public abstract class MixinGlProgram {

    @Inject(method = "setupBindGroupLayouts", at = @At("RETURN"))
    private void polychrome$newTextures(CallbackInfo ci) {
        TexelBinds.clear();
    }
}
