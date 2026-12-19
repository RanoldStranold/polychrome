package net.ranold.polychrome.mixin;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import net.ranold.polychrome.Polychrome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// vanilla shaders are tinted only while the level draws (hand included), never in the GUI. checked with javap, 1.21.1
@Mixin(GameRenderer.class)
public abstract class MixinGameRendererLevel {

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void polychrome$levelStart(DeltaTracker deltaTracker, CallbackInfo ci) {
        Polychrome.levelRendering(true);
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void polychrome$levelEnd(DeltaTracker deltaTracker, CallbackInfo ci) {
        Polychrome.levelRendering(false);
    }
}
