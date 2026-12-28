package net.ranold.polychrome.far;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import net.minecraft.world.phys.Vec3;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.gpu.LightVolume;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// distant color for LOD mods: owns the FarTable, keeps it on the GPU, saves it with the world. voxy: one plain GL
// SSBO (voxy is plain GL). distant horizons: a texel buffer through the game's pipeline (works on vulkan too).
// render thread only, except publish() (hue worker)
public final class FarColors {

    // distant horizons' terrain pipeline gets this (MixinRenderPipelineBuilder), must match shaders/dh/far_colors.glsl
    public static final String UNIFORM = "CL_Far";
    public static final BindGroupLayout LAYOUT = BindGroupLayout.builder()
            .withUniform(UNIFORM, UniformType.TEXEL_BUFFER, GpuFormat.R32_UINT)
            .build();

    // voxy uses 0-6
    public static final int BINDING = 9;
    // per frame budget for applying arrived colors, rest waits
    private static final long APPLY_NANOS_PER_FRAME = 1_000_000L;
    private static final int RECENTER_PER_FRAME = 16_384;
    private static final long SAVE_INTERVAL_NANOS = 300_000_000_000L;
    // store slots copied per frame while saving, 40 bytes each
    private static final int SAVE_PER_FRAME = 8_192;
    // dirty entries closer than this get uploaded as one range
    private static final int RUN_GAP = 16;

    // ifAbsent: only where nothing is stored yet (from the save, or known in part)
    private record Update(int generation, long key, int @Nullable [] cells, boolean ifAbsent, boolean fromDisk) {
    }

