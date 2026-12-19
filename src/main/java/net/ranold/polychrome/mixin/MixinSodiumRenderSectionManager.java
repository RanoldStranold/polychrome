package net.ranold.polychrome.mixin;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.ranold.polychrome.gpu.MeshSync;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

// when sodium is asked to rebuild a section and when a new mesh swaps in, for MeshSync. only added with sodium
// (PolychromeMixinPlugin), require = 0: a sodium update that moves these just turns the sync off
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class MixinSodiumRenderSectionManager {

    // only reached for a built section, the ones that get a new mesh
    @Inject(method = "scheduleRebuild", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager;upgradePendingUpdate(Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSection;I)Z"))
    private void polychrome$rebuildRequested(int x, int y, int z, boolean important, CallbackInfo ci) {
        try {
            MeshSync.rebuildRequested(x, y, z, ((RenderSectionManager) (Object) this).getFrame(), important);
        } catch (LinkageError e) {
            MeshSync.fail(e);
        }
    }

    @Inject(method = "updateWithResult", require = 0, at = @At("HEAD"))
    private void polychrome$meshLanded(Viewport viewport, RenderSection section, ChunkBuildOutput output,
            List<RenderSection> touched, CallbackInfoReturnable<Integer> cir) {
        try {
            MeshSync.meshLanded(section.getChunkX(), section.getChunkY(), section.getChunkZ(), output.submitTime);
        } catch (LinkageError e) {
            MeshSync.fail(e);
        }
    }
}
