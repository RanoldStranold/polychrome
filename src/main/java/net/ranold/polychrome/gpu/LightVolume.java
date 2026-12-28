package net.ranold.polychrome.gpu;

import com.mojang.blaze3d.platform.GlStateManager;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.field.HueField;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL31C;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;

// hue field on the GPU: half res (2x2x2 blocks per cell) texel buffers in a section window around the camera,
// render distance across, the dimension's whole height. buffer layout must match polychrome.glsl. raw GL (texture buffers, uniforms by name).
// render thread only, except publish() (hue worker)
public final class LightVolume {

    // texture units for pages and cells, free in sodium terrain (0 atlas, 1 lightmap). must match bind()
    private static final int PAGES_UNIT = 13;
    private static final int CELLS_UNIT = 14;

    // 8x8x8 cells, each 2x2x2 blocks
    public static final int CELLS_PER_SECTION = 512;
    // render distance + 1, in sections. x/z pages wrap at the next power of two that fits 2r+1
    private static final int MAX_RADIUS = 63;
    private static final int START_SLOTS = 8192;
    // doubles up to this (128 MiB). 2^25 texels, common GPUs take 2^27 in a texel buffer
    private static final int MAX_SLOTS = 65536;
    private static final int SLOT_BYTES = CELLS_PER_SECTION * 4;
    private static final int HEADER_BYTES = 32;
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
    // sable sub-levels: each drawn sub-level gets a block of pages covering its plot's section box, after the main
    // window, from a pool that grows (shader: polychrome_ship.glsl). none without sable
    private static final int SHIP_POOL_START = 65536;
    private final int shipWindows;
    // per window: min section x, y, z, size x, y, z, first page. min x = Integer.MIN_VALUE when unused
    private final int[] shipBox;
    private int shipPool;
    // ship pages changed since the last upload, page range
    private int shipDirtyFrom = Integer.MAX_VALUE, shipDirtyTo;
    private boolean bufferTooSmall;
    private int[] pages;
    private long[] pageOwner;
    private int slotCount = START_SLOTS;
    private int[] freeSlots = new int[START_SLOTS];
    private int freeCount;
    // world window pages come first: x & mask | (z & mask) << xzBits | (section y - minSectionY) << 2 * xzBits.
    // 0 bits = not set up yet
    private int xzBits, minSectionY = -4, ySections = 24, worldPages;
    // all world pages, or only the rows (one x run) listed
    private boolean pagesDirty = true;
    private boolean[] rowDirty = new boolean[0];
    private final it.unimi.dsi.fastutil.ints.IntArrayList dirtyRows = new it.unimi.dsi.fastutil.ints.IntArrayList();
    private long cameraSection = Long.MIN_VALUE;
    private int radius = MAX_RADIUS;
    private boolean warnedFull;
    // after a reload recolor: upload it all next frame, no budget
    private volatile boolean uploadEverything;

    // GL names, 0 until first frame
    private int pageBuffer, cellBuffer, pageTexture, cellTexture;
    // camera block + enabled, camera offset + saturation: uniforms CL_Camera / CL_Params
    private final int[] camera = new int[4];
    private final float[] params = new float[4];
    // per program: uniform locations (locationsOf), null entry = not a polychrome program
    private final Int2ObjectOpenHashMap<int[]> locations = new Int2ObjectOpenHashMap<>();
    // set when terrain shaders are patched again (program ids get reused)
    private static volatile boolean programsChanged;
    private final ByteBuffer slotScratch = MemoryUtil.memAlloc(SLOT_BYTES);

    public LightVolume(int shipWindows) {
        this.shipWindows = shipWindows;
        this.shipBox = new int[shipWindows * 7];
        for (int i = 0; i < shipWindows; i++) {
            this.shipBox[i * 7] = Integer.MIN_VALUE;
        }
        this.shipPool = shipWindows > 0 ? SHIP_POOL_START : 0;
        this.pages = new int[this.shipPool];
        this.pageOwner = new long[this.pages.length];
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
        this.markShipPages(this.worldPages, this.pages.length);
        this.cameraSection = Long.MIN_VALUE;
    }


