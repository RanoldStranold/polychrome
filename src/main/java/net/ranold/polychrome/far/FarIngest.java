package net.ranold.polychrome.far;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.field.HueField;
import net.ranold.polychrome.field.HueWorker;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntFunction;

// distant color for chunks the player never loads (distant horizons). own hue field on its own thread.
// sections are published in part at once, complete when their 4 side neighbors came
public final class FarIngest {

    // done chunks are dropped above this
    private static final int KEEP_CHUNKS = 1024;
    // above this the oldest go too, done or not
    private static final int MAX_CHUNKS = 4096;

    private final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private final HueField field = new HueField();
    private final FarColors far;
    private final Thread thread;
    private volatile boolean running = true;

    // oldest first: x, z, min section y, section count
    private final LongArrayFIFOQueue chunks = new LongArrayFIFOQueue();
    private final LongOpenHashSet columns = new LongOpenHashSet();
    // every column that ever came, with how far it was generated
    private final Long2ByteOpenHashMap seen = new Long2ByteOpenHashMap();
    private int nextSweep = KEEP_CHUNKS;
    private volatile long chunksSeen, sectionsPublished, sectionsPartial;
    private volatile boolean busy;
    // time spent on the caller's thread (DH workers)
    private final LongAdder callerNanos = new LongAdder(), callerCalls = new LongAdder();

    public FarIngest(FarColors far) {
        this.far = far;
        this.field.trackFar();
        this.thread = new Thread(this::run, "Polychrome distant color ingest");
        this.thread.setDaemon(true);
        this.thread.setPriority(Thread.MIN_PRIORITY);
        this.thread.start();
    }

    // any thread, copies block light + sources. light: a section y's block light as nibbles in game order, null = dark
    public void chunkGenerated(ChunkAccess chunk, IntFunction<byte @Nullable []> lightOf) {
        long start = System.nanoTime();
        int cx = chunk.getPos().x, cz = chunk.getPos().z;
        int minSectionY = chunk.getMinSection();
        LevelChunkSection[] sections = chunk.getSections();
        byte[][] light = new byte[sections.length][];
        @SuppressWarnings("unchecked")
        PalettedContainer<BlockState>[] palettes = new PalettedContainer[sections.length];
        it.unimi.dsi.fastutil.ints.Int2IntMap[] rules = new it.unimi.dsi.fastutil.ints.Int2IntMap[sections.length];
        HueField.Blocks[] blocks = new HueField.Blocks[sections.length];
        for (int i = 0; i < sections.length; i++) {
            light[i] = lightOf.apply(minSectionY + i);
            LevelChunkSection section = sections[i];
            if (light[i] != null && section != null && section.maybeHas(state -> state.getLightEmission() > 0)) {
                palettes[i] = section.getStates().copy();
                // this chunk only, reading neighbors could load or gen them
                rules[i] = HueWorker.ruleSources(section, cx, minSectionY + i, cz, (x, y, z) -> (x >> 4) == cx && (z >> 4) == cz
                        && y >= chunk.getMinBuildHeight() && y < chunk.getMaxBuildHeight() ? chunk.getBlockState(new net.minecraft.core.BlockPos(x, y, z)) : null);
            }
            blocks[i] = HueWorker.blocksOf(section, light[i] != null, palettes[i]);
        }
        byte generated = (byte) chunk.getPersistedStatus().getIndex();
        this.tasks.add(() -> {
            // distant horizons can send its own half generated copy after the finished chunk
            if (this.seen.containsKey(column(cx, cz)) && generated < this.seen.get(column(cx, cz))) {
                return;
            }
            this.seen.put(column(cx, cz), generated);
            for (int i = 0; i < light.length; i++) {
                this.field.loadSection(cx, minSectionY + i, cz, light[i], HueWorker.sources(palettes[i], rules[i]), blocks[i]);
            }
            this.track(cx, cz, minSectionY, light.length);
        });
        this.callerNanos.add(System.nanoTime() - start);
        this.callerCalls.add(sections.length);
    }

    private void track(int cx, int cz, int minSectionY, int count) {
        if (this.columns.add(column(cx, cz))) {
            this.chunks.enqueue(column(cx, cz));
            this.chunks.enqueue(((long) minSectionY << 32) | count);
            this.chunksSeen++;
        }
    }

    private static long column(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    public void shutdown() {
        this.running = false;
        this.thread.interrupt();
    }

    private void run() {
        int[] cells = new int[FarTable.CELLS];
        while (this.running) {
            try {
                Runnable task = this.tasks.take();
                this.busy = true;
                while (task != null) {
                    task.run();
                    task = this.tasks.poll();
                }
                while (this.field.process(4096)) {
                }
                this.field.drainDirty(key -> this.publish(key, cells));
                this.field.drainFarDirty(key -> this.publish(key, cells));
                if (this.chunks.size() / 2 > this.nextSweep) {
                    this.sweep();
                }
                // dropping old chunks leaves their neighbors incomplete, those dont get published
                while (this.field.process(4096)) {
                }
                this.field.drainDirty(key -> { });
                this.field.drainFarDirty(key -> { });
                this.busy = !this.tasks.isEmpty();
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                Polychrome.LOGGER.error("Distant color ingest failed", t);
            }
        }
    }

    private void sweep() {
        int before = this.chunks.size() / 2, left = before;
        for (int n = 0; n < before && left > KEEP_CHUNKS; n++) {
            long pos = this.chunks.dequeueLong(), range = this.chunks.dequeueLong();
            int cx = (int) (pos >> 32), cz = (int) pos;
            if (left <= MAX_CHUNKS && !this.isDone(cx, cz)) {
                this.chunks.enqueue(pos);
                this.chunks.enqueue(range);
                continue;
            }
            left--;
            this.drop(cx, cz, (int) (range >> 32), (int) range);
        }
        this.nextSweep = Math.max(KEEP_CHUNKS, left) + 128;
    }

    // neighbors came, and theirs: nothing needs this chunk anymore
    private boolean isDone(int cx, int cz) {
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = Math.abs(dx) - 2; dz <= 2 - Math.abs(dx); dz++) {
                if (!this.seen.containsKey(column(cx + dx, cz + dz))) {
                    return false;
                }
            }
        }
        return true;
    }

    private void drop(int cx, int cz, int minY, int count) {
        this.columns.remove(column(cx, cz));
        for (int i = 0; i < count; i++) {
            this.field.unloadSection(cx, minY + i, cz);
        }
    }

    private void publish(long key, int[] cells) {
        if (!this.field.packFar(key, cells)) {
            return;
        }
        if (this.field.isSurrounded(key)) {
            this.far.publish(key, cells.clone());
            this.sectionsPublished++;
        } else {
            // some neighbors never come: what is known already, replaced once they do
            this.far.publishPartial(key, cells.clone());
            this.sectionsPartial++;
        }
    }

    // diagnostics
    public boolean cameFinished(int cx, int cz) {
        return this.seen.get(column(cx, cz)) >= ChunkStatus.FULL.getIndex();
    }

    // diagnostics
    public boolean isBusy() {
        return this.busy || !this.tasks.isEmpty();
    }

    public String stats() {
        return "generated chunks seen " + this.chunksSeen + ", sections published " + this.sectionsPublished + " and in part " + this.sectionsPartial
                + ", kept " + this.field.loadedSections() + " sections, caller thread " + this.callerNanos.sum() / 1_000_000 + " ms for "
                + this.callerCalls.sum() + " sections";
    }
}
