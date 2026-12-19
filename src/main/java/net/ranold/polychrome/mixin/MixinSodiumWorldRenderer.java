package net.ranold.polychrome.mixin;

import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.minecraft.client.Camera;
import net.ranold.polychrome.Polychrome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// once per frame after sodium swapped in new meshes (MeshSync releases) and before any terrain draw. priority: after
// sable's setupTerrain tail, which swaps in sub-level meshes
@Mixin(value = SodiumWorldRenderer.class, remap = false, priority = 1100)
public abstract class MixinSodiumWorldRenderer {

    @Inject(method = "setupTerrain", at = @At("RETURN"))
    private void polychrome$frame(Camera camera, Viewport viewport, boolean spectator, boolean updateChunksImmediately, CallbackInfo ci) {
        Polychrome.onFrame(camera.getPosition());
    }
}
