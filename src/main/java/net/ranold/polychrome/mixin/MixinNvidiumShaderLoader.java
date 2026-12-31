package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.resources.ResourceLocation;
import net.ranold.polychrome.shader.ShaderPatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

// acedium (nvidium for neoforge) terrain shader source, after its own imports and defines. checked with javap, acedium 0.4.1
@Pseudo
@Mixin(targets = "me.cortex.nvidium.sodiumCompat.ShaderLoader", remap = false)
public abstract class MixinNvidiumShaderLoader {

    @ModifyReturnValue(method = "parse(Lnet/minecraft/resources/ResourceLocation;)Ljava/lang/String;", at = @At("RETURN"), require = 0)
    private static String polychrome$patch(String source, ResourceLocation id) {
        return ShaderPatcher.patchNvidium(id, source);
    }
}
