package net.ranold.polychrome.mixin;

import net.ranold.polychrome.compat.DhChunks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// every chunk distant horizons turns into distant terrain passes here, generated or loaded
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.core.dataObjects.transformers.LodDataBuilder", remap = false)
public abstract class MixinDhLodDataBuilder {

    @Inject(method = "createFromChunk(Lcom/seibel/distanthorizons/core/wrapperInterfaces/world/ILevelWrapper;Lcom/seibel/distanthorizons/core/wrapperInterfaces/chunk/IChunkWrapper;)Lcom/seibel/distanthorizons/core/dataObjects/fullData/sources/FullDataSourceV2;",
            at = @At("HEAD"), require = 0)
    private static void polychrome$chunkProcessed(@Coerce Object level, @Coerce Object chunk, CallbackInfoReturnable<?> cir) {
        DhChunks.chunkProcessed(level, chunk);
    }
}
