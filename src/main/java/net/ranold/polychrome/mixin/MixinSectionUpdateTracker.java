package net.ranold.polychrome.mixin;

import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.util.Util;
import net.ranold.polychrome.gpu.MeshSync;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// vanilla renderer asked to rebuild a section, for MeshSync. only added without sodium (PolychromeMixinPlugin).
// stamp = Util.getNanos, the clock vanilla's compile tasks start from
@Mixin(SectionUpdateTracker.class)
public abstract class MixinSectionUpdateTracker {

    // only sections inside the view area: the call is skipped for the others
    @Inject(method = "setDirty", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/SectionUpdateTracker$SectionDirtyState;setDirty(Z)V"))
    private void polychrome$rebuildRequested(int x, int y, int z, boolean playerChanged, CallbackInfo ci) {
        MeshSync.rebuildRequested(x, y, z, Util.getNanos(), playerChanged);
    }
}
