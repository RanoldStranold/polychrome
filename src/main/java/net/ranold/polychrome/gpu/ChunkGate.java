package net.ranold.polychrome.gpu;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.field.HueWorker;

// a new chunk's terrain is built once its light has color, else it shows up uncolored for a moment. render thread
public final class ChunkGate {

    private static final boolean ON = !Boolean.getBoolean("polychrome.noChunkGate");
    // a chunk shows after this no matter what
    private static final long LIMIT = 10_000_000_000L;

    // passed, until unloaded
    private static final LongOpenHashSet READY = new LongOpenHashSet();
    // chunk -> waiting since
    private static final Long2LongOpenHashMap WAITING = new Long2LongOpenHashMap();
    // new in WAITING, the worker does not know yet
    private static final LongArrayList ASKED = new LongArrayList();
    // in WAITING, all color handed to the volume, at most its upload is left
    private static final LongOpenHashSet SOLVED = new LongOpenHashSet();
    private static long waited, waitNanos, longest, timeouts;

    private ChunkGate() {
    }

    // asked again every frame until true. only for chunks whose neighbors are loaded: their light reaches in
    public static boolean mayBuild(int cx, int cz) {
        HueWorker worker = Polychrome.worker();
        ClientLevel level = Minecraft.getInstance().level;
        if (!ON || worker == null || level == null || !Polychrome.tintEnabled()) {
            return true;
        }
        long key = ChunkPos.pack(cx, cz);
        if (READY.contains(key)) {
            return true;
        }
        if (!WAITING.containsKey(key)) {
            if (!anyLight(level, cx, cz)) {
                READY.add(key);
                return true;
            }
            WAITING.put(key, System.nanoTime());
            ASKED.add(key);
            return false;
        }
        long time = System.nanoTime() - WAITING.get(key);
        boolean colored = SOLVED.contains(key) && !Polychrome.volume().uploadsPending(cx, cz, level.getMinSectionY(), level.getSectionsCount());
        if (!colored && time < LIMIT) {
            return false;
        }
        WAITING.remove(key);
        if (!SOLVED.remove(key)) {
            worker.unwatch(key);
        }
        READY.add(key);
        waited++;
        waitNanos += time;
        longest = Math.max(longest, time);
        timeouts += colored ? 0 : 1;
        return true;
    }

    // once per frame, after the light changes went to the worker (a chunk is settled only with its light in) and right
    // before the volume takes in new color: a busy worker publishes all the time, waiting until nothing comes takes seconds
    public static void onFrame(HueWorker worker) {
        for (Long key = worker.pollSettled(); key != null; key = worker.pollSettled()) {
            if (WAITING.containsKey(key.longValue())) {
                SOLVED.add(key.longValue());
            }
        }
        for (int i = 0; i < ASKED.size(); i++) {
            long key = ASKED.getLong(i);
            if (WAITING.containsKey(key)) {
                worker.watch(ChunkPos.getX(key), ChunkPos.getZ(key));
            }
        }
        ASKED.clear();
    }

    private static boolean anyLight(ClientLevel level, int cx, int cz) {
        var light = level.getLightEngine().getLayerListener(LightLayer.BLOCK);
        for (int sy = level.getMinSectionY(); sy <= level.getMaxSectionY(); sy++) {
            DataLayer layer = light.getDataLayerData(SectionPos.of(cx, sy, cz));
            if (layer != null && !layer.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    public static void unloaded(long key) {
        READY.remove(key);
        dropped(key);
    }

    // nobody asks for it any more (sodium lets go of a chunk when a neighbor unloads): the wait starts over next time
    public static void dropped(long key) {
        SOLVED.remove(key);
        if (WAITING.remove(key) != WAITING.defaultReturnValue() && Polychrome.worker() != null) {
            Polychrome.worker().unwatch(key);
        }
    }

    public static void reset() {
        READY.clear();
        WAITING.clear();
        ASKED.clear();
        SOLVED.clear();
    }

    // diagnostics
    public static String stats() {
        return String.format(java.util.Locale.ROOT, "%d chunks waited for color, %.0f ms on average, longest %.0f ms, %d hit the limit, %d waiting now",
                waited, waitNanos / 1e6 / Math.max(1, waited), longest / 1e6, timeouts, WAITING.size());
    }
}
