package net.ranold.polychrome.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.ShaderInstance;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.PolychromeMixinPlugin;
import net.ranold.polychrome.compat.SableCompat;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// uniforms need the bound program, which exists only between apply and clear: vanilla shaders (entities, particles,
// block entities) get the volume, sable single-block draws their sub-level state. require = 0, PolychromeMixinPlugin
// checks both made it in. SableCompat only with sable (it links sable classes)
@Mixin(ShaderInstance.class)
public abstract class MixinShaderInstance {

    @Unique
    private int polychrome$program = -1;
    @Unique
    private int @Nullable [] polychrome$at;

    @Inject(method = "apply", require = 0, at = @At("TAIL"))
    private void polychrome$applied(CallbackInfo ci) {
        int program = ((ShaderInstance) (Object) this).getId();
        if (PolychromeMixinPlugin.SABLE && SableCompat.singleBlocks()) {
            // the matrices VertexBuffer.drawWithShader hands this shader
            Polychrome.volume().beginSingleBlocks(program, RenderSystem.getProjectionMatrix(), RenderSystem.getModelViewMatrix());
        } else {
            // per shader object: veil swaps in a new program id after recompiling, old ids get reused
            if (program != this.polychrome$program) {
                this.polychrome$program = program;
                this.polychrome$at = Polychrome.volume().vanillaLocations(program);
            }
            Polychrome.volume().applyVanilla(this.polychrome$at);
        }
    }

    // before clear unbinds the program: other users of the chunk shaders stay uncolored
    @Inject(method = "clear", require = 0, at = @At("HEAD"))
    private void polychrome$cleared(CallbackInfo ci) {
        if (PolychromeMixinPlugin.SABLE && SableCompat.singleBlocks()) {
            Polychrome.volume().endShip(((ShaderInstance) (Object) this).getId());
        }
    }
}
