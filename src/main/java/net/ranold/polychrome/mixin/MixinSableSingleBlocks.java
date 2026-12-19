package net.ranold.polychrome.mixin;

import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import dev.ryanhcode.sable.sublevel.render.dispatcher.VanillaSubLevelRenderDispatcher;
import net.minecraft.client.renderer.RenderType;
import net.ranold.polychrome.compat.SableCompat;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// sable single-block sub-levels (sable 2.0.6): one batch per layer, lit by the world where each one is. marks the
// draw; the program is bound only inside RenderType.draw (MixinShaderInstance). only applied with sable; require = 0,
// PolychromeMixinPlugin checks both made it in
@Mixin(value = VanillaSubLevelRenderDispatcher.class, remap = false)
public abstract class MixinSableSingleBlocks {

    @Inject(method = "renderAfterSections", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/RenderType;draw(Lcom/mojang/blaze3d/vertex/MeshData;)V"))
    private void polychrome$beginSingle(Iterable<ClientSubLevel> subLevels, double camX, double camY, double camZ, Matrix4f modelView,
            Matrix4f projection, float partialTicks, CallbackInfo ci) {
        SableCompat.singleBlocks(true);
    }

    @Inject(method = "renderAfterSections", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/RenderType;draw(Lcom/mojang/blaze3d/vertex/MeshData;)V", shift = At.Shift.AFTER))
    private void polychrome$endSingle(Iterable<ClientSubLevel> subLevels, double camX, double camY, double camZ, Matrix4f modelView,
            Matrix4f projection, float partialTicks, CallbackInfo ci) {
        SableCompat.singleBlocks(false);
    }
}