    // once per frame before drawing
    public void onFrame(Vec3 camera, boolean enabled) {
        Minecraft minecraft = Minecraft.getInstance();
        int wantedRadius = Math.min(MAX_RADIUS, minecraft.options.getEffectiveRenderDistance() + 1);
        this.ensureLayout(wantedRadius, minecraft.level);
        this.ensureBuffers();

        int camX = (int) Math.floor(camera.x);
        int camY = (int) Math.floor(camera.y);
        int camZ = (int) Math.floor(camera.z);
        int csx = camX >> 4, csy = camY >> 4, csz = camZ >> 4;

        this.applyIncoming();
        long section = HueField.sectionKey(csx, csy, csz);
        if (section != this.cameraSection || wantedRadius != this.radius) {
            this.cameraSection = section;
            this.radius = wantedRadius;
            this.recenter(csx, csy, csz);
        }
        GL15C.glBindBuffer(GL31C.GL_TEXTURE_BUFFER, this.cellBuffer);
        this.upload(csx, csy, csz);

        if (this.pagesDirty || this.dirtyRows.size() > this.rowDirty.length / 8) {
            this.uploadPages(0, this.worldPages);
            this.pagesDirty = false;
        } else {
            int width = 1 << this.xzBits;
            for (int i = 0; i < this.dirtyRows.size(); i++) {
                this.uploadPages(this.dirtyRows.getInt(i) * width, width);
            }
        }
        for (int i = 0; i < this.dirtyRows.size(); i++) {
            this.rowDirty[this.dirtyRows.getInt(i)] = false;
        }
        this.dirtyRows.clear();
        if (this.shipDirtyFrom < this.shipDirtyTo) {
            this.uploadPages(this.shipDirtyFrom, this.shipDirtyTo - this.shipDirtyFrom);
            this.shipDirtyFrom = Integer.MAX_VALUE;
            this.shipDirtyTo = 0;
        }
        GL15C.glBindBuffer(GL31C.GL_TEXTURE_BUFFER, 0);

        this.camera[0] = camX;
        this.camera[1] = camY;
        this.camera[2] = camZ;
        this.camera[3] = enabled ? 1 : 0;
        this.params[0] = (float) (camera.x - camX);
        this.params[1] = (float) (camera.y - camY);
        this.params[2] = (float) (camera.z - camZ);
        this.params[3] = SATURATION;
    }

    // new world pages when the radius outgrows the x/z wrap or the dimension's height changes. sub-level pages move
    // along behind them. starts over and uploads everything in the next upload, no budget
    private void ensureLayout(int radius, net.minecraft.client.multiplayer.@Nullable ClientLevel level) {
        int bits = Math.max(5, 32 - Integer.numberOfLeadingZeros(2 * radius));
        int min = level == null ? this.minSectionY : level.getMinSection();
        int height = level == null ? this.ySections : Math.max(1, level.getSectionsCount());
        if (bits == this.xzBits && min == this.minSectionY && height == this.ySections) {
            return;
        }
        int world = (1 << (2 * bits)) * height;
        int shift = world - this.worldPages;
        for (int i = 0; i < this.shipWindows; i++) {
            if (this.shipBox[i * 7] != Integer.MIN_VALUE) {
                this.shipBox[i * 7 + 6] += shift;
            }
        }
        this.xzBits = bits;
        this.minSectionY = min;
        this.ySections = height;
        this.worldPages = world;
        this.pages = new int[world + this.shipPool];
        this.pageOwner = new long[this.pages.length];
        this.rowDirty = new boolean[world >> bits];
        this.dirtyRows.clear();
        this.clearResidency();
        this.bufferTooSmall = true;
        this.uploadEverything = true;
        Polychrome.LOGGER.info("Light volume window: {} x {} x {} sections, pages {} KiB", 1 << bits, 1 << bits, height, (long) world * 4 >> 10);
    }

    private void uploadPages(int from, int count) {
        ByteBuffer data = MemoryUtil.memAlloc(count * 4);
        try {
            data.asIntBuffer().put(this.pages, from, count);
            GL15C.glBindBuffer(GL31C.GL_TEXTURE_BUFFER, this.pageBuffer);
            GL15C.glBufferSubData(GL31C.GL_TEXTURE_BUFFER, (long) from * 4, data);
        } finally {
            MemoryUtil.memFree(data);
        }
    }

    public int shipWindows() {
        return this.shipWindows;
    }

