package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.ranold.polychrome.Polychrome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

// acedium binds its own programs, so the light volume goes along every time
@Pseudo
@Mixin(targets = "me.cortex.nvidium.gl.shader.Shader", remap = false)
public abstract class MixinNvidiumShader {

    @WrapOperation(method = "bind()V", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL20;glUseProgram(I)V"), require = 0)
    private void polychrome$bindVolume(int program, Operation<Void> original) {
        original.call(program);
        Polychrome.volume().bind(program);
    }
}
