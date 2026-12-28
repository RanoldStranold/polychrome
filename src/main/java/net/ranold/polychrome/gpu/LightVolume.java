package net.ranold.polychrome.gpu;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.UniformType;
import it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import net.ranold.polychrome.Polychrome;
import net.minecraft.core.SectionPos;
import net.ranold.polychrome.field.HueField;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.opengl.GL41C;

// hue field on the GPU: half res texel buffers in a section window around the camera. layout must match polychrome.glsl.
// GUI/items get a header with the tint off. render thread only, except publish()
public final class LightVolume {

    public static final String HEADER = "CL_Header";
    public static final String PAGES = "CL_Pages";
    public static final String CELLS = "CL_Cells";

    public static final BindGroupLayout LAYOUT = BindGroupLayout.builder()
            .withUniform(HEADER, UniformType.UNIFORM_BUFFER)
            .withUniform(PAGES, UniformType.TEXEL_BUFFER, GpuFormat.R32_SINT)
            .withUniform(CELLS, UniformType.TEXEL_BUFFER, GpuFormat.R32_UINT)
            .build();

    // 8x8x8 cells, each 2x2x2 blocks
    public static final int CELLS_PER_SECTION = 512;
    // render distance + 1, in sections. x/z pages wrap at the next power of two that fits 2r+1
    private static final int MAX_RADIUS = 63;
    private static final int START_SLOTS = 8192;
    // doubles up to this (128 MiB). 2^25 texels, common GPUs take 2^27 in a texel buffer
    private static final int MAX_SLOTS = 65536;
    private static final int SLOT_BYTES = CELLS_PER_SECTION * 4;
    private static final int HEADER_BYTES = 48;
    private static final int TEXEL_USAGE = GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC;
    // replaced buffers may still be read by frames in flight
    private static final int RETIRE_FRAMES = 8;
    private static final int UPLOADS_PER_FRAME = 256;

    // 1 = full color, distant shader uses it too
    public static final float SATURATION = 1.0f;

    private record Update(long key, int @Nullable [] packed, boolean dynamic) {
    }

    // color waiting for its mesh (MeshSync): oldest first
    private record Held(int @Nullable [] packed, long after, long since) {
    }

    // held color waits for its mesh however long the section stays out of view (old mesh with old color is right).
    // safety net only: a section that never gets a mesh (missed hook) lets its color through after this
    private static final long HOLD_LIMIT = 60_000_000_000L;
    // a light changing every tick out of view: older entries go (shown already merges them, so nothing goes uncolored)
    private static final int HOLD_QUEUE = 8;
    // diagnostics
    private long holds, capReleases, queueDrops, heldBytesPeak;
    private int heldPeak, heldEntriesPeak;

    private final ConcurrentLinkedQueue<Update> incoming = new ConcurrentLinkedQueue<>();
    // tests: every update waits this many frames, so the flash test can show it sees late color
    private static volatile int testDelayFrames;
    private record Late(Update update, long frame) {
    }
    private final ArrayDeque<Late> late = new ArrayDeque<>();
    private long frameCount;

    // every lit section, on the GPU or not
    private final Long2ObjectMap<int[]> sections = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectMap<ArrayDeque<Held>> held = new Long2ObjectOpenHashMap<>();
    private final Long2IntMap resident = new Long2IntOpenHashMap();
    // missing or stale on the GPU
    private final LongOpenHashSet pending = new LongOpenHashSet();
    // page = x & mask | (z & mask) << xzBits | (section y - minSectionY) << 2 * xzBits. 0 bits = not set up yet
    private int xzBits, minSectionY = -4, ySections = 24;
    private int[] pages = new int[0];
    private long[] pageOwner = new long[0];
    private int slotCount = START_SLOTS;
    private int[] freeSlots = new int[START_SLOTS];
    private int freeCount;
    // all pages, or only the rows (one x run) listed
    private boolean pagesDirty = true;
    private boolean[] rowDirty = new boolean[0];
    private final it.unimi.dsi.fastutil.ints.IntArrayList dirtyRows = new it.unimi.dsi.fastutil.ints.IntArrayList();
    private final ByteBuffer rowScratch = MemoryUtil.memAlloc((1 << 7) * 4);
    private long cameraSection = Long.MIN_VALUE;
    private int radius = MAX_RADIUS;
    private record Retired(GpuBuffer buffer, long frame) {
    }
    private final ArrayDeque<Retired> retired = new ArrayDeque<>();
    private boolean warnedFull;
    // after a reload recolor: upload it all next frame, no budget
    private volatile boolean uploadEverything;