    // sable: window index draws a sub-level whose plot covers sections min..max (inclusive). minX = Integer.MIN_VALUE:
    // unused. render thread, before onFrame
    public void setShipWindow(int index, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        int at = index * 7;
        int sx = maxX - minX + 1, sy = maxY - minY + 1, sz = maxZ - minZ + 1;
        if (this.shipBox[at] == minX && (minX == Integer.MIN_VALUE || this.shipBox[at + 1] == minY && this.shipBox[at + 2] == minZ
                && this.shipBox[at + 3] == sx && this.shipBox[at + 4] == sy && this.shipBox[at + 5] == sz)) {
            return;
        }
        if (this.shipBox[at] != Integer.MIN_VALUE) {
            int base = this.shipBox[at + 6];
            int end = base + this.shipBox[at + 3] * this.shipBox[at + 4] * this.shipBox[at + 5];
            for (int page = base; page < end; page++) {
                if (this.pageOwner[page] != Long.MIN_VALUE) {
                    this.evict(this.pageOwner[page]);
                }
            }
            this.shipBox[at] = Integer.MIN_VALUE;
        }
        if (minX == Integer.MIN_VALUE) {
            return;
        }
        int base = this.findShipPages(sx * sy * sz);
        this.shipBox[at] = minX;
        this.shipBox[at + 1] = minY;
        this.shipBox[at + 2] = minZ;
        this.shipBox[at + 3] = sx;
        this.shipBox[at + 4] = sy;
        this.shipBox[at + 5] = sz;
        this.shipBox[at + 6] = base;
        for (long key : this.sections.keySet()) {
            if (this.shipWindowOf(key) == index) {
                this.pending.add(key);
            }
        }
    }

    // first free run of count pages in the ship pool, growing the pool when none is long enough
    private int findShipPages(int count) {
        int[] starts = new int[this.shipWindows];
        int[] ends = new int[this.shipWindows];
        int used = 0;
        for (int i = 0; i < this.shipWindows; i++) {
            int at = i * 7;
            if (this.shipBox[at] != Integer.MIN_VALUE) {
                starts[used] = this.shipBox[at + 6];
                ends[used] = starts[used] + this.shipBox[at + 3] * this.shipBox[at + 4] * this.shipBox[at + 5];
                used++;
            }
        }
        Integer[] order = new Integer[used];
        for (int i = 0; i < used; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Integer.compare(starts[a], starts[b]));
        int from = this.worldPages;
        for (Integer i : order) {
            if (starts[i] - from >= count) {
                break;
            }
            from = Math.max(from, ends[i]);
        }
        int end = this.worldPages + this.shipPool;
        if (end - from < count) {
            this.growShipPool(from + count - this.worldPages);
        }
        return from;
    }

    private void growShipPool(int atLeast) {
        int pool = this.shipPool;
        while (pool < atLeast) {
            pool *= 2;
        }
        int old = this.pages.length;
        this.pages = Arrays.copyOf(this.pages, this.worldPages + pool);
        this.pageOwner = Arrays.copyOf(this.pageOwner, this.worldPages + pool);
        Arrays.fill(this.pages, old, this.pages.length, -1);
        Arrays.fill(this.pageOwner, old, this.pageOwner.length, Long.MIN_VALUE);
        this.shipPool = pool;
        this.bufferTooSmall = true;
        this.markShipPages(this.worldPages, this.pages.length);
        Polychrome.LOGGER.info("Sub-level page pool grown to {} pages", pool);
    }

    private void markShipPages(int from, int to) {
        if (this.shipWindows > 0) {
            this.shipDirtyFrom = Math.min(this.shipDirtyFrom, from);
            this.shipDirtyTo = Math.max(this.shipDirtyTo, to);
        }
    }

