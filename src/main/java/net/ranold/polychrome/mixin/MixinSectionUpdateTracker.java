package net.ranold.polychrome.mixin;

import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Util;
import net.ranold.polychrome.gpu.ChunkGate;
import net.ranold.polychrome.gpu.MeshSync;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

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

    // only asked for sections without a mesh, and again every frame until it is true
    @Inject(method = "hasAllNeighbors", require = 0, at = @At("RETURN"), cancellable = true)
    private void polychrome$waitForColor(net.minecraft.client.multiplayer.ClientLevel level, long section, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && !ChunkGate.mayBuild(SectionPos.x(section), SectionPos.z(section))) {
            cir.setReturnValue(false);
        }
    }
}
