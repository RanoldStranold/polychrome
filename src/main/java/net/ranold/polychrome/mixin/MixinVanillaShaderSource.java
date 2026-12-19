package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.preprocessor.GlslPreprocessor;
import com.mojang.blaze3d.shaders.Program;
import net.ranold.polychrome.shader.ShaderPatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.io.InputStream;
import java.util.List;

// vanilla core shaders (entities, particles, block entities, text...) as they compile: raw text before imports
// are resolved. checked with javap, 1.21.1
@Mixin(Program.class)
public abstract class MixinVanillaShaderSource {

    @WrapOperation(method = "compileShaderInternal", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/preprocessor/GlslPreprocessor;process(Ljava/lang/String;)Ljava/util/List;"))
    private static List<String> polychrome$patch(GlslPreprocessor preprocessor, String source, Operation<List<String>> original,
                                                 Program.Type type, String name, InputStream data, String sourceName, GlslPreprocessor same) {
        return original.call(preprocessor, type == Program.Type.VERTEX ? ShaderPatcher.patchVanilla(name, source) : source);
    }
}