    // window holding this section, -1 if none
    private int shipWindowOf(long key) {
        if (this.shipWindows == 0) {
            return -1;
        }
        int x = HueField.sectionX(key), y = HueField.sectionY(key), z = HueField.sectionZ(key);
        for (int i = 0; i < this.shipWindows; i++) {
            int at = i * 7;
            int minX = this.shipBox[at];
            if (minX != Integer.MIN_VALUE && x >= minX && x - minX < this.shipBox[at + 3] && y >= this.shipBox[at + 1]
                    && y - this.shipBox[at + 1] < this.shipBox[at + 4] && z >= this.shipBox[at + 2] && z - this.shipBox[at + 2] < this.shipBox[at + 5]) {
                return i;
            }
        }
        return -1;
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
    // sodium: runs in setupTerrain (uploadChunks), before onFrame uploads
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
    // cell buffer bound to GL_TEXTURE_BUFFER
    private void upload(int csx, int csy, int csz) {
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
        long[] packed = new long[order.length];
        for (int i = 0; i < order.length; i++) {
            packed[i] = this.priority(order[i], csx, csy, csz) << 32 | i;
        }
        sortByDistance(order, packed);

        int uploads = 0;
        int budget = this.uploadEverything ? Integer.MAX_VALUE : UPLOADS_PER_FRAME;
        this.uploadEverything = false;
        for (long key : order) {
            if (uploads >= budget) {
                break;
            }
            int slot = this.resident.get(key);
            if (slot < 0) {
                slot = this.allocate(key, csx, csy, csz);
                if (slot < 0) {
                    break;  // full of nearer sections, rest stay pending
                }
            }
            int[] data = this.sections.get(key);
            this.slotScratch.clear();
            this.slotScratch.asIntBuffer().put(data);
            this.slotScratch.limit(SLOT_BYTES);
            GL15C.glBufferSubData(GL31C.GL_TEXTURE_BUFFER, (long) slot * SLOT_BYTES, this.slotScratch);
            this.pending.remove(key);
            uploads++;
        }
    }

    // pool full: grow it, at the cap take the farthest section's slot
    private int allocate(long key, int csx, int csy, int csz) {
        int page = this.pageIndex(key);
        if (this.pageOwner[page] != Long.MIN_VALUE && this.pageOwner[page] != key) {
            this.evict(this.pageOwner[page]);
        }
        if (this.freeCount == 0 && this.slotCount < MAX_SLOTS) {
            this.grow();
        }
        if (this.freeCount == 0) {
            long farthest = Long.MIN_VALUE;
            long farthestDistance = -1;
            for (long resident : this.resident.keySet()) {
                long d = this.priority(resident, csx, csy, csz);
                if (d > farthestDistance) {
                    farthestDistance = d;
                    farthest = resident;
                }
            }
            if (farthestDistance <= this.priority(key, csx, csy, csz)) {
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

    // doubles the cell buffer, copied on the GPU before any draw reads it, so nothing shows uncolored.
    // leaves the new cell buffer bound to GL_TEXTURE_BUFFER, as upload() expects
    private void grow() {
        int old = this.slotCount;
        int next = Math.min(MAX_SLOTS, old * 2);
        int bigger = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, bigger);
        GL15C.glBufferData(GL31C.GL_COPY_WRITE_BUFFER, (long) next * SLOT_BYTES, GL15C.GL_DYNAMIC_DRAW);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, this.cellBuffer);
        GL31C.glCopyBufferSubData(GL31C.GL_COPY_READ_BUFFER, GL31C.GL_COPY_WRITE_BUFFER, 0, 0, (long) old * SLOT_BYTES);
        GL15C.glBindBuffer(GL31C.GL_COPY_READ_BUFFER, 0);
        GL15C.glBindBuffer(GL31C.GL_COPY_WRITE_BUFFER, 0);
        GL15C.glDeleteBuffers(this.cellBuffer);
        this.cellBuffer = bigger;
        int previous = GlStateManager._getActiveTexture();
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + CELLS_UNIT);
        GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, this.cellTexture);
        GL31C.glTexBuffer(GL31C.GL_TEXTURE_BUFFER, GL30C.GL_R32UI, this.cellBuffer);
        GlStateManager._activeTexture(previous);
        GL15C.glBindBuffer(GL31C.GL_TEXTURE_BUFFER, this.cellBuffer);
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

    private void markPage(int page) {
        if (page < this.worldPages) {
            int row = page >> this.xzBits;
            if (!this.rowDirty[row]) {
                this.rowDirty[row] = true;
                this.dirtyRows.add(row);
            }
        } else {
            this.markShipPages(page, page + 1);
        }
    }

    // render distance across, every section of the dimension's height
    private boolean inWindow(long key, int csx, int csy, int csz) {
        int y = HueField.sectionY(key) - this.minSectionY;
        return Math.abs(HueField.sectionX(key) - csx) <= this.radius
                && Math.abs(HueField.sectionZ(key) - csz) <= this.radius
                && y >= 0 && y < this.ySections
                || this.shipWindowOf(key) >= 0;
    }

    // eviction order: distance to the camera, sub-level sections to their window center
    private long priority(long key, int csx, int csy, int csz) {
        int window = this.shipWindowOf(key);
        if (window >= 0) {
            int at = window * 7;
            return distanceSq(key, this.shipBox[at] + this.shipBox[at + 3] / 2, this.shipBox[at + 1] + this.shipBox[at + 4] / 2,
                    this.shipBox[at + 2] + this.shipBox[at + 5] / 2);
        }
        return distanceSq(key, csx, csy, csz);
    }

    private static long distanceSq(long key, int csx, int csy, int csz) {
        long dx = HueField.sectionX(key) - csx, dy = HueField.sectionY(key) - csy, dz = HueField.sectionZ(key) - csz;
        return dx * dx + dy * dy + dz * dz;
    }

    // sorts keys ascending by packed (distance in the high half, index in the low): one primitive sort, no boxing
    private static void sortByDistance(long[] keys, long[] packed) {
        Arrays.sort(packed);
        long[] sorted = new long[keys.length];
        for (int i = 0; i < packed.length; i++) {
            sorted[i] = keys[(int) packed[i]];
        }
        System.arraycopy(sorted, 0, keys, 0, keys.length);
    }

    // must match cl_cell (polychrome.glsl) and cl_ship_cell (polychrome_ship.glsl)
    private int pageIndex(long key) {
        int window = this.shipWindowOf(key);
        if (window >= 0) {
            int at = window * 7;
            return this.shipBox[at + 6] + (HueField.sectionX(key) - this.shipBox[at]) + this.shipBox[at + 3]
                    * ((HueField.sectionZ(key) - this.shipBox[at + 2]) + this.shipBox[at + 5] * (HueField.sectionY(key) - this.shipBox[at + 1]));
        }
        int mask = (1 << this.xzBits) - 1;
        return (HueField.sectionX(key) & mask) | (HueField.sectionZ(key) & mask) << this.xzBits
                | (HueField.sectionY(key) - this.minSectionY) << (2 * this.xzBits);
    }

    private void ensureBuffers() {
        if (this.pageBuffer != 0 && this.bufferTooSmall) {
            // sub-level pool grew: new store, everything uploaded again
            this.bufferTooSmall = false;
            GL15C.glBindBuffer(GL31C.GL_TEXTURE_BUFFER, this.pageBuffer);
            GL15C.glBufferData(GL31C.GL_TEXTURE_BUFFER, (long) this.pages.length * 4, GL15C.GL_DYNAMIC_DRAW);
            GL15C.glBindBuffer(GL31C.GL_TEXTURE_BUFFER, 0);
            int previous = GlStateManager._getActiveTexture();
            GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + PAGES_UNIT);
            GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, this.pageTexture);
            GL31C.glTexBuffer(GL31C.GL_TEXTURE_BUFFER, GL30C.GL_R32I, this.pageBuffer);
            GlStateManager._activeTexture(previous);
            this.pagesDirty = true;
            this.markShipPages(this.worldPages, this.pages.length);
        }
        if (this.pageBuffer != 0) {
            return;
        }
        this.bufferTooSmall = false;
        this.pageBuffer = GL15C.glGenBuffers();
        this.cellBuffer = GL15C.glGenBuffers();
        GL15C.glBindBuffer(GL31C.GL_TEXTURE_BUFFER, this.pageBuffer);
        GL15C.glBufferData(GL31C.GL_TEXTURE_BUFFER, (long) this.pages.length * 4, GL15C.GL_DYNAMIC_DRAW);
        GL15C.glBindBuffer(GL31C.GL_TEXTURE_BUFFER, this.cellBuffer);
        GL15C.glBufferData(GL31C.GL_TEXTURE_BUFFER, (long) this.slotCount * SLOT_BYTES, GL15C.GL_DYNAMIC_DRAW);
        GL15C.glBindBuffer(GL31C.GL_TEXTURE_BUFFER, 0);
        this.pageTexture = GL11C.glGenTextures();
        this.cellTexture = GL11C.glGenTextures();
        int previous = GlStateManager._getActiveTexture();
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + PAGES_UNIT);
        GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, this.pageTexture);
        GL31C.glTexBuffer(GL31C.GL_TEXTURE_BUFFER, GL30C.GL_R32I, this.pageBuffer);
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + CELLS_UNIT);
        GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, this.cellTexture);
        GL31C.glTexBuffer(GL31C.GL_TEXTURE_BUFFER, GL30C.GL_R32UI, this.cellBuffer);
        GlStateManager._activeTexture(previous);
        this.pagesDirty = true;
        this.markShipPages(this.worldPages, this.pages.length);
        Polychrome.LOGGER.info("Light volume created: {} slots, {} MiB", this.slotCount, (long) this.slotCount * SLOT_BYTES >> 20);
    }

    public static void programsChanged() {
        programsChanged = true;
    }

    // program is bound (sodium terrain pass start). skipped for programs without polychrome uniforms.
    // puts the active texture unit back for GlStateManager's cache
    public void bind(int program) {
        if (this.pageBuffer == 0) {
            return;
        }
        int[] at = this.locationsOf(program);
        if (at == null) {
            return;
        }
        GL20C.glUniform4i(at[0], this.camera[0], this.camera[1], this.camera[2], this.camera[3]);
        GL20C.glUniform4f(at[1], this.params[0], this.params[1], this.params[2], this.params[3]);
        this.setWindow(at);
        this.bindTextures(at);
    }

    // CL_Camera, CL_Params, CL_Pages, CL_Cells, then CL_Ship, CL_ShipSize, CL_InvViewProj (-1 outside the sub-level
    // shaders), CL_Window. null = not a polychrome program
    private int @Nullable [] locationsOf(int program) {
        if (programsChanged) {
            programsChanged = false;
            this.locations.clear();
        }
        return this.locations.computeIfAbsent(program, p -> {
            int cameraAt = GL20C.glGetUniformLocation(p, "CL_Camera");
            return cameraAt < 0 ? null : new int[]{cameraAt, GL20C.glGetUniformLocation(p, "CL_Params"),
                    GL20C.glGetUniformLocation(p, "CL_Pages"), GL20C.glGetUniformLocation(p, "CL_Cells"),
                    GL20C.glGetUniformLocation(p, "CL_Ship"), GL20C.glGetUniformLocation(p, "CL_ShipSize"),
                    GL20C.glGetUniformLocation(p, "CL_InvViewProj"), GL20C.glGetUniformLocation(p, "CL_Window")};
        });
    }

    // vanilla program's uniform locations, null = not a polychrome program or a sub-level chunk program (sable hooks do those).
    // uncached: MixinShaderInstance keeps them per shader object
    public int @Nullable [] vanillaLocations(int program) {
        int cameraAt = GL20C.glGetUniformLocation(program, "CL_Camera");
        if (cameraAt < 0 || GL20C.glGetUniformLocation(program, "CL_Ship") >= 0) {
            return null;
        }
        return new int[]{cameraAt, GL20C.glGetUniformLocation(program, "CL_Params"),
                GL20C.glGetUniformLocation(program, "CL_Pages"), GL20C.glGetUniformLocation(program, "CL_Cells"), -1, -1, -1,
                GL20C.glGetUniformLocation(program, "CL_Window")};
    }

    // a vanilla program was bound (ShaderInstance.apply): entities, particles, block entities, text. tinted while the
    // level draws, off in the gui
    public void applyVanilla(int @Nullable [] at) {
        if (at == null || this.pageBuffer == 0) {
            return;
        }
        if (!Polychrome.levelRendering() || this.camera[3] == 0) {
            GL20C.glUniform4i(at[0], 0, 0, 0, 0);
            return;
        }
        GL20C.glUniform4i(at[0], this.camera[0], this.camera[1], this.camera[2], this.camera[3]);
        GL20C.glUniform4f(at[1], this.params[0], this.params[1], this.params[2], this.params[3]);
        this.setWindow(at);
        this.bindTextures(at);
    }

    // ship draw state: locations of the bound ship program, null = not colored
    private int @Nullable [] ship;

    // sable sub-level draw starts, its chunk shader is bound. window -1 = no window this frame (drawn uncolored)
    public void beginShip(int program, int window) {
        int[] at = this.shipProgram(program);
        if (at == null) {
            return;
        }
        int box = window * 7;
        if (window < 0 || window >= this.shipWindows || this.shipBox[box] == Integer.MIN_VALUE || !MeshSync.shipReady()) {
            return;
        }
        GL20C.glUniform4f(at[1], 0, 0, 0, SATURATION);
        GL20C.glUniform4i(at[4], this.shipBox[box], this.shipBox[box + 1], this.shipBox[box + 2], this.shipBox[box + 6]);
        GL20C.glUniform4i(at[5], this.shipBox[box + 3], this.shipBox[box + 4], this.shipBox[box + 5], 0);
        this.bindTextures(at);
        this.ship = at;
    }

    // sable single-block sub-levels: drawn in one batch every frame with the world light where they are, so they take
    // the world's hue. positions come back from the screen (projection * view), whatever sable did to the vertices
    public void beginSingleBlocks(int program, org.joml.Matrix4f projection, org.joml.Matrix4f view) {
        int[] at = this.shipProgram(program);
        if (at == null || !MeshSync.shipReady()) {
            return;
        }
        GL20C.glUniform4i(at[0], this.camera[0], this.camera[1], this.camera[2], 2);
        GL20C.glUniform4f(at[1], this.params[0], this.params[1], this.params[2], this.params[3]);
        this.setWindow(at);
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            GL20C.glUniformMatrix4fv(at[6], false, new org.joml.Matrix4f(projection).mul(view).invert().get(stack.mallocFloat(16)));
        }
        this.bindTextures(at);
    }

    // a vanilla chunk program with the sub-level patch, reset to uncolored (CL_Camera w 0). null = not one
    private int @Nullable [] shipProgram(int program) {
        this.ship = null;
        if (this.pageBuffer == 0 || this.camera[3] == 0) {
            return null;
        }
        int[] at = this.locationsOf(program);
        if (at == null || at[4] < 0) {
            return null;
        }
        GL20C.glUniform4i(at[0], 0, 0, 0, 0);
        return at;
    }

    // next draw is the plot section with this origin block (its vertices are relative to it)
    public void shipSection(int x, int y, int z) {
        if (this.ship != null) {
            GL20C.glUniform4i(this.ship[0], x, y, z, 1);
        }
    }

    // other users of the vanilla chunk shaders (falling blocks, pistons) draw untinted
    public void endShip(int program) {
        this.ship = null;
        int[] at = this.pageBuffer == 0 ? null : this.locationsOf(program);
        if (at != null && at[4] >= 0) {
            GL20C.glUniform4i(at[0], 0, 0, 0, 0);
        }
    }

    private void setWindow(int[] at) {
        if (at[7] >= 0) {
            GL20C.glUniform4i(at[7], this.radius, this.xzBits, this.minSectionY, this.ySections);
        }
    }

    private void bindTextures(int[] at) {
        GL20C.glUniform1i(at[2], PAGES_UNIT);
        GL20C.glUniform1i(at[3], CELLS_UNIT);
        int previous = GlStateManager._getActiveTexture();
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + PAGES_UNIT);
        GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, this.pageTexture);
        GlStateManager._activeTexture(GL13C.GL_TEXTURE0 + CELLS_UNIT);
        GL11C.glBindTexture(GL31C.GL_TEXTURE_BUFFER, this.cellTexture);
        GlStateManager._activeTexture(previous);
    }

    // diagnostics

    public int residentCount() {
        return this.resident.size();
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

    // color of this chunk taken in but not on the GPU yet
    public boolean uploadsPending(int cx, int cz, int minSectionY, int count) {
        for (int i = 0; i < count && !this.pending.isEmpty(); i++) {
            if (this.pending.contains(HueField.sectionKey(cx, minSectionY + i, cz))) {
                return true;
            }
        }
        return false;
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

    // 0 if no data
    public int packedAt(int x, int y, int z) {
        int[] data = this.sections.get(HueField.sectionKey(x >> 4, y >> 4, z >> 4));
        return data == null ? 0 : data[HueField.coarseIndex(x, y, z)];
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
