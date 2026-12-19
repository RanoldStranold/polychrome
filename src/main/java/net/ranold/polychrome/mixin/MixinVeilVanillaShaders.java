package net.ranold.polychrome.mixin;

import net.ranold.polychrome.shader.ShaderPatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

// veil (sable needs it) reads vanilla shaders again and recompiles them itself, past Program.compileShaderInternal:
// patch its copy too. source = imports resolved, before veil's processors. checked with javap, veil 4.6.0. only with veil
@Mixin(targets = "foundry.veil.impl.client.render.shader.processor.VanillaShaderProcessor", remap = false)
public abstract class MixinVeilVanillaShaders {

    @ModifyVariable(method = "modify", at = @At("HEAD"), argsOnly = true, ordinal = 1, require = 0)
    private static String polychrome$patch(String source) {
        return ShaderPatcher.patchVanilla("veil", source);
    }
}
