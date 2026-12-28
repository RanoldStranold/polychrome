package net.ranold.polychrome.compat;

import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.ChunkLightStorage;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.far.FarIngest;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

// distant horizons builds terrain the player never loads, colors that too. called by MixinDhLodDataBuilder
public final class DhChunks {

    private static final @Nullable VarHandle LIGHT = lightField();
    private static volatile boolean ingestFailed;

    private DhChunks() {
    }

    // any DH thread: every chunk it builds distant terrain from, also ones its own generator made and the game never
    // loaded. its block light is baked by now. never throws into DH
    public static void chunkProcessed(Object levelWrapper, Object chunkWrapper) {
        FarIngest ingest = Polychrome.farIngest();
        ClientLevel level = Minecraft.getInstance().level;
        if (ingest == null || level == null || ingestFailed) {
            return;
        }
        try {
            if (chunkWrapper instanceof ChunkWrapper chunk
                    && ((ILevelWrapper) levelWrapper).getDimensionName().equals(level.dimension().identifier().toString())) {
                ChunkAccess access = chunk.getChunk();
                // half generated copy of a chunk the game has loaded
                if (access instanceof ProtoChunk && level.getChunkSource().hasChunk(access.getPos().x(), access.getPos().z())) {
                    return;
                }
                ChunkLightStorage storage = (ChunkLightStorage) LIGHT.get(chunk);
                ingest.chunkGenerated(access, sy -> blockLight(storage, sy));
            }
        } catch (Throwable t) {
            ingestFailed = true;
            Polychrome.LOGGER.warn("Could not read Distant Horizons' chunks; terrain it generates keeps white light", t);
        }
    }

    private static byte @Nullable [] blockLight(@Nullable ChunkLightStorage storage, int sy) {
        int index = storage == null || storage.lightSections == null ? -1 : sy - (storage.minY >> 4);
        ChunkLightStorage.LightSection section = index < 0 || index >= storage.lightSections.length ? null : storage.lightSections[index];
        if (section == null || section.constantValue == 0) {
            return null;
        }
        byte[] out = new byte[2048];
        boolean any = false;
        for (int i = 0; i < 4096; i++) {
            int value = section.get(i & 15, i >> 8, (i >> 4) & 15) & 15;
            out[i >> 1] |= (byte) (value << ((i & 1) << 2));
            any |= value != 0;
        }
        return any ? out : null;
    }

    private static @Nullable VarHandle lightField() {
        try {
            return MethodHandles.privateLookupIn(ChunkWrapper.class, MethodHandles.lookup())
                    .findVarHandle(ChunkWrapper.class, "blockLightStorage", ChunkLightStorage.class);
        } catch (ReflectiveOperationException e) {
            return null;  // chunkProcessed warns once
        }
    }
}
