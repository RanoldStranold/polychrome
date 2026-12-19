package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import net.ranold.polychrome.gpu.MeshSync;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// when sodium is asked to rebuild a section and when a new mesh swaps in, for MeshSync. require = 0 and checked by
// PolychromeMixinPlugin: a sodium update that moves these just turns the sync off
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class MixinSodiumRenderSectionManager {

    @Shadow
    private int frame;

    // every request, built or not: sable sub-level stamps (MeshSync.noteFrame)
    @Inject(method = "scheduleRebuild", require = 0, at = @At("HEAD"))
    private void polychrome$noteFrame(int x, int y, int z, boolean important, CallbackInfo ci) {
        MeshSync.noteFrame(this.frame);
    }

    // only reached for a built section, the ones that get a new mesh
    @Inject(method = "scheduleRebuild", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager;upgradePendingUpdate(Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSection;I)Z"))
    private void polychrome$rebuildRequested(int x, int y, int z, boolean important, CallbackInfo ci) {
        try {
            MeshSync.rebuildRequested(x, y, z, this.frame, important);
        } catch (LinkageError e) {
            MeshSync.fail(e);
        }
    }

    // mesh outputs only (sort outputs carry no new light). runs in setupTerrain's uploadChunks
    @WrapOperation(method = "processChunkBuildResults", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager;updateSectionInfo(Lnet/caffeinemc/mods/sodium/client/render/chunk/RenderSection;Lnet/caffeinemc/mods/sodium/client/render/chunk/data/BuiltSectionInfo;)Z"))
    private boolean polychrome$meshLanded(RenderSectionManager manager, RenderSection section, BuiltSectionInfo info,
            Operation<Boolean> original, @Local ChunkBuildOutput output) {
        try {
            MeshSync.meshLanded(section.getChunkX(), section.getChunkY(), section.getChunkZ(), output.submitTime);
        } catch (LinkageError e) {
            MeshSync.fail(e);
        }
        return original.call(manager, section, info);
    }
}
