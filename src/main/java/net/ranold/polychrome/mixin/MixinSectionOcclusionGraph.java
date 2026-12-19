package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.SectionPos;
import net.ranold.polychrome.gpu.MeshSync;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// vanilla marks an empty, never built section EMPTY without setSectionMesh: it draws nothing, so held color for it
// can go. optional: missing, that color waits for the hold cap. only added without sodium (PolychromeMixinPlugin)
@Mixin(SectionOcclusionGraph.class)
public abstract class MixinSectionOcclusionGraph {

    @WrapOperation(method = "runUpdates", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;updateUploadTime()V"))
    private void polychrome$markedEmpty(SectionRenderDispatcher.RenderSection section, Operation<Void> original) {
        original.call(section);
        long node = section.getSectionNode();
        MeshSync.markedEmpty();
        MeshSync.meshLanded(SectionPos.x(node), SectionPos.y(node), SectionPos.z(node), Long.MAX_VALUE);
    }
}
