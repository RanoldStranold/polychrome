package net.ranold.polychrome.mixin;

import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.SectionPos;
import net.ranold.polychrome.gpu.MeshSync;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// vanilla swaps in a section's new mesh, for MeshSync. only added without sodium (PolychromeMixinPlugin).
// render thread after drawing (upload callback), or a builder thread for meshes with no geometry
@Mixin(SectionRenderDispatcher.RenderSection.class)
public abstract class MixinRenderSection {

    @Shadow
    public abstract long getSectionNode();

    @Inject(method = "setSectionMesh", require = 0, at = @At("HEAD"))
    private void polychrome$meshLanded(SectionMesh mesh, CallbackInfoReturnable<SectionMesh> cir) {
        // no geometry (EMPTY has no start time): nothing drawn that could show old light
        long start = mesh instanceof CompiledSectionMesh compiled ? compiled.getCompileTaskStartTime() : Long.MAX_VALUE;
        long node = this.getSectionNode();
        MeshSync.meshLanded(SectionPos.x(node), SectionPos.y(node), SectionPos.z(node), start);
    }

    // mesh dropped (section moved in the view area): its old light is gone too
    @Inject(method = "reset", require = 0, at = @At("HEAD"))
    private void polychrome$reset(CallbackInfo ci) {
        long node = this.getSectionNode();
        MeshSync.meshLanded(SectionPos.x(node), SectionPos.y(node), SectionPos.z(node), Long.MAX_VALUE);
    }
}
