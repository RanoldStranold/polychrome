package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.ranold.polychrome.compat.DhCompat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// distant horizons reads its shaders straight from the jar here (no resource packs, its includes are filled in).
// checked with javap, dh 3.4.1 and 3.5.0. only applied with distant horizons
@Mixin(targets = "com.seibel.distanthorizons.common.render.openGl.glObject.shader.GlShader", remap = false)
public abstract class MixinDhShader {

    @ModifyReturnValue(method = "loadFile", at = @At("RETURN"), require = 0)
    private static String polychrome$patch(String source, String path, boolean absoluteFilePath) {
        return DhCompat.patchShader(path, source);
    }
}