    private @Nullable GpuBuffer header;
    private @Nullable GpuBuffer disabledHeader;
    private @Nullable GpuBuffer pageBuffer;
    private @Nullable GpuBuffer cellBuffer;
    private final ByteBuffer slotScratch = MemoryUtil.memAlloc(SLOT_BYTES);

    public LightVolume() {
        this.resident.defaultReturnValue(-1);
        this.clearResidency();
    }

    // diagnostics: print every sync event
    public static volatile boolean trace;
    private static long traceFrame;

    static void trace(String what, long key, long a, long b) {
        if (trace) {
            System.out.println("[polychrome-trace] f" + traceFrame + " t" + (System.nanoTime() / 100_000 % 1_000_000) + " " + what + " "
                    + HueField.sectionX(key) + "," + SectionPos.y(key) + "," + SectionPos.z(key) + " " + a + " " + b);
        }
    }

    // lit cells, white ones, average hue of lit cells
    private static String describeCells(int @Nullable [] cells) {
        if (!trace || cells == null) {
            return "";
        }
        int lit = 0, white = 0;
        long r = 0, g = 0, b = 0;
        for (int c : cells) {
            if ((c >>> 24) == 0) {
                continue;
            }
            lit++;
            int cr = (c >> 16) & 0xFF, cg = (c >> 8) & 0xFF, cb = c & 0xFF;
            r += cr;
            g += cg;
            b += cb;
            if (cr > 0xE0 && cg > 0xE0 && cb > 0xE0) {
                white++;
            }
        }
        return lit == 0 ? "[0]" : String.format(java.util.Locale.ROOT, "[%d lit %d white %02X%02X%02X]", lit, white, r / lit, g / lit, b / lit);
    }

    public static void setTestDelayFrames(int frames) {
        testDelayFrames = frames;
    }

    private @Nullable Update nextUpdate() {
        if (testDelayFrames <= 0 && this.late.isEmpty()) {
            return this.incoming.poll();
        }
        Update update;
        while ((update = this.incoming.poll()) != null) {
            this.late.add(new Late(update, this.frameCount));
        }
        Late first = this.late.peekFirst();
        return first != null && first.frame() <= this.frameCount - testDelayFrames ? this.late.pollFirst().update() : null;
    }

    public void uploadEverythingNextFrame() {
        this.uploadEverything = true;
    }

    // from the hue worker, null = no light anymore. dynamic = only dynamic light changed
    public void publish(long key, int @Nullable [] packed, boolean dynamic) {
        this.incoming.add(new Update(key, packed, dynamic));
    }

    // world changed etc
    public void reset() {
        this.incoming.clear();
        this.sections.clear();
        this.held.clear();
        MeshSync.reset();
        this.pending.clear();
        this.clearResidency();
    }

    private void clearResidency() {
        this.resident.clear();
        Arrays.fill(this.pages, -1);
        Arrays.fill(this.pageOwner, Long.MIN_VALUE);
        for (int i = 0; i < this.slotCount; i++) {
            this.freeSlots[i] = this.slotCount - 1 - i;
        }
        this.freeCount = this.slotCount;
        this.pagesDirty = true;
        this.cameraSection = Long.MIN_VALUE;
    }


    // once per frame before drawing
    public void onFrame(Vec3 camera, boolean enabled) {
        GpuDevice device = RenderSystem.getDevice();
        this.ensureBuffers(device);
        CommandEncoder encoder = device.createCommandEncoder();

        int camX = (int) Math.floor(camera.x);
        int camY = (int) Math.floor(camera.y);
        int camZ = (int) Math.floor(camera.z);
        int csx = camX >> 4, csy = camY >> 4, csz = camZ >> 4;

        Minecraft minecraft = Minecraft.getInstance();
        int wantedRadius = Math.min(MAX_RADIUS, minecraft.options.getEffectiveRenderDistance() + 1);
        this.applyIncoming();
        this.closeRetired();
        this.ensureLayout(device, wantedRadius, minecraft.level);
        long section = HueField.sectionKey(csx, csy, csz);
        if (section != this.cameraSection || wantedRadius != this.radius) {
            this.cameraSection = section;
            this.radius = wantedRadius;
            this.recenter(csx, csy, csz);
        }
        this.upload(encoder, csx, csy, csz);
        this.uploadPages(encoder);

        this.writeHeader(encoder, this.header, camera, camX, camY, camZ, enabled);
        if (this.pageBuffer instanceof GlBuffer pages && this.cellBuffer instanceof GlBuffer cells) {
            TexelBinds.buffers(pages.handle(), cells.handle());
        }
    }

