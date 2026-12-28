package net.ranold.polychrome.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

// vanilla renderer: marks lava with a block light coordinate above 240, the lightmap clamps it
@Mixin(FluidRenderer.class)
public abstract class MixinFluidRenderer {

    // must match polychrome_vanilla.glsl
    @Unique
    private static final int LAVA_LIGHT = 255;

    @WrapOperation(method = "tesselate", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/block/FluidRenderer;getLightCoords(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)I"))
    private int polychrome$markLava(FluidRenderer renderer, BlockAndTintGetter level, BlockPos pos, Operation<Integer> original,
            @Local(argsOnly = true) FluidState fluid) {
        int light = original.call(renderer, level, pos);
        // only fully lit: the clamp would brighten anything less
        return fluid.is(FluidTags.LAVA) && (light & 0xFFFF) == 240 ? light & 0xFFFF0000 | LAVA_LIGHT : light;
    }
}
