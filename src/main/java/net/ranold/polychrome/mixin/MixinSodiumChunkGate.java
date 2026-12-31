package net.ranold.polychrome.mixin;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.minecraft.world.level.ChunkPos;
import net.ranold.polychrome.gpu.ChunkGate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// chunks sodium wants to add wait here for their color, see ChunkGate. only added when sodium has all three methods
// (PolychromeMixinPlugin), a chunk held without the release would never show
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class MixinSodiumChunkGate {

    @Unique
    private final LongLinkedOpenHashSet polychrome$waiting = new LongLinkedOpenHashSet();

    @Shadow
    public abstract void onChunkAdded(int x, int z);

    @Inject(method = "onChunkAdded(II)V", at = @At("HEAD"), cancellable = true)
    private void polychrome$hold(int x, int z, CallbackInfo ci) {
        if (!ChunkGate.mayBuild(x, z)) {
            this.polychrome$waiting.add(ChunkPos.asLong(x, z));
            ci.cancel();
        }
    }

    // never added, so nothing to remove
    @Inject(method = "onChunkRemoved(II)V", at = @At("HEAD"), cancellable = true)
    private void polychrome$dropped(int x, int z, CallbackInfo ci) {
        if (this.polychrome$waiting.remove(ChunkPos.asLong(x, z))) {
            ChunkGate.dropped(ChunkPos.asLong(x, z));
            ci.cancel();
        }
    }

    // once per frame, before sodium adds and removes chunks
    @Inject(method = "beforeSectionUpdates()V", at = @At("RETURN"))
    private void polychrome$release(CallbackInfo ci) {
        if (this.polychrome$waiting.isEmpty()) {
            return;
        }
        LongArrayList colored = new LongArrayList();
        for (LongIterator it = this.polychrome$waiting.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            if (ChunkGate.mayBuild(ChunkPos.getX(key), ChunkPos.getZ(key))) {
                it.remove();
                colored.add(key);
            }
        }
        for (int i = 0; i < colored.size(); i++) {
            this.onChunkAdded(ChunkPos.getX(colored.getLong(i)), ChunkPos.getZ(colored.getLong(i)));
        }
    }
}
