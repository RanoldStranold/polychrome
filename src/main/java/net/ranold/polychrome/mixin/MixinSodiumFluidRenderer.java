package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.DefaultFluidRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.Material;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.builder.ChunkMeshBufferBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// marks lava quads in a material bit sodium does not use, the terrain shader skips the tint there.
// one renderer per build thread. require = 0: lava gets tinted again
@Mixin(value = DefaultFluidRenderer.class, remap = false)
public abstract class MixinSodiumFluidRenderer {

    // must match ShaderPatcher
    @Unique
    private static final int LAVA_BIT = 0x80;

    @Unique
    private boolean polychrome$lava;

    @Inject(method = "render", require = 0, at = @At("HEAD"))
    private void polychrome$isLava(CallbackInfo ci, @Local(argsOnly = true) FluidState fluid) {
        this.polychrome$lava = fluid.is(FluidTags.LAVA);
    }

    @WrapOperation(method = "writeQuad", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/builder/ChunkMeshBufferBuilder;push([Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/format/ChunkVertexEncoder$Vertex;Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/material/Material;)V"))
    private void polychrome$markLava(ChunkMeshBufferBuilder buffer, ChunkVertexEncoder.Vertex[] vertices, Material material,
            Operation<Void> original) {
        if (this.polychrome$lava) {
            buffer.push(vertices, material.bits() | LAVA_BIT);
        } else {
            original.call(buffer, vertices, material);
        }
    }
}
