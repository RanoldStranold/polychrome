package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.caffeinemc.mods.sodium.client.gl.shader.ShaderLoader;
import net.minecraft.resources.ResourceLocation;
import net.ranold.polychrome.shader.ShaderPatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// raw shader text before sodium resolves imports and defines (veil patches later, at GlShader)
@Mixin(value = ShaderLoader.class, remap = false)
public abstract class MixinSodiumShaderLoader {

    @ModifyReturnValue(method = "getShaderSource", at = @At("RETURN"))
    private static String polychrome$patch(String source, ResourceLocation name) {
        return ShaderPatcher.patch(name, source);
    }
}