    // new page table when the radius outgrows the x/z wrap or the dimension's height changes. starts over and
    // uploads everything in the next upload, no budget
    private void ensureLayout(GpuDevice device, int radius, net.minecraft.client.multiplayer.@Nullable ClientLevel level) {
        int bits = Math.max(5, 32 - Integer.numberOfLeadingZeros(2 * radius));
        int min = level == null ? this.minSectionY : level.getMinSectionY();
        int height = level == null ? this.ySections : Math.max(1, level.getSectionsCount());
        if (bits == this.xzBits && min == this.minSectionY && height == this.ySections) {
            return;
        }
        this.xzBits = bits;
        this.minSectionY = min;
        this.ySections = height;
        int count = (1 << (2 * bits)) * height;
        this.pages = new int[count];
        this.pageOwner = new long[count];
        this.rowDirty = new boolean[count >> bits];
        this.dirtyRows.clear();
        this.clearResidency();
        if (this.pageBuffer != null) {
            this.retire(this.pageBuffer);
        }
        this.pageBuffer = device.createBuffer(() -> "Polychrome pages", TEXEL_USAGE, (long) count * 4);
        this.uploadEverything = true;
        Polychrome.LOGGER.info("Light volume window: {} x {} x {} sections, pages {} KiB", 1 << bits, 1 << bits, height, (long) count * 4 >> 10);
    }

    private void uploadPages(CommandEncoder encoder) {
        if (this.pagesDirty || this.dirtyRows.size() > this.rowDirty.length / 8) {
            ByteBuffer data = MemoryUtil.memAlloc(this.pages.length * 4);
            try {
                data.asIntBuffer().put(this.pages);
                encoder.writeToBuffer(this.pageBuffer.slice(), data);
            } finally {
                MemoryUtil.memFree(data);
            }
            this.pagesDirty = false;
        } else {
            int width = 1 << this.xzBits;
            for (int i = 0; i < this.dirtyRows.size(); i++) {
                int row = this.dirtyRows.getInt(i);
                this.rowScratch.clear();
                this.rowScratch.asIntBuffer().put(this.pages, row * width, width);
                this.rowScratch.limit(width * 4);
                encoder.writeToBuffer(this.pageBuffer.slice((long) row * width * 4, width * 4L), this.rowScratch);
            }
        }
        for (int i = 0; i < this.dirtyRows.size(); i++) {
            this.rowDirty[this.dirtyRows.getInt(i)] = false;
        }
        this.dirtyRows.clear();
    }

    private void markPage(int page) {
        int row = page >> this.xzBits;
        if (!this.rowDirty[row]) {
            this.rowDirty[row] = true;
            this.dirtyRows.add(row);
        }
    }

    private void retire(GpuBuffer buffer) {
        this.retired.add(new Retired(buffer, this.frameCount));
    }

    private void closeRetired() {
        while (!this.retired.isEmpty() && this.frameCount - this.retired.peekFirst().frame() > RETIRE_FRAMES) {
            this.retired.pollFirst().buffer().close();
        }
    }

