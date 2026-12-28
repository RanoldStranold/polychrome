package net.ranold.polychrome.mixin;

import net.minecraft.client.multiplayer.LevelLoadStatusManager;
import net.ranold.polychrome.Polychrome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// the join screen stays until light has its color, else the world shows up uncolored for a moment.
// require = 0: without it the screen just closes like vanilla
@Mixin(LevelLoadStatusManager.class)
public abstract class MixinLevelLoadStatusManager {

    // when vanilla was ready, 0 = not yet
    @Unique
    private long polychrome$readySince;
    @Unique
    private boolean polychrome$released;

    @Inject(method = "levelReady()Z", at = @At("RETURN"), cancellable = true, require = 0)
    private void polychrome$waitForColor(CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ() || this.polychrome$released) {
            return;
        }
        long now = System.nanoTime();
        if (this.polychrome$readySince == 0) {
            this.polychrome$readySince = now;
        }
        if (Polychrome.holdJoinScreen(now - this.polychrome$readySince)) {
            cir.setReturnValue(false);
        } else {
            this.polychrome$released = true;
        }
    }
}
