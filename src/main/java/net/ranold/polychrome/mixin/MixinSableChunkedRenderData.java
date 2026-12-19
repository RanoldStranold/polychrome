package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import dev.ryanhcode.sable.sublevel.render.vanilla.VanillaChunkedSubLevelRenderData;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.compat.SableCompat;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// sable sub-level chunk draws (sable 2.0.6): which sub-level and which plot section, for the ship shader uniforms.
// only applied with sable; require = 0, PolychromeMixinPlugin checks all three made it in
@Mixin(value = VanillaChunkedSubLevelRenderData.class, remap = false)
public abstract class MixinSableChunkedRenderData {

    @Shadow
    public abstract ClientSubLevel getSubLevel();

    @Inject(method = "renderChunkedSubLevel", require = 0, at = @At("HEAD"))
    private void polychrome$begin(RenderType layer, ShaderInstance shader, Matrix4f modelView, double camX, double camY, double camZ, CallbackInfo ci) {
        SableCompat.beginDraw(this.getSubLevel(), shader.getId());
    }

    // vertices are relative to the section origin
    @Inject(method = "renderChunkedSubLevel", require = 0, at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/VertexBuffer;bind()V"))
    private void polychrome$section(RenderType layer, ShaderInstance shader, Matrix4f modelView, double camX, double camY, double camZ, CallbackInfo ci,
            @Local SectionRenderDispatcher.RenderSection section) {
        BlockPos origin = section.getOrigin();
        Polychrome.volume().shipSection(origin.getX(), origin.getY(), origin.getZ());
    }

    @Inject(method = "renderChunkedSubLevel", require = 0, at = @At("TAIL"))
    private void polychrome$end(RenderType layer, ShaderInstance shader, Matrix4f modelView, double camX, double camY, double camZ, CallbackInfo ci) {
        Polychrome.volume().endShip(shader.getId());
    }
}