    private void applyIncoming() {
        MeshSync.drain(Thread.currentThread());
        this.frameCount++;
        traceFrame = this.frameCount;
        Update update;
        while ((update = this.nextUpdate()) != null) {
            long key = update.key();
            // any light change (placed, broken, held): the mesh with the new light is not drawn yet
            long after = MeshSync.waitingFor(key);
            ArrayDeque<Held> waiting = this.held.get(key);
            if (MeshSync.none(after) && waiting != null && !waiting.isEmpty() && MeshSync.active()) {
                // request dropped as stale (vanilla, long out of view) but the mesh still has the old light
                after = waiting.peekLast().after();
            }
            if (!MeshSync.none(after)) {
                trace("hold" + (update.packed() == null ? " null" : "") + describeCells(update.packed()) + " shown" + describeCells(this.sections.get(key)), key, after, 0);
                ArrayDeque<Held> queue = this.held.computeIfAbsent(key, k -> new ArrayDeque<>());
                queue.addLast(new Held(update.packed(), after, System.nanoTime()));
                if (queue.size() > HOLD_QUEUE) {
                    queue.pollFirst();
                    this.queueDrops++;
                }
                this.holds++;
                this.heldPeak = Math.max(this.heldPeak, this.held.size());
                // only color that goes away waits: light that is new may already be in a mesh started before the request
                // (sodium reads light while building), and color with no light under it shows nothing
                int[] shown = this.sections.get(key);
                int[] merged = merge(shown, update.packed());
                if (merged != shown) {
                    this.apply(key, merged);
                }
                continue;
            }
            // newest data, already has the current dynamic light in it
            trace("direct" + (update.packed() == null ? " null" : "") + describeCells(update.packed()), key, 0, 0);
            this.held.remove(key);
            this.apply(key, update.packed());
        }
        if (!this.held.isEmpty() && (this.frameCount & 63) == 0) {
            long now = System.nanoTime();
            int capped = 0, entries = 0;
            long bytes = 0;
            var it = this.held.long2ObjectEntrySet().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                ArrayDeque<Held> queue = entry.getValue();
                for (Held held : queue) {
                    entries++;
                    bytes += held.packed() == null ? 0 : held.packed().length * 4L;
                }
                Held last = null;
                while (!queue.isEmpty() && now - queue.peekFirst().since() > HOLD_LIMIT) {
                    last = queue.pollFirst();
                }
                if (last != null) {
                    trace("timeout", entry.getLongKey(), last.after(), 0);
                    this.apply(entry.getLongKey(), withHeld(last.packed(), queue));
                    capped++;
                }
                if (queue.isEmpty()) {
                    it.remove();
                }
            }
            this.heldEntriesPeak = Math.max(this.heldEntriesPeak, entries);
            this.heldBytesPeak = Math.max(this.heldBytesPeak, bytes);
            if (capped > 0) {
                this.capReleases += capped;
                Polychrome.LOGGER.info("Released held light color of {} sections after 60 s without a new mesh", capped);
            }
        }
    }

    // the renderer swapped in a mesh started at submitted: the newest color waiting for an older request goes with it.
    // sodium: runs in level extract, before onFrame uploads. vanilla: after drawing, uploaded next frame before drawing
    void meshLanded(long key, long submitted) {
        ArrayDeque<Held> queue = this.held.get(key);
        if (queue == null) {
            trace("land none", key, submitted, 0);
            return;
        }
        Held release = null;
        while (!queue.isEmpty() && queue.peekFirst().after() < submitted) {
            release = queue.pollFirst();
        }
        trace("land" + (release != null ? " release" + (release.packed() == null ? " null" : "") : ""), key, submitted, queue.size());
        if (release != null) {
            this.apply(key, withHeld(release.packed(), queue));
        }
        if (queue.isEmpty()) {
            this.held.remove(key);
        }
    }

    // released data plus light of updates still held: otherwise newly lit cells of a newer update lose color until it lands
    private static int @Nullable [] withHeld(int @Nullable [] released, ArrayDeque<Held> queue) {
        int[] shown = released;
        for (Held next : queue) {
            shown = merge(shown, next.packed());
        }
        return shown;
    }

    // cells lit in either, new hue where the new data lights the cell. may show a new hue on old light for a few frames,
    // never old light without color
    private static int @Nullable [] merge(int @Nullable [] shown, int @Nullable [] next) {
        if (next == null) {
            return shown;
        }
        if (shown == null) {
            return next;
        }
        int[] merged = new int[shown.length];
        for (int i = 0; i < merged.length; i++) {
            int old = shown[i], now = next[i];
            merged[i] = (old | now) & 0xFF000000 | ((now >>> 24) != 0 ? now : old) & 0xFFFFFF;
        }
        return merged;
    }

    private void apply(long key, int @Nullable [] packed) {
        if (packed == null) {
            this.sections.remove(key);
            this.evict(key);
            this.pending.remove(key);
        } else {
            this.sections.put(key, packed);
            this.pending.add(key);
        }
    }

    // diagnostics
    public int heldSections() {
        return this.held.size();
    }

    public String holdStats() {
        return "held now " + this.held.size() + ", peak " + this.heldPeak + " sections, " + this.heldEntriesPeak + " entries, " + this.heldBytesPeak / (1 << 20) + " MiB (sampled), holds " + this.holds + ", released by the 60 s cap "
                + this.capReleases + ", queue drops " + this.queueDrops + ", empty marks " + MeshSync.emptyMarks();
    }

    // drop what left the window, queue everything inside it that isnt uploaded
    private void recenter(int csx, int csy, int csz) {
        LongArrayList leaving = new LongArrayList();
        for (Long2IntMap.Entry entry : this.resident.long2IntEntrySet()) {
            if (!this.inWindow(entry.getLongKey(), csx, csy, csz)) {
                leaving.add(entry.getLongKey());
            }
        }
        leaving.forEach(this::evict);
        for (long key : this.sections.keySet()) {
            if (!this.resident.containsKey(key) && this.inWindow(key, csx, csy, csz)) {
                this.pending.add(key);
            }
        }
    }

    // nearest first, per frame budget
    private void upload(CommandEncoder encoder, int csx, int csy, int csz) {
        if (this.pending.isEmpty()) {
            return;
        }
        LongArrayList candidates = new LongArrayList(this.pending.size());
        var it = this.pending.iterator();
        while (it.hasNext()) {
            long key = it.nextLong();
            if (this.sections.containsKey(key) && this.inWindow(key, csx, csy, csz)) {
                candidates.add(key);
            } else {
                it.remove();  // outside the window, recenter() queues it again when it's back
            }
        }
        long[] order = candidates.toLongArray();
        sortByDistance(order, csx, csy, csz);

        int uploads = 0;
        int budget = this.uploadEverything ? Integer.MAX_VALUE : UPLOADS_PER_FRAME;
        this.uploadEverything = false;
        for (long key : order) {
            if (uploads >= budget) {
                break;
            }
            int slot = this.resident.get(key);
            if (slot < 0) {
                slot = this.allocate(encoder, key, csx, csy, csz);
                if (slot < 0) {
                    break;  // full of nearer sections, rest stay pending
                }
            }
            int[] data = this.sections.get(key);
            this.slotScratch.clear();
            this.slotScratch.asIntBuffer().put(data);
            this.slotScratch.limit(SLOT_BYTES);
            encoder.writeToBuffer(this.cellBuffer.slice((long) slot * SLOT_BYTES, SLOT_BYTES), this.slotScratch);
            this.pending.remove(key);
            uploads++;
        }
    }

    // pool full: grow it, at the cap take the farthest section's slot
    private int allocate(CommandEncoder encoder, long key, int csx, int csy, int csz) {
        int page = this.pageIndex(key);
        if (this.pageOwner[page] != Long.MIN_VALUE && this.pageOwner[page] != key) {
            this.evict(this.pageOwner[page]);
        }
        if (this.freeCount == 0 && this.slotCount < MAX_SLOTS) {
            this.grow(encoder);
        }
        if (this.freeCount == 0) {
            long farthest = Long.MIN_VALUE;
            long farthestDistance = -1;
            for (long resident : this.resident.keySet()) {
                long d = distanceSq(resident, csx, csy, csz);
                if (d > farthestDistance) {
                    farthestDistance = d;
                    farthest = resident;
                }
            }
            if (farthestDistance <= distanceSq(key, csx, csy, csz)) {
                if (!this.warnedFull) {
                    this.warnedFull = true;
                    Polychrome.LOGGER.warn("Light volume full ({} sections); far light will stay white", MAX_SLOTS);
                }
                return -1;
            }
            this.evict(farthest);
            this.pending.add(farthest);
        }
        int slot = this.freeSlots[--this.freeCount];
        this.resident.put(key, slot);
        this.pageOwner[page] = key;
        this.pages[page] = slot;
        this.markPage(page);
        return slot;
    }

    // doubles the cell buffer, copied on the GPU before any draw reads it, so nothing shows uncolored
    private void grow(CommandEncoder encoder) {
        int old = this.slotCount;
        int next = Math.min(MAX_SLOTS, old * 2);
        GpuBuffer bigger = RenderSystem.getDevice().createBuffer(() -> "Polychrome cells", TEXEL_USAGE, (long) next * SLOT_BYTES);
        encoder.copyToBuffer(this.cellBuffer.slice(0, (long) old * SLOT_BYTES), bigger.slice(0, (long) old * SLOT_BYTES));
        this.retire(this.cellBuffer);
        this.cellBuffer = bigger;
        this.freeSlots = Arrays.copyOf(this.freeSlots, next);
        for (int slot = next - 1; slot >= old; slot--) {
            this.freeSlots[this.freeCount++] = slot;
        }
        this.slotCount = next;
        Polychrome.LOGGER.info("Light volume grown to {} slots, {} MiB", next, (long) next * SLOT_BYTES >> 20);
    }

    private void evict(long key) {
        int slot = this.resident.remove(key);
        if (slot < 0) {
            return;
        }
        this.freeSlots[this.freeCount++] = slot;
        int page = this.pageIndex(key);
        if (this.pageOwner[page] == key) {
            this.pageOwner[page] = Long.MIN_VALUE;
            this.pages[page] = -1;
            this.markPage(page);
        }
    }

    // render distance across, every section of the dimension's height
    private boolean inWindow(long key, int csx, int csy, int csz) {
        int y = HueField.sectionY(key) - this.minSectionY;
        return Math.abs(HueField.sectionX(key) - csx) <= this.radius
                && Math.abs(HueField.sectionZ(key) - csz) <= this.radius
                && y >= 0 && y < this.ySections;
    }

    private static long distanceSq(long key, int csx, int csy, int csz) {
        long dx = HueField.sectionX(key) - csx, dy = HueField.sectionY(key) - csy, dz = HueField.sectionZ(key) - csz;
        return dx * dx + dy * dy + dz * dz;
    }

    // nearest first. distance in the high half, index in the low: one primitive sort, no boxing
    private static void sortByDistance(long[] keys, int csx, int csy, int csz) {
        long[] packed = new long[keys.length];
        for (int i = 0; i < keys.length; i++) {
            packed[i] = distanceSq(keys[i], csx, csy, csz) << 32 | i;
        }
        Arrays.sort(packed);
        long[] sorted = new long[keys.length];
        for (int i = 0; i < packed.length; i++) {
            sorted[i] = keys[(int) packed[i]];
        }
        System.arraycopy(sorted, 0, keys, 0, keys.length);
    }

    // must match cl_section in polychrome.glsl. only for sections in the window
    private int pageIndex(long key) {
        int mask = (1 << this.xzBits) - 1;
        return (HueField.sectionX(key) & mask) | (HueField.sectionZ(key) & mask) << this.xzBits
                | (HueField.sectionY(key) - this.minSectionY) << (2 * this.xzBits);
    }

    private void writeHeader(CommandEncoder encoder, GpuBuffer target, Vec3 camera, int camX, int camY, int camZ, boolean enabled) {
        ByteBuffer data = MemoryUtil.memAlloc(HEADER_BYTES);
        try {
            data.putInt(camX).putInt(camY).putInt(camZ).putInt(enabled ? 1 : 0);
            if (target == this.header) {
                this.rawCamera[0] = camX;
                this.rawCamera[1] = camY;
                this.rawCamera[2] = camZ;
                this.rawCamera[3] = enabled ? 1 : 0;
                this.rawParams[0] = (float) (camera.x - camX);
                this.rawParams[1] = (float) (camera.y - camY);
                this.rawParams[2] = (float) (camera.z - camZ);
                this.rawParams[3] = SATURATION;
            }
            data.putFloat((float) (camera.x - camX)).putFloat((float) (camera.y - camY)).putFloat((float) (camera.z - camZ)).putFloat(SATURATION);
            data.putInt(this.radius).putInt(this.xzBits).putInt(this.minSectionY).putInt(this.ySections);
            if (target == this.header) {
                this.rawWindow[0] = this.radius;
                this.rawWindow[1] = this.xzBits;
                this.rawWindow[2] = this.minSectionY;
                this.rawWindow[3] = this.ySections;
            }
            data.flip();
            encoder.writeToBuffer(target.slice(), data);
        } finally {
            MemoryUtil.memFree(data);
        }
    }


    private void ensureBuffers(GpuDevice device) {
        if (this.header != null) {
            return;
        }
        int uniform = GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST;
        this.header = device.createBuffer(() -> "Polychrome header", uniform, HEADER_BYTES);
        this.disabledHeader = device.createBuffer(() -> "Polychrome header (off)", uniform, HEADER_BYTES);
        // page buffer: ensureLayout, same frame
        this.cellBuffer = device.createBuffer(() -> "Polychrome cells", TEXEL_USAGE, (long) this.slotCount * SLOT_BYTES);

        CommandEncoder encoder = device.createCommandEncoder();
        this.writeHeader(encoder, this.disabledHeader, Vec3.ZERO, 0, 0, 0, false);
        this.writeHeader(encoder, this.header, Vec3.ZERO, 0, 0, 0, false);
        this.pagesDirty = true;
        Polychrome.LOGGER.info("Light volume created: {} slots, {} MiB", this.slotCount, (long) this.slotCount * SLOT_BYTES >> 20);
    }

    // raw GL programs (nvidium): header as uniforms at locations 120 / 121 / 122, pages and cells on texture units
    // 13 and 14. must match CL_RAW_GL in polychrome.glsl. puts the active texture unit back for GlStateManager's cache
    private int rawPages, rawCells;
    // nvidium binds programs without polychrome uniforms too: setting them there is a GL error
    private final Int2BooleanOpenHashMap rawHasUniforms = new Int2BooleanOpenHashMap();
    // set on nvidium shader loads (program ids get reused), cleared on the render thread
    private static volatile boolean rawProgramsChanged;

    public static void rawProgramsChanged() {
        rawProgramsChanged = true;
    }
    // last world header written, for raw GL
    private final int[] rawCamera = new int[4];
    private final float[] rawParams = new float[4];
    private final int[] rawWindow = new int[4];

    public void bindRawGl() {
        if (!(this.header instanceof GlBuffer) || !(this.pageBuffer instanceof GlBuffer pages)
                || !(this.cellBuffer instanceof GlBuffer cells)) {
            return;
        }
        if (this.rawPages == 0) {
            this.rawPages = GL11C.glGenTextures();
            this.rawCells = GL11C.glGenTextures();
        }
        if (rawProgramsChanged) {
            rawProgramsChanged = false;
            this.rawHasUniforms.clear();
        }
        int program = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        if (!this.rawHasUniforms.computeIfAbsent(program, p -> GL20C.glGetUniformLocation(p, "CL_Camera") == 120)) {
            return;
        }
        GL41C.glProgramUniform4i(program, 120, this.rawCamera[0], this.rawCamera[1], this.rawCamera[2], this.rawCamera[3]);
        GL41C.glProgramUniform4f(program, 121, this.rawParams[0], this.rawParams[1], this.rawParams[2], this.rawParams[3]);
        GL41C.glProgramUniform4i(program, 122, this.rawWindow[0], this.rawWindow[1], this.rawWindow[2], this.rawWindow[3]);
        int previous = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE13);
        GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, this.rawPages);
        GL31C.glTexBuffer(GL31C.GL_TEXTURE_BUFFER, GL30C.GL_R32I, pages.handle());
        GL13C.glActiveTexture(GL13C.GL_TEXTURE14);
        GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, this.rawCells);
        GL31C.glTexBuffer(GL31C.GL_TEXTURE_BUFFER, GL30C.GL_R32UI, cells.handle());
        GL13C.glActiveTexture(previous);
    }

    // world = false for anything but the level lightmap, those get the tint-off header
    public void bind(RenderPass pass, boolean world) {
        if (this.header == null) {
            return;
        }
        pass.setUniform(HEADER, world ? this.header : this.disabledHeader);
        pass.setUniform(PAGES, this.pageBuffer);
        pass.setUniform(CELLS, this.cellBuffer);
    }

    // diagnostics

    public int residentCount() {
        return this.resident.size();
    }

    // color of this chunk taken in but not on the GPU yet
    public boolean uploadsPending(int cx, int cz, int minSectionY, int count) {
        for (int i = 0; i < count && !this.pending.isEmpty(); i++) {
            if (this.pending.contains(HueField.sectionKey(cx, minSectionY + i, cz))) {
                return true;
            }
        }
        return false;
    }

    public int pendingUploads() {
        return this.pending.size() + this.incoming.size();
    }

    public int knownSections() {
        return this.sections.size();
    }

    // tests: hash of every shown section's cells (render thread), to compare two builds
    public String testHash() {
        long[] keys = this.sections.keySet().toLongArray();
        java.util.Arrays.sort(keys);
        long h = 1125899906842597L;
        for (long key : keys) {
            h = h * 31 + key;
            int[] data = this.sections.get(key);
            h = h * 31 + (data == null ? 0 : java.util.Arrays.hashCode(data));
        }
        return keys.length + " sections, hash " + Long.toHexString(h);
    }

    // render thread. 0xRRGGBB hue at a block's center, brightest channel 255, white where unlit. must match
    // cl_hue + the saturation mix in polychrome.glsl. reads the cpu copy, so a fresh section counts a frame
    // before its upload. no allocation
    public int hueAt(int x, int y, int z) {
        // cl_hue at the block center: only the block itself, white if unlit
        int[] data = this.sections.get(HueField.sectionKey(x >> 4, y >> 4, z >> 4));
        int packed = data == null ? 0 : data[HueField.coarseIndex(x, y, z)];
        int bit = (x & 1) | (y & 1) << 1 | (z & 1) << 2;
        if ((packed >>> (24 + bit) & 1) == 0) {
            return 0xFFFFFF;
        }
        float r = (packed >> 16) & 0xFF, g = (packed >> 8) & 0xFF, b = packed & 0xFF;
        float peak = Math.max(r, Math.max(g, b));
        return channel(r / peak, SATURATION) << 16 | channel(g / peak, SATURATION) << 8 | channel(b / peak, SATURATION);
    }

    // cl_hue's mix at any world position before the saturation mix (r, g, b, brightest 1), null where no lit
    // block is near. render thread
    public float @Nullable [] sample(double px, double py, double pz) {
        double sx = px - 0.5, sy = py - 0.5, sz = pz - 0.5;
        int bx = (int) Math.floor(sx), by = (int) Math.floor(sy), bz = (int) Math.floor(sz);
        float fx = (float) (sx - bx), fy = (float) (sy - by), fz = (float) (sz - bz);
        float r = 0, g = 0, b = 0;
        for (int i = 0; i < 8; i++) {
            int x = bx + (i & 1), y = by + ((i >> 1) & 1), z = bz + ((i >> 2) & 1);
            int[] data = this.sections.get(HueField.sectionKey(x >> 4, y >> 4, z >> 4));
            int packed = data == null ? 0 : data[HueField.coarseIndex(x, y, z)];
            if ((packed >>> (24 + ((x & 1) | (y & 1) << 1 | (z & 1) << 2)) & 1) == 0) {
                continue;
            }
            float w = ((i & 1) == 0 ? 1 - fx : fx) * (((i >> 1) & 1) == 0 ? 1 - fy : fy) * (((i >> 2) & 1) == 0 ? 1 - fz : fz);
            r += ((packed >> 16) & 0xFF) * w;
            g += ((packed >> 8) & 0xFF) * w;
            b += (packed & 0xFF) * w;
        }
        float peak = Math.max(r, Math.max(g, b));
        return peak <= 0 ? null : new float[]{r / peak, g / peak, b / peak};
    }

    private static int channel(float hue, float amount) {
        return Math.round((1 + (hue - 1) * amount) * 255);
    }

    // 0 if no data
    public int packedAt(int x, int y, int z) {
        int[] data = this.sections.get(HueField.sectionKey(x >> 4, y >> 4, z >> 4));
        return data == null ? 0 : data[HueField.coarseIndex(x, y, z)];
    }

    // clearly lit blocks in this section with no color yet. two side by side: a full light block's own cell never has one
    public boolean showsUncolored(long key, byte @Nullable [] light) {
        if (light == null) {
            return false;
        }
        int[] data = this.sections.get(key);
        for (int i = 0; i < 4096; i += (i & 15) == 14 ? 2 : 1) {
            if (uncolored(data, light, i) && uncolored(data, light, i + 1)) {
                return true;
            }
        }
        return false;
    }

    private static final int CLEARLY_LIT = 4;

    // index y << 8 | z << 4 | x
    private static boolean uncolored(int @Nullable [] data, byte[] light, int i) {
        int level = light.length == 4096 ? light[i] : light[i >> 1] >> ((i & 1) << 2) & 15;
        if (level < CLEARLY_LIT) {
            return false;
        }
        int x = i & 15, y = i >> 8, z = i >> 4 & 15;
        return data == null || (data[HueField.coarseIndex(x, y, z)] >>> (24 + ((x & 1) | (y & 1) << 1 | (z & 1) << 2)) & 1) == 0;
    }

    public boolean isResident(int x, int y, int z) {
        return this.resident.containsKey(HueField.sectionKey(x >> 4, y >> 4, z >> 4));
    }

    // known / in window / resident / free slots / pending
    public String stats() {
        int csx = HueField.sectionX(this.cameraSection), csy = HueField.sectionY(this.cameraSection), csz = HueField.sectionZ(this.cameraSection);
        int inWindow = 0;
        for (long key : this.sections.keySet()) {
            if (this.inWindow(key, csx, csy, csz)) {
                inWindow++;
            }
        }
        return "known " + this.sections.size() + ", in window " + inWindow + ", resident " + this.resident.size()
                + ", free slots " + this.freeCount + " of " + this.slotCount + ", pending " + this.pending.size() + ", radius " + this.radius;
    }
}