    private final ConcurrentLinkedQueue<Update> incoming = new ConcurrentLinkedQueue<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Polychrome distant color IO");
        thread.setDaemon(true);
        return thread;
    });
    private final Object saveLock = new Object();

    private FarTable table = new FarTable(0);
    private volatile int generation;
    // generation whose file is read, its sections all queued
    private volatile int readGeneration = -1;
    private @Nullable Path file;
    private boolean changedSinceSave;
    private long lastSave = System.nanoTime();
    // save being collected, see onFrame
    private long @Nullable [] saveKeys;
    private int @Nullable [] saveCells;
    private int savePos;

    private record SaveRoom(long[] keys, int[] cells) {
    }

    private java.util.concurrent.@Nullable CompletableFuture<SaveRoom> saveRoom;

    // diagnostics
    private long frameNanos, maxFrameNanos, frames;
    private String worstFrame = "none";
    private int uploadCalls, uploadInts;

    private int buffer;
    // pipeline mode: same contents, as a game buffer
    private final boolean pipeline;
    private @Nullable GpuBuffer gpu;
    // data slots the GPU buffer has room for
    private int bufferSlots;
    private final int[] header = new int[FarTable.HEADER_INTS];
    private boolean headerWritten;

    public FarColors(boolean pipeline) {
        this.pipeline = pipeline;
    }

    public boolean pipeline() {
        return this.pipeline;
    }

    // from the hue worker, null = light went out
    public void publish(long key, int @Nullable [] cells) {
        this.incoming.add(new Update(this.generation, key, cells, false, false));
    }

    // color of a section at the edge of what was generated: better than white, never over a complete one
    public void publishPartial(long key, int[] cells) {
        this.incoming.add(new Update(this.generation, key, cells, true, false));
    }

    // starts empty, loads the save in the background
    public void open(@Nullable Path file, int lowestSectionY) {
        this.close();
        BitSet stale = this.table.dirtyDir();
        this.table = new FarTable(lowestSectionY);
        this.table.dirtyDir().or(stale);
        this.file = file;
        if (file == null) {
            return;
        }
        int generation = this.generation;
        this.io.execute(() -> {
            try {
                long start = System.nanoTime();
                int count = FarFile.load(file, (key, cells) -> this.incoming.add(new Update(generation, key, cells, true, true)));
                if (count > 0) {
                    Polychrome.LOGGER.info("Loaded distant light color for {} sections in {} ms from {}", count,
                            (System.nanoTime() - start) / 1_000_000, file);
                }
            } catch (Exception e) {
                Polychrome.LOGGER.warn("Could not load distant light color from {}", file, e);
            }
            this.readGeneration = generation;
        });
    }

    // saves on this thread so it isnt lost on exit, then forgets everything
    public void close() {
        // read first, then apply: the other way round could miss the last sections
        boolean read = this.readGeneration == this.generation;
        this.applyIncoming(Long.MAX_VALUE);
        if (this.file != null && read && (this.changedSinceSave || this.saveKeys != null)) {
            this.save(this.file, this.table.snapshotKeys());
        }
        this.generation++;
        this.incoming.clear();
        // last dimension's columns emptied on the GPU
        BitSet stale = this.table.occupiedColumns();
        stale.or(this.table.dirtyDir());
        this.table = new FarTable(this.table.lowY());
        this.table.dirtyDir().or(stale);
        this.file = null;
        this.saveKeys = null;
        this.saveCells = null;
        this.saveRoom = null;
        this.changedSinceSave = false;
        this.headerWritten = false;
    }

    private void save(Path file, long[] keys) {
        int[] cells = this.table.snapshotCells(keys);
        synchronized (this.saveLock) {
            try {
                FarFile.save(file, keys, cells);
            } catch (Exception e) {
                Polychrome.LOGGER.warn("Could not save distant light color to {}", file, e);
            }
        }
        this.changedSinceSave = false;
        this.lastSave = System.nanoTime();
    }

    public void onFrame(Vec3 camera, boolean enabled) {
        long start = System.nanoTime();
        int applied = this.applyIncoming(start + APPLY_NANOS_PER_FRAME);
        long applyEnd = System.nanoTime();
        this.table.setCenter((int) Math.floor(camera.x) >> 4, (int) Math.floor(camera.z) >> 4);
        this.table.recenterStep(RECENTER_PER_FRAME);
        long recenterEnd = System.nanoTime();
        this.uploadCalls = 0;
        this.uploadInts = 0;
        this.upload(enabled);
        String warning = this.table.takeWarning();
        if (warning != null) {
            Polychrome.LOGGER.warn(warning);
        }
        long uploadEnd = System.nanoTime();

        // not while the file on disk is still going into the table: that save would replace it with a part of it
        if (this.saveRoom == null && !(this.readGeneration == this.generation && this.incoming.isEmpty())) {
            // later
        } else if (this.file != null && this.changedSinceSave && System.nanoTime() - this.lastSave > SAVE_INTERVAL_NANOS) {
            if (this.saveRoom == null) {
                // tens of MiB to clear, not on this thread
                int slots = this.table.storeSlots();
                this.saveRoom = java.util.concurrent.CompletableFuture.supplyAsync(
                        () -> new SaveRoom(new long[slots], new int[slots * FarTable.CELLS]), this.io);
            } else if (this.saveKeys == null && this.saveRoom.isDone()) {
                SaveRoom room = this.saveRoom.join();
                this.saveKeys = room.keys();
                this.saveCells = room.cells();
                this.savePos = 0;
                // sections added while the room was made wait for the next save
                this.changedSinceSave = this.table.storeSlots() > this.saveKeys.length;
            }
        }
        if (this.saveKeys != null) {
            // a slice per frame, all at once stalls. a section that moves slot meanwhile can be missed or in twice, the next save fixes it
            int to = Math.min(this.saveKeys.length, this.savePos + SAVE_PER_FRAME);
            this.table.copyStore(this.savePos, to, this.saveKeys, this.saveCells);
            this.savePos = to;
        }
        if (this.saveKeys != null && this.savePos == this.saveKeys.length) {
            Path file = this.file;
            long[] slotKeys = this.saveKeys;
            int[] cells = this.saveCells;
            this.saveKeys = null;
            this.saveCells = null;
            this.saveRoom = null;
            this.lastSave = System.nanoTime();
            this.io.execute(() -> {
                int count = 0;
                for (int slot = 0; slot < slotKeys.length; slot++) {
                    if (slotKeys[slot] != FarTable.NO_KEY) {
                        slotKeys[count] = slotKeys[slot];
                        System.arraycopy(cells, slot * FarTable.CELLS, cells, count++ * FarTable.CELLS, FarTable.CELLS);
                    }
                }
                long[] keys = java.util.Arrays.copyOf(slotKeys, count);
                synchronized (this.saveLock) {
                    try {
                        FarFile.save(file, keys, cells);
                    } catch (Exception e) {
                        Polychrome.LOGGER.warn("Could not save distant light color to {}", file, e);
                    }
                }
            });
        }
        long end = System.nanoTime();
        long spent = end - start;
        this.frameNanos += spent;
        if (spent > this.maxFrameNanos) {
            this.maxFrameNanos = spent;
            this.worstFrame = String.format("frame %d: applying %d updates %.2f ms, camera window %.2f ms, %d uploads of %d KiB %.2f ms, saving %.2f ms",
                    this.frames, applied, (applyEnd - start) / 1e6, (recenterEnd - applyEnd) / 1e6, this.uploadCalls, this.uploadInts / 256,
                    (uploadEnd - recenterEnd) / 1e6, (end - uploadEnd) / 1e6);
        }
        this.frames++;
    }

    // until deadline (checked every 64), returns how many
    private int applyIncoming(long deadline) {
        Update update;
        int generation = this.generation;
        int applied = 0;
        while (((applied & 63) != 0 || System.nanoTime() < deadline) && (update = this.incoming.poll()) != null) {
            applied++;
            if (update.generation() != generation) {
                continue;
            }
            if (update.cells() == null) {
                this.table.remove(update.key());
                this.changedSinceSave = true;
            } else if (update.ifAbsent()) {
                this.table.putIfAbsent(update.key(), update.cells());
                this.changedSinceSave |= !update.fromDisk();
            } else {
                this.table.put(update.key(), update.cells());
                this.changedSinceSave = true;
            }
        }
        return applied;
    }


    // render thread, inside voxy's frame
    public void bind() {
        if (this.pipeline) {
            if (this.gpu instanceof GlBuffer gl) {
                GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, BINDING, gl.handle());
            }
            return;
        }
        if (this.buffer == 0) {
            this.upload(false);
        }
        GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, BINDING, this.buffer);
    }

    // a pass binding a lightmap: distant horizons' terrain reads the table there. other passes ignore the name
    public void bind(RenderPass pass) {
        if (this.pipeline && this.gpu != null) {
            pass.setUniform(UNIFORM, this.gpu);
        }
    }

    private void upload(boolean enabled) {
        if (this.pipeline) {
            this.uploadPipeline(enabled);
            return;
        }
        FarTable table = this.table;
        if (this.buffer == 0) {
            this.buffer = GL45C.glCreateBuffers();
            this.bufferSlots = table.dataSlots();
            GL45C.glNamedBufferStorage(this.buffer, (long) FarTable.totalInts(this.bufferSlots) * 4, GL45C.GL_DYNAMIC_STORAGE_BIT);
            // empty directory; data is only read where the directory points, after it was written
            try (MemoryStack stack = MemoryStack.stackPush()) {
                GL45C.glClearNamedBufferSubData(this.buffer, GL30C.GL_R32UI, 0, (long) FarTable.DATA_START * 4,
                        GL30C.GL_RED_INTEGER, GL11C.GL_UNSIGNED_INT, stack.ints(0));
            }
            Polychrome.LOGGER.info("Distant light color table created: {} sections, {} MiB", this.bufferSlots,
                    (long) FarTable.totalInts(this.bufferSlots) * 4 >> 20);
            this.headerWritten = false;
        } else if (table.dataSlots() > this.bufferSlots) {
            this.grow(table.dataSlots());
        }
        this.uploadRuns(table.dirtyDir(), FarTable.DIR_START, FarTable.DIR_INTS, table::writeDir);
        this.uploadRuns(table.dirtyData(), FarTable.DATA_START, FarTable.CELLS, table::writeData);

        int[] wanted = {table.lowY(), Float.floatToRawIntBits(LightVolume.SATURATION), enabled ? 1 : 0};
        if (!this.headerWritten || !java.util.Arrays.equals(wanted, this.header)) {
            System.arraycopy(wanted, 0, this.header, 0, wanted.length);
            IntBuffer data = MemoryUtil.memAllocInt(FarTable.HEADER_INTS);
            try {
                data.put(this.header).flip();
                GL45C.glNamedBufferSubData(this.buffer, 0, data);
            } finally {
                MemoryUtil.memFree(data);
            }
            this.headerWritten = true;
        }
    }

    private void uploadPipeline(boolean enabled) {
        FarTable table = this.table;
        GpuDevice device = RenderSystem.getDevice();
        CommandEncoder encoder = device.createCommandEncoder();
        int usage = GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC;
        if (this.gpu == null) {
            this.bufferSlots = table.dataSlots();
            this.gpu = device.createBuffer(() -> "Polychrome distant color", usage, (long) FarTable.totalInts(this.bufferSlots) * 4);
            // empty directory; data is only read where the directory points, after it was written
            ByteBuffer zeros = MemoryUtil.memCalloc(FarTable.DATA_START * 4);
            try {
                encoder.writeToBuffer(this.gpu.slice(0, (long) FarTable.DATA_START * 4), zeros);
            } finally {
                MemoryUtil.memFree(zeros);
            }
            Polychrome.LOGGER.info("Distant light color table created: {} sections, {} MiB", this.bufferSlots,
                    (long) FarTable.totalInts(this.bufferSlots) * 4 >> 20);
            this.headerWritten = false;
        } else if (table.dataSlots() > this.bufferSlots) {
            int slots = table.dataSlots();
            GpuBuffer bigger = device.createBuffer(() -> "Polychrome distant color", usage, (long) FarTable.totalInts(slots) * 4);
            encoder.copyToBuffer(this.gpu.slice(), bigger.slice(0, this.gpu.size()));
            this.gpu.close();
            this.gpu = bigger;
            Polychrome.LOGGER.info("Distant light color table grown: {} -> {} sections, {} MiB", this.bufferSlots, slots,
                    (long) FarTable.totalInts(slots) * 4 >> 20);
            this.bufferSlots = slots;
        }
        GpuBuffer target = this.gpu;
        this.writeRuns(table.dirtyDir(), FarTable.DIR_START, FarTable.DIR_INTS, table::writeDir, encoder, target);
        this.writeRuns(table.dirtyData(), FarTable.DATA_START, FarTable.CELLS, table::writeData, encoder, target);

        int[] wanted = {table.lowY(), Float.floatToRawIntBits(LightVolume.SATURATION), enabled ? 1 : 0};
        if (!this.headerWritten || !java.util.Arrays.equals(wanted, this.header)) {
            System.arraycopy(wanted, 0, this.header, 0, wanted.length);
            ByteBuffer data = MemoryUtil.memAlloc(FarTable.HEADER_INTS * 4);
            try {
                data.asIntBuffer().put(this.header);
                encoder.writeToBuffer(target.slice(0, (long) FarTable.HEADER_INTS * 4), data);
            } finally {
                MemoryUtil.memFree(data);
            }
            this.headerWritten = true;
        }
    }

    // pipeline mode uploadRuns
    private void writeRuns(BitSet dirty, int base, int stride, RangeWriter writer, CommandEncoder encoder, GpuBuffer target) {
        int from = dirty.nextSetBit(0);
        while (from >= 0) {
            int to = from + 1;
            int next = dirty.nextSetBit(to);
            while (next >= 0 && next - to < RUN_GAP) {
                to = next + 1;
                next = dirty.nextSetBit(to);
            }
            int ints = (to - from) * stride;
            ByteBuffer data = MemoryUtil.memAlloc(ints * 4);
            try {
                IntBuffer view = data.asIntBuffer();
                writer.write(from, to, view);
                encoder.writeToBuffer(target.slice((long) (base + from * stride) * 4, (long) ints * 4), data);
                this.uploadCalls++;
                this.uploadInts += ints;
            } finally {
                MemoryUtil.memFree(data);
            }
            from = next;
        }
        dirty.clear();
    }

    // bigger buffer, old contents copied on the GPU: no re-upload, no clear
    private void grow(int slots) {
        int bigger = GL45C.glCreateBuffers();
        GL45C.glNamedBufferStorage(bigger, (long) FarTable.totalInts(slots) * 4, GL45C.GL_DYNAMIC_STORAGE_BIT);
        GL45C.glCopyNamedBufferSubData(this.buffer, bigger, 0, 0, (long) FarTable.totalInts(this.bufferSlots) * 4);
        GL15C.glDeleteBuffers(this.buffer);
        this.buffer = bigger;
        Polychrome.LOGGER.info("Distant light color table grown: {} -> {} sections, {} MiB", this.bufferSlots, slots,
                (long) FarTable.totalInts(slots) * 4 >> 20);
        this.bufferSlots = slots;
    }

    private interface RangeWriter {
        void write(int from, int to, IntBuffer out);
    }

    // set bits of dirty as ranges of stride-int entries from int base
    private void uploadRuns(BitSet dirty, int base, int stride, RangeWriter writer) {
        int from = dirty.nextSetBit(0);
        while (from >= 0) {
            int to = from + 1;
            int next = dirty.nextSetBit(to);
            while (next >= 0 && next - to < RUN_GAP) {
                to = next + 1;
                next = dirty.nextSetBit(to);
            }
            IntBuffer data = MemoryUtil.memAllocInt((to - from) * stride);
            try {
                writer.write(from, to, data);
                data.flip();
                GL45C.glNamedBufferSubData(this.buffer, (long) (base + from * stride) * 4, data);
                this.uploadCalls++;
                this.uploadInts += (to - from) * stride;
            } finally {
                MemoryUtil.memFree(data);
            }
            from = next;
        }
        dirty.clear();
    }


    public FarTable table() {
        return this.table;
    }

    public boolean pending() {
        return !this.incoming.isEmpty();
    }

    // reads the GPU buffer back and compares with the table, returns ints that differ (-1 = no buffer). slow, diagnostics
    public int verifyGpu() {
        if (this.pipeline) {
            // no readback through the pipeline: not checked
            return -2;
        }
        if (this.buffer == 0) {
            return -1;
        }
        int total = FarTable.totalInts(this.bufferSlots);
        IntBuffer gpu = MemoryUtil.memAllocInt(total);
        IntBuffer cpu = MemoryUtil.memAllocInt(total);
        try {
            GL45C.glGetNamedBufferSubData(this.buffer, 0, gpu);
            cpu.put(this.header);
            this.table.writeDir(0, FarTable.RING * FarTable.RING, cpu);
            this.table.writeData(0, this.bufferSlots, cpu);
            int differ = 0;
            for (int i = 0; i < total; i++) {
                // free slot can hold anything, nothing reads it
                if (i >= FarTable.DATA_START && !this.table.isSlotUsed((i - FarTable.DATA_START) / FarTable.CELLS)) {
                    continue;
                }
                if (gpu.get(i) != cpu.get(i)) {
                    if (differ < 5) {
                        Polychrome.LOGGER.info("GPU distant color differs at int {} (data starts at {}): gpu {} cpu {}", i,
                                FarTable.DATA_START, Integer.toHexString(gpu.get(i)), Integer.toHexString(cpu.get(i)));
                    }
                    differ++;
                }
            }
            return differ;
        } finally {
            MemoryUtil.memFree(gpu);
            MemoryUtil.memFree(cpu);
        }
    }

    // avg and worst ms per frame, diagnostics
    public String frameCost() {
        return String.format("%.3f ms average, %.2f ms worst over %d frames (worst: %s)", this.frames == 0 ? 0.0 : this.frameNanos / 1e6 / this.frames,
                this.maxFrameNanos / 1e6, this.frames, this.worstFrame);
    }

    public String stats() {
        return "distant: known " + this.table.size() + ", on GPU " + this.table.residentCount() + " in " + this.bufferSlots
                + " slots (" + ((long) FarTable.totalInts(this.bufferSlots) * 4 >> 10) + " KiB)";
    }
}
