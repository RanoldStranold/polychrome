package net.ranold.polychrome.mixin;

import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.ranold.polychrome.compat.SableCompat;
import net.ranold.polychrome.gpu.MeshSync;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// mesh sync for sable sub-levels: their chunks are vanilla render sections (sodium draws the world). rebuild asked,
// compile task made (cancels the older one), mesh swapped in. plot sections only. only applied with sable
@Mixin(SectionRenderDispatcher.RenderSection.class)
public abstract class MixinShipRenderSection {

    @Shadow
    public abstract BlockPos getOrigin();

    // stamp of the newest compile task: older ones are cancelled and never swap in
    @Unique
    private volatile long polychrome$stamp;

    @Inject(method = "setDirty", require = 0, at = @At("HEAD"))
    private void polychrome$requested(boolean playerChanged, CallbackInfo ci) {
        BlockPos origin = this.getOrigin();
        if (SableCompat.inPlot(origin.getX() >> 4, origin.getZ() >> 4)) {
            MeshSync.rebuildRequested(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4, MeshSync.shipStamp(), playerChanged);
        }
    }

    @Inject(method = "createCompileTask", require = 0, at = @At("RETURN"))
    private void polychrome$taskCreated(RenderRegionCache regionCache, CallbackInfoReturnable<?> cir) {
        this.polychrome$stamp = MeshSync.shipStamp() + 1;
    }

    // render thread after the upload, or a builder thread for an empty section
    @Inject(method = "setCompiled", require = 0, at = @At("HEAD"))
    private void polychrome$landed(SectionRenderDispatcher.CompiledSection compiled, CallbackInfo ci) {
        BlockPos origin = this.getOrigin();
        if (SableCompat.inPlot(origin.getX() >> 4, origin.getZ() >> 4)) {
            MeshSync.meshLanded(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4, this.polychrome$stamp);
        }
    }
}
