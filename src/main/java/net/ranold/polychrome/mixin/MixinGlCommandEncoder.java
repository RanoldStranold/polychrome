package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.ranold.polychrome.gpu.TexelBinds;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// skip attaching the light buffers to a texel texture that already reads them
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlCommandEncoder")
public abstract class MixinGlCommandEncoder {

    private static final int GL_TEXTURE_BUFFER = 35882;

    @WrapOperation(method = "setupDraw", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL33C;glBindTexture(II)V"))
    private void polychrome$texelTexture(int target, int texture, Operation<Void> original) {
        if (target == GL_TEXTURE_BUFFER) {
            TexelBinds.bound(texture);
        }
        original.call(target, texture);
    }

    @WrapOperation(method = "setupDraw", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL33C;glTexBuffer(III)V"))
    private void polychrome$attachOnce(int target, int format, int buffer, Operation<Void> original) {
        if (TexelBinds.attach(buffer)) {
            original.call(target, format, buffer);
        }
    }
}
