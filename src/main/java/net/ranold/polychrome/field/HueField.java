package net.ranold.polychrome.field;

import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.function.LongConsumer;

// colored block light: level spreads like vanilla, hue = mix of strictly brighter neighbors (weight level^2) and own emission.
// only the hue is used, never the level. a block: level << 24 | rgb (brightest channel 255). HueWorker thread only
public final class HueField {

    // lit but color unknown. 0 = no light
    public static final int WHITE = 0xFFFFFF;

    // same order as Direction: down up north south west east. opposite = d ^ 1
    private static final int[] DX = {0, 0, 0, 0, -1, 1};
    private static final int[] DY = {-1, 1, 0, 0, 0, 0};
    private static final int[] DZ = {0, 0, -1, 1, 0, 0};

    private static final int LEVEL_SHIFT = 24;
    // hue queued / in the changed list, only set inside propagate()
    private static final int MARK = 1 << 31;
    private static final int CHANGED = 1 << 30;

    // weight per light level when mixing, brighter wins more
    private static final int[] WEIGHT = new int[16];

    static {
        for (int level = 0; level < 16; level++) {
            WEIGHT[level] = level * level;
        }
    }

    // how wide colors blend. 3 = full (two strongest lights, below), the default. blend=narrow|medium|full
    // (or 1 / 2 / 3) in config/polychrome.properties or -Dpolychrome.blend; env POLYCHROME_BLEND for test scripts.
    // 1 = narrow (hue sweep), 2 = medium
    public static volatile int blend = blendSetting();
    // per-channel field on: needed for blend 2 and 3. set before any field exists
    public static volatile boolean CHANNELS = blend != 1 || envInt("POLYCHROME_CHANNELS", 0) != 0;

    private static int blendSetting() {
        String flag = net.ranold.polychrome.Options.get("blend");
        if (flag == null) {
            return envInt("POLYCHROME_BLEND", 3);
        }
        return switch (flag.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "narrow", "1" -> 1;
            case "medium", "2" -> 2;
            default -> 3;
        };
    }

    private static int envInt(String name, int fallback) {
        try {
            String v = System.getenv(name);
            return v == null ? fallback : Integer.parseInt(v.trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    // vanilla brightness curve (LightTexture, no ambient light)
    private static final float[] BRIGHT = new float[16];

    static {
        for (int l = 0; l < 16; l++) {
            float f = l / 15f;
            BRIGHT[l] = f / (4 - 3 * f);
        }
    }

    // colors of the wide blends' lights, id -> rgb, 0 = none. shared by every field, worker thread (tests: any one)
    private static final int[] COLORS = new int[4096];
    private static final it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap COLOR_IDS = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();
    private static int colorCount = 1;
    // (id << 6 | filter) -> id of that color through that glass
    private static final it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap TINTED = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap();

    static synchronized int colorId(int rgb) {
        rgb &= 0xFFFFFF;
        int id = COLOR_IDS.get(rgb);
        if (id != 0) {
            return id;
        }
        if (colorCount == COLORS.length) {
            return nearestColor(rgb);
        }
        COLORS[colorCount] = rgb;
        COLOR_IDS.put(rgb, colorCount);
        return colorCount++;
    }

    // palette full (4095 colors): closest one
    private static int nearestColor(int rgb) {
        int best = 1, bestDistance = Integer.MAX_VALUE;
        for (int i = 1; i < colorCount; i++) {
            int c = COLORS[i];
            int dr = ((c >> 16) & 0xFF) - ((rgb >> 16) & 0xFF), dg = ((c >> 8) & 0xFF) - ((rgb >> 8) & 0xFF), db = (c & 0xFF) - (rgb & 0xFF);
            int distance = dr * dr + dg * dg + db * db;
            if (distance < bestDistance) {
                best = i;
                bestDistance = distance;
            }
        }
        return best;
    }

    // id << 6 | filter -> tinted id + 1, 0 = not known yet. read without the lock (worker hot path through glass)
    private static final int[] TINT_CACHE = new int[4096 << 6];
    // release / acquire: a reader that sees an id also sees its COLORS entry
    private static final java.lang.invoke.VarHandle CACHE_SLOT = java.lang.invoke.MethodHandles.arrayElementVarHandle(int[].class);

    private static int tinted(int id, int filter) {
        int cached = (int) CACHE_SLOT.getAcquire(TINT_CACHE, id << 6 | filter);
        return cached != 0 ? cached - 1 : tintedSlow(id, filter);
    }

    private static synchronized int tintedSlow(int id, int filter) {
        int key = id << 6 | filter;
        int out = TINTED.get(key);
        if (out == 0) {
            int c = COLORS[id], t = FILTERS[filter];
            int r = ((c >> 16) & 0xFF) * ((t >> 16) & 0xFF), g = ((c >> 8) & 0xFF) * ((t >> 8) & 0xFF), b = (c & 0xFF) * (t & 0xFF);
            int max = Math.max(1, Math.max(r, Math.max(g, b)));
            out = colorId((r * 255 + max / 2) / max << 16 | (g * 255 + max / 2) / max << 8 | (b * 255 + max / 2) / max);
            TINTED.put(key, out);
        }
        CACHE_SLOT.setRelease(TINT_CACHE, key, out + 1);
        return out;
    }

    // block info: bits 0-3 light dampening, 4-9 filter, then 4 bits per direction from bit 10: which quarters
    // of that face are fully covered (quarters by world axes, so two blocks' masks line up)
    public static final int FILTER_SHIFT = 4;
    public static final int QUARTER_SHIFT = 10;
    private static final long FULL = 0xFFFFFFL << QUARTER_SHIFT;

    // info id -> info. id 0 = open air
    private static volatile long[] INFOS = new long[256];
    private static final Long2ObjectMap<Integer> INFO_IDS = new Long2ObjectOpenHashMap<>();
    private static int infoCount = 1;

    // filter index -> rgb, 0 = none
    private static final int[] FILTERS = new int[64];
    private static int filterCount = 1;

    public static synchronized int filterIndex(int rgb) {
        rgb &= 0xFFFFFF;
        for (int i = 1; i < filterCount; i++) {
            if (FILTERS[i] == rgb) {
                return i;
            }
        }
        if (filterCount == FILTERS.length) {
            return 0;
        }
        FILTERS[filterCount] = rgb;
        return filterCount++;
    }

    static int filterColor(int index) {
        return FILTERS[index];
    }

    // info id for a block. quarters: per direction 4 bits, see QUARTER_SHIFT
    public static synchronized int info(int dampening, long quarters, int filter) {
        long info = Math.clamp(dampening, 0, 15) | (long) (filter & 63) << FILTER_SHIFT | (quarters & 0xFFFFFFL) << QUARTER_SHIFT;
        if (info == 0) {
            return 0;
        }
        Integer id = INFO_IDS.get(info);
        if (id != null) {
            return id;
        }
        if (infoCount == 0xFFFF) {
            return 0;
        }
        if (infoCount == INFOS.length) {
            INFOS = Arrays.copyOf(INFOS, INFOS.length * 2);
        }
        INFOS[infoCount] = info;
        INFO_IDS.put(info, (Integer) infoCount);
        return infoCount++;
    }

    // whole faces only: fullFaces bit d = face toward direction d fully covered
    public static int flags(int dampening, int fullFaces, int filter) {
        long quarters = 0;
        for (int d = 0; d < 6; d++) {
            if ((fullFaces >> d & 1) != 0) {
                quarters |= 15L << (d * 4);
            }
        }
        return info(dampening, quarters, filter);
    }

    static long infoOf(int id) {
        return INFOS[id];
    }

    // light from a block with info `from` toward d into one with `to` is stopped by their faces
    private static boolean blocked(long from, long to, int d) {
        return ((from >>> (QUARTER_SHIFT + d * 4) | to >>> (QUARTER_SHIFT + (d ^ 1) * 4)) & 15) == 15;
    }

    private static int opacity(long info) {
        return Math.max(1, (int) (info & 15));
    }

    // a section's blocks as info ids (see info()), decoded on the worker. null = nothing in it slows light
    public interface Blocks {
        short @Nullable [] cells();
    }

    public static final Blocks CLEAR = () -> null;

    // block infos of a section, packed by how many kinds it has: 4 bits a block up to 16, then 8, then 16
    private static final class Cells {
        long[] palette;
        int size;
        int bits;
        byte @Nullable [] small;
        short @Nullable [] wide;

        Cells(short[] ids) {
            long[] palette = new long[16];
            int[] seenIds = new int[16];
            int size = 0;
            short[] local = new short[4096];
            int lastId = -1, lastAt = 0;
            for (int i = 0; i < 4096; i++) {
                int id = ids[i] & 0xFFFF;
                if (id != lastId) {
                    int at = -1;
                    for (int k = 0; k < size; k++) {
                        if (seenIds[k] == id) {
                            at = k;
                            break;
                        }
                    }
                    if (at < 0) {
                        at = size++;
                        if (at == palette.length) {
                            palette = Arrays.copyOf(palette, at * 2);
                            seenIds = Arrays.copyOf(seenIds, at * 2);
                        }
                        palette[at] = INFOS[id];
                        seenIds[at] = id;
                    }
                    lastId = id;
                    lastAt = at;
                }
                local[i] = (short) lastAt;
            }
            this.palette = palette;
            this.size = size;
            this.store(local);
        }

        private void store(short[] local) {
            this.small = null;
            this.wide = null;
            if (this.size <= 16) {
                this.bits = 4;
                byte[] data = new byte[2048];
                for (int i = 0; i < 4096; i++) {
                    data[i >> 1] |= (byte) (local[i] << ((i & 1) << 2));
                }
                this.small = data;
            } else if (this.size <= 256) {
                this.bits = 8;
                byte[] data = new byte[4096];
                for (int i = 0; i < 4096; i++) {
                    data[i] = (byte) local[i];
                }
                this.small = data;
            } else {
                this.bits = 16;
                this.wide = local;
            }
        }

        private int local(int index) {
            return switch (this.bits) {
                case 4 -> (this.small[index >> 1] >> ((index & 1) << 2)) & 15;
                case 8 -> this.small[index] & 0xFF;
                default -> this.wide[index] & 0xFFFF;
            };
        }

        long info(int index) {
            return this.palette[this.local(index)];
        }

        void set(int index, long info) {
            int at = -1;
            for (int i = 0; i < this.size; i++) {
                if (this.palette[i] == info) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                at = this.size++;
                if (at == this.palette.length) {
                    this.palette = Arrays.copyOf(this.palette, at * 2);
                }
                this.palette[at] = info;
                if (this.size == 17 || this.size == 257) {
                    short[] local = new short[4096];
                    for (int i = 0; i < 4096; i++) {
                        local[i] = (short) this.local(i);
                    }
                    this.store(local);
                }
            }
            switch (this.bits) {
                case 4 -> {
                    int shift = (index & 1) << 2;
                    this.small[index >> 1] = (byte) ((this.small[index >> 1] & ~(15 << shift)) | at << shift);
                }
                case 8 -> this.small[index] = (byte) at;
                default -> this.wide[index] = (short) at;
            }
        }

        int bytes() {
            return this.palette.length * 8 + (this.small != null ? this.small.length : this.wide.length * 2);
        }
    }

    private static final class Section {
        final long key;
        final Section[] next = new Section[6];
        // engine block light 0..15, two per byte like DataLayer (see nibble), null when dark
        byte @Nullable [] levels;
        // cell index -> emission << 24 | rgb. shared empty map until the section has a source
        Int2IntMap sources = NO_SOURCES;
        // light per cell, null while all dark. flat while the worker writes it, bricks (rgbB) once idle; never both
        int @Nullable [] rgb;
        int @Nullable [][] rgbB;
        // two strongest lights (CHANNELS, see chanEmit), null while dark. flat / bricks like rgb
        int @Nullable [] chan;
        int @Nullable [][] chanB;
        // in the active list (flat arrays), last written at this field clock
        boolean active;
        long activeAt;
        // block infos, null = clear
        @Nullable Cells cells;
        // blocks known, light may enter. dark sections with blocks get theirs once lit
        boolean known;
        // first seed done, its color can be published
        boolean seeded;
        boolean queued;
        boolean dirty;
        int version;

        Section(long key) {
            this.key = key;
        }

        // sources as a plain array once there are many (lava): hash lookups in the hue pass cost too much
        int @Nullable [] dense;

        int source(int index) {
            if (this.dense != null) {
                return this.dense[index];
            }
            return this.sources.isEmpty() ? 0 : this.sources.get(index);
        }

        void sourcesChanged() {
            if (this.sources.size() > 256) {
                if (this.dense == null) {
                    this.dense = new int[4096];
                }
                Arrays.fill(this.dense, 0);
                for (Int2IntMap.Entry e : this.sources.int2IntEntrySet()) {
                    this.dense[e.getIntKey()] = e.getIntValue();
                }
            } else {
                this.dense = null;
            }
        }

        int level(int index) {
            int level = this.levels == null ? 0 : nibble(this.levels, index);
            return Math.max(level, this.source(index) >>> 24 & 15);
        }

        int sourceEmission(int index) {
            return this.source(index) >>> 24 & 15;
        }

        long info(int index) {
            return this.cells == null ? 0 : this.cells.info(index);
        }

        int light(int index) {
            return this.rgb != null ? this.rgb[index] : this.rgbB == null ? 0 : Bricks.get(this.rgbB, index);
        }

        int chan(int index) {
            return this.chan != null ? this.chan[index] : this.chanB == null ? 0 : Bricks.get(this.chanB, index);
        }

        boolean lit() {
            return this.rgb != null || this.rgbB != null;
        }

        boolean hasChan() {
            return this.chan != null || this.chanB != null;
        }
    }

    private static final Int2IntMap NO_SOURCES = it.unimi.dsi.fastutil.ints.Int2IntMaps.EMPTY_MAP;

    // 4096 ints kept as 64 bricks of 4x4x4, a brick only while something in it is set (lit cells are about 5% of
    // a lit section, clustered)
    // 64 bricks of 4x4x4 cells, a brick allocated only when something in it is non-zero
    static final class Bricks {
        static int brick(int i) {
            return (i >> 2 & 3) | (i >> 4 & 12) | (i >> 6 & 48);
        }

        static int cell(int i) {
            return (i & 3) | (i >> 2 & 12) | (i >> 4 & 48);
        }

        static int get(int[][] bricks, int i) {
            int[] b = bricks[brick(i)];
            return b == null ? 0 : b[cell(i)];
        }

        static void set(int[][] bricks, int i, int value) {
            int at = brick(i);
            int[] b = bricks[at];
            if (b == null) {
                if (value == 0) {
                    return;
                }
                b = bricks[at] = new int[64];
            }
            b[cell(i)] = value;
        }

        // drops bricks with nothing set, true if none left
        static boolean prune(int[][] bricks) {
            boolean empty = true;
            for (int at = 0; at < 64; at++) {
                int[] b = bricks[at];
                if (b == null) {
                    continue;
                }
                boolean any = false;
                for (int v : b) {
                    if (v != 0) {
                        any = true;
                        break;
                    }
                }
                if (any) {
                    empty = false;
                } else {
                    bricks[at] = null;
                }
            }
            return empty;
        }

        static long bytes(int[][] bricks) {
            long bytes = 16 + 64 * 4;
            for (int[] b : bricks) {
                if (b != null) {
                    bytes += 16 + 64 * 4;
                }
            }
            return bytes;
        }

        // cell index of brick at, cell c (inverse of brick / cell)
        static int index(int at, int c) {
            return (c & 3) | (at & 3) << 2 | (c & 12) << 2 | (at & 12) << 4 | (c & 48) << 4 | (at & 48) << 6;
        }
    }

    static int[] unbrick(int[][] bricks) {
        int[] flat = new int[4096];
        for (int at = 0; at < 64; at++) {
            int[] b = bricks[at];
            if (b != null) {
                for (int c = 0, k = at << 6; c < 64; c++, k++) {
                    flat[BRICK_ORDER[k]] = b[c];
                }
            }
        }
        return flat;
    }

    // null if all zero
    static int @Nullable [][] brick(int[] flat) {
        int[][] bricks = null;
        for (int at = 0; at < 64; at++) {
            int[] b = null;
            for (int c = 0, k = at << 6; c < 64; c++, k++) {
                int v = flat[BRICK_ORDER[k]];
                if (v != 0) {
                    if (b == null) {
                        b = new int[64];
                    }
                    b[c] = v;
                }
            }
            if (b != null) {
                if (bricks == null) {
                    bricks = new int[64][];
                }
                bricks[at] = b;
            }
        }
        return bricks;
    }

    // brick order (brick << 6 | cell) -> cell index
    private static final int[] BRICK_ORDER = new int[4096];

    static {
        for (int k = 0; k < 4096; k++) {
            BRICK_ORDER[k] = Bricks.index(k >> 6, k & 63);
        }
    }

    // level of cell index from two-per-byte light (low nibble = even index, like DataLayer)
    static int nibble(byte[] levels, int index) {
        return levels[index >> 1] >> ((index & 1) << 2) & 15;
    }

    private static byte @Nullable [] packLevels(byte @Nullable [] levels) {
        if (levels == null || levels.length == 2048) {
            return levels;  // two per byte already
        }
        byte[] out = new byte[2048];
        for (int i = 0; i < 2048; i++) {
            out[i] = (byte) (levels[i * 2] & 15 | (levels[i * 2 + 1] & 15) << 4);
        }
        return out;
    }

    // fifo of cells, decrease entries also carry the old level
    private static final class CellQueue {
        Section[] sections = new Section[1024];
        int[] cells = new int[1024];
        int[] values = new int[1024];
        int head, tail, mask = 1023;

        boolean isEmpty() {
            return this.head == this.tail;
        }

        void push(Section section, int cell, int value) {
            if (((this.tail + 1) & this.mask) == this.head) {
                this.grow();
            }
            this.sections[this.tail] = section;
            this.cells[this.tail] = cell;
            this.values[this.tail] = value;
            this.tail = (this.tail + 1) & this.mask;
        }

        private void grow() {
            int size = this.mask + 1;
            Section[] s = new Section[size * 2];
            int[] c = new int[size * 2];
            int[] v = new int[size * 2];
            int n = 0;
            for (int i = this.head; i != this.tail; i = (i + 1) & this.mask) {
                s[n] = this.sections[i];
                c[n] = this.cells[i];
                v[n++] = this.values[i];
            }
            this.sections = s;
            this.cells = c;
            this.values = v;
            this.head = 0;
            this.tail = n;
            this.mask = size * 2 - 1;
        }
    }

    // buckets by distance from player in sections, last one = everything farther
    private static final int QUEUE_BUCKETS = 33;
    // a light went down: hold publishing until the engine's new light comes (block change arrives a frame
    // before it), so old light never shows with no color. cap in case it never does
    private static final long HOLD_NANOS = 250_000_000L;

    private final Long2ObjectMap<Section> sections = new Long2ObjectOpenHashMap<>();
    private final LongArrayFIFOQueue[] queue = new LongArrayFIFOQueue[QUEUE_BUCKETS];
    private int queued;
    // nothing below this bucket
    private int nearestBucket;
    private int focusX, focusY, focusZ;
    private final LongSet dirty = new LongOpenHashSet();
    // distant color may be complete now that a neighbor loaded
    private final LongSet farDirty = new LongOpenHashSet();
    private boolean trackFar;
    private long holdSince;
    // LambDynamicLights lights, only mixed in when packing
    private DynamicLight[] dynamic = new DynamicLight[0];
    private final LongSet repack = new LongOpenHashSet();

    private final CellQueue increases = new CellQueue();
    private final CellQueue decreases = new CellQueue();
    // level or own color changed: hue of it and its neighbors redone
    private final CellQueue changed = new CellQueue();
    private final CellQueue chanInc = new CellQueue();
    private final CellQueue chanDec = new CellQueue();
    private long chanSteps, hueNanos, chanNanos;
    // hue pass, by level
    private final CellQueue[] hueQueue = new CellQueue[16];

    // hue of one section, built when packing. cached by section + version
    private final int[] hueScratch = new int[4096];
    private final int[] pendingScratch = new int[4096];
    private final byte[] fallbackState = new byte[4096];
    private long packs, hueBuilds, fallbackCells;
    private @Nullable Section hueOf;
    private int hueVersion;

    private long recomputes;
    private long increaseSteps, decreaseSteps, hueSteps;
    // diagnostics: chunk load, blocks came later, source change, block change
    private final long[] queuedBy = new long[4];

    public HueField() {
        for (int i = 0; i < QUEUE_BUCKETS; i++) {
            this.queue[i] = new LongArrayFIFOQueue();
        }
        for (int i = 0; i < 16; i++) {
            this.hueQueue[i] = new CellQueue();
        }
    }


    // same as SectionPos.asLong
    public static long sectionKey(int sx, int sy, int sz) {
        return ((long) (sx & 0x3FFFFF) << 42) | (sy & 0xFFFFFL) | ((long) (sz & 0x3FFFFF) << 20);
    }

    public static int sectionX(long key) {
        return (int) (key >> 42);
    }

    public static int sectionY(long key) {
        return (int) (key << 44 >> 44);
    }

    public static int sectionZ(long key) {
        return (int) (key << 22 >> 42);
    }

    // y << 8 | z << 4 | x, same as vanilla DataLayer
    public static int cellIndex(int x, int y, int z) {
        return ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    }

    // half res 2x2x2 cell, layout pack() writes
    public static int coarseIndex(int x, int y, int z) {
        return (((y & 15) >> 1) << 6) | (((z & 15) >> 1) << 3) | ((x & 15) >> 1);
    }

    public static int source(int emission, int rgb) {
        return source(emission, rgb, false);
    }

    // keepOwn: small lights (torch, lantern) keep their color in their own block on the GPU. in a tight corner
    // their block is the only lit one touching the floor and walls, left out those had no color
    public static int source(int emission, int rgb, boolean keepOwn) {
        return emission <= 0 ? 0 : (Math.min(emission, 15) << 24) | (keepOwn ? KEEP_OWN : 0) | (rgb & 0xFFFFFF);
    }

    // above the 4 emission bits: read emission as source >>> 24 & 15
    private static final int KEEP_OWN = 1 << 28;

    private static int level(int light) {
        return (light >>> LEVEL_SHIFT) & 15;
    }


    // work is sorted by distance from here. moving more than 1 section (teleport, join) re-sorts the queue
    public void setFocus(int sx, int sy, int sz) {
        int moved = Math.max(Math.abs(sx - this.focusX), Math.max(Math.abs(sy - this.focusY), Math.abs(sz - this.focusZ)));
        this.focusX = sx;
        this.focusY = sy;
        this.focusZ = sz;
        if (moved > 1 && this.queued > 0) {
            LongArrayFIFOQueue waiting = new LongArrayFIFOQueue(this.queued);
            for (LongArrayFIFOQueue bucket : this.queue) {
                while (!bucket.isEmpty()) {
                    waiting.enqueue(bucket.dequeueLong());
                }
            }
            this.queued = 0;
            if (this.columnQueue != null) {
                this.columnQueue.clear();
            }
            this.nearestBucket = 0;
            while (!waiting.isEmpty()) {
                long key = waiting.dequeueLong();
                Section section = this.sections.get(key);
                if (section != null) {
                    section.queued = false;
                    this.queuedBy[0]--;  // counted again below
                    this.enqueue(key, section, 0);
                }
            }
        }
    }

    public boolean isLoaded(int sx, int sy, int sz) {
        return this.sections.containsKey(sectionKey(sx, sy, sz));
    }

    // no block data: nothing in it slows light (tests, distant color)
    public void loadSection(int sx, int sy, int sz, byte @Nullable [] levels, Int2IntMap sources) {
        this.loadSection(sx, sy, sz, levels, sources, CLEAR);
    }

    // block light null if dark. blocks null = not known yet (dark, not air), see setBlocks
    private long decodeNanos, cellsNanos, loadNanos, lightNanos;

    public void loadSection(int sx, int sy, int sz, byte @Nullable [] levels, Int2IntMap sources, @Nullable Blocks blocks) {
        long start = System.nanoTime();
        this.loadSection0(sx, sy, sz, levels, sources, blocks);
        this.loadNanos += System.nanoTime() - start;
    }

    private void loadSection0(int sx, int sy, int sz, byte @Nullable [] levels, Int2IntMap sources, @Nullable Blocks blocks) {
        this.settle();
        long key = sectionKey(sx, sy, sz);
        if (this.sections.containsKey(key)) {
            this.unloadSection(sx, sy, sz);
        }
        Section section = new Section(key);
        this.sections.put(key, section);
        for (int d = 0; d < 6; d++) {
            Section neighbor = this.sections.get(sectionKey(sx + DX[d], sy + DY[d], sz + DZ[d]));
            if (neighbor != null) {
                section.next[d] = neighbor;
                neighbor.next[d ^ 1] = section;
            }
        }
        section.levels = packLevels(levels);
        if (!sources.isEmpty()) {
            section.sources = new Int2IntOpenHashMap(sources);
        }
        section.sourcesChanged();
        if (this.trackFar) {
            for (int d = 2; d < 6; d++) {
                Section neighbor = section.next[d];
                if (neighbor != null && neighbor.lit()) {
                    this.farDirty.add(neighbor.key);
                }
            }
        }
        if (blocks != null) {
            this.makeKnown(section, blocks, 0);
        }
    }

    // blocks for a section that was loaded dark, now that light reached it
    public void setBlocks(int sx, int sy, int sz, Blocks blocks) {
        Section section = this.sections.get(sectionKey(sx, sy, sz));
        if (section != null && !section.known) {
            this.settle();
            this.makeKnown(section, blocks, 1);
        }
    }

    private void makeKnown(Section section, Blocks blocks, int reason) {
        section.known = true;
        long t0 = System.nanoTime();
        short[] ids = blocks.cells();
        long t1 = System.nanoTime();
        section.cells = ids == null ? null : new Cells(ids);
        this.decodeNanos += t1 - t0;
        this.cellsNanos += System.nanoTime() - t1;
        if (!section.sources.isEmpty() || this.anyLightBeside(section)) {
            this.enqueue(section.key, section, reason);
        } else {
            section.seeded = true;
            if (section.levels != null) {
                this.touch(section);  // light this field cant trace still gets its white
            }
        }
    }

    private boolean anyLightBeside(Section section) {
        for (Section neighbor : section.next) {
            if (neighbor != null && neighbor.lit()) {
                return true;
            }
        }
        return false;
    }

    public void setLight(int sx, int sy, int sz, byte @Nullable [] levels) {
        long start = System.nanoTime();
        this.setLight0(sx, sy, sz, levels);
        this.lightNanos += System.nanoTime() - start;
    }

    private void setLight0(int sx, int sy, int sz, byte @Nullable [] levels) {
        Section section = this.sections.get(sectionKey(sx, sy, sz));
        byte[] packed = packLevels(levels);
        if (section == null || Arrays.equals(section.levels, packed)) {
            return;  // same light again (chunk load then server copy)
        }
        // the engine's new light: what was held back can show now. only real changes, an unchanged copy
        // can come before the engine caught up
        this.holdSince = 0;
        section.levels = packed;
        this.touch(section);
    }

    // source = source() packing
    public void setSource(int x, int y, int z, int source) {
        Section section = this.sections.get(sectionKey(x >> 4, y >> 4, z >> 4));
        if (section == null) {
            return;
        }
        int index = cellIndex(x, y, z);
        if (source != 0 && section.sources == NO_SOURCES) {
            section.sources = new Int2IntOpenHashMap();
        }
        int before = source == 0 ? (section.sources == NO_SOURCES ? 0 : section.sources.remove(index)) : section.sources.put(index, source);
        if (section.dense != null && section.sources.size() > 256) {
            section.dense[index] = source;
        } else if (before != source) {
            section.sourcesChanged();
        }
        if (before == source || !section.known) {
            return;  // unknown: seeded with its sources once its blocks come
        }
        this.queuedBy[2]++;
        if ((before >>> 24 & 15) > (source >>> 24 & 15)) {
            this.hold(this.clear(section, index));
        }
        if (CHANNELS) {
            this.chanClear(section, index);
            this.chanEmit(section, index);
        }
        this.changed.push(section, index, 0);
        this.emit(section, index);
        this.edited();
    }

    // id = info() / flags()
    public void setBlock(int x, int y, int z, int id) {
        Section section = this.sections.get(sectionKey(x >> 4, y >> 4, z >> 4));
        if (section == null || !section.known) {
            return;  // unknown: comes with its blocks
        }
        int index = cellIndex(x, y, z);
        long info = INFOS[id];
        long before = section.info(index);
        if (before == info) {
            return;
        }
        this.queuedBy[3]++;
        if (section.cells == null) {
            section.cells = new Cells(new short[4096]);
        }
        section.cells.set(index, info);
        boolean darker = (info & 15) > (before & 15) || (info & FULL & ~before) != 0;
        boolean cleared = this.clear(section, index);
        if (darker) {
            this.hold(cleared);
        }
        // its faces or tint changed what its neighbors mix
        this.changed.push(section, index, 0);
        if (CHANNELS) {
            this.chanClear(section, index);
            this.chanEmit(section, index);
        }
        // let the neighbors shine in again, and the block itself out through what opened
        int x0 = index & 15, y0 = index >> 8, z0 = (index >> 4) & 15;
        for (int d = 0; d < 6; d++) {
            Section other = section;
            int nx = x0 + DX[d], ny = y0 + DY[d], nz = z0 + DZ[d];
            if ((nx | ny | nz) < 0 || nx > 15 || ny > 15 || nz > 15) {
                other = section.next[d];
            }
            if (other != null && other.known) {
                int ni = cellIndex(nx, ny, nz);
                if (other.light(ni) != 0) {
                    this.increases.push(other, ni, 0);
                }
                if (CHANNELS && other.chan(ni) != 0) {
                    this.chanInc.push(other, ni, 0);
                }
            }
        }
        this.emit(section, index);
        this.edited();
    }

    // changes wait for settle(): one flood for all of them
    private boolean batching, unsettled;

    void batchEdits() {
        this.batching = true;
    }

    private void edited() {
        if (this.batching) {
            this.unsettled = true;
        } else {
            this.propagate();
        }
    }

    // before anything reads the field, and before sections come or go
    void settle() {
        if (this.unsettled) {
            this.unsettled = false;
            this.propagate();
        }
    }

    private void hold(boolean lightWentDown) {
        if (lightWentDown && this.holdSince == 0) {
            this.holdSince = System.nanoTime() | 1;
        }
    }

    // the engine is done with every block change so far: no new light left to wait for
    void endHold() {
        this.holdSince = 0;
    }

    // repacks every section a changed dynamic light reaches, before or now. nothing recomputed
    public void setDynamicLights(DynamicLight[] lights) {
        java.util.Set<DynamicLight> before = new java.util.HashSet<>(Arrays.asList(this.dynamic));
        java.util.Set<DynamicLight> now = new java.util.HashSet<>(Arrays.asList(lights));
        for (DynamicLight light : this.dynamic) {
            if (!now.contains(light)) {
                this.repackReach(light);
            }
        }
        for (DynamicLight light : lights) {
            if (!before.contains(light)) {
                this.repackReach(light);
            }
        }
        this.dynamic = lights;
    }

    private void repackReach(DynamicLight light) {
        int minX = (int) Math.ceil(light.x() - DynamicLight.REACH - 0.5) >> 4, maxX = (int) Math.floor(light.x() + DynamicLight.REACH - 0.5) >> 4;
        int minY = (int) Math.ceil(light.y() - DynamicLight.REACH - 0.5) >> 4, maxY = (int) Math.floor(light.y() + DynamicLight.REACH - 0.5) >> 4;
        int minZ = (int) Math.ceil(light.z() - DynamicLight.REACH - 0.5) >> 4, maxZ = (int) Math.floor(light.z() + DynamicLight.REACH - 0.5) >> 4;
        for (int sx = minX; sx <= maxX; sx++) {
            for (int sy = minY; sy <= maxY; sy++) {
                for (int sz = minZ; sz <= maxZ; sz++) {
                    long key = sectionKey(sx, sy, sz);
                    if (this.sections.containsKey(key)) {
                        this.repack.add(key);
                    }
                }
            }
        }
    }

    // light that came through it from outside goes out with it
    public void unloadSection(int sx, int sy, int sz) {
        this.settle();
        long key = sectionKey(sx, sy, sz);
        Section removed = this.sections.remove(key);
        if (removed == null) {
            return;
        }
        int[] rgb = removed.rgb != null ? removed.rgb : removed.rgbB != null ? unbrick(removed.rgbB) : null;
        int[] chan = removed.chan != null ? removed.chan : removed.chanB != null ? unbrick(removed.chanB) : null;
        removed.rgb = null;
        removed.chan = null;
        removed.rgbB = null;
        removed.chanB = null;  // left in the active list if there, the next sweep drops it
        removed.known = false;
        if (chan != null) {
            for (int d = 0; d < 6; d++) {
                Section neighbor = removed.next[d];
                if (neighbor == null || !neighbor.hasChan()) {
                    continue;
                }
                for (int a = 0; a < 16; a++) {
                    for (int b = 0; b < 16; b++) {
                        int index = faceCell(d, a, b);
                        if (chan[index] != 0) {
                            this.chanDec.push(removed, index, chan[index]);
                        }
                    }
                }
            }
        }
        if (rgb != null) {
            this.dirty.add(key);
            for (int d = 0; d < 6; d++) {
                Section neighbor = removed.next[d];
                if (neighbor == null || !neighbor.lit()) {
                    continue;
                }
                for (int a = 0; a < 16; a++) {
                    for (int b = 0; b < 16; b++) {
                        int index = faceCell(d, a, b);
                        if (rgb[index] != 0) {
                            this.decreases.push(removed, index, level(rgb[index]));
                            this.changed.push(removed, index, 0);
                        }
                    }
                }
            }
        }
        this.propagate();
        for (int d = 0; d < 6; d++) {
            Section neighbor = removed.next[d];
            if (neighbor != null) {
                neighbor.next[d ^ 1] = null;
            }
        }
    }

    // cell on a section's face toward direction d
    private static int faceCell(int direction, int a, int b) {
        return switch (direction) {
            case 0 -> (a << 4) | b;
            case 1 -> (15 << 8) | (a << 4) | b;
            case 2 -> (a << 8) | b;
            case 3 -> (a << 8) | (15 << 4) | b;
            case 4 -> (a << 8) | (b << 4);
            default -> (a << 8) | (b << 4) | 15;
        };
    }

    private void enqueue(long key, Section section, int reason) {
        if (!section.queued) {
            this.queuedBy[reason]++;
            section.queued = true;
            int distance = Math.max(Math.abs(sectionX(key) - this.focusX),
                    Math.max(Math.abs(sectionY(key) - this.focusY), Math.abs(sectionZ(key) - this.focusZ)));
            int bucket = Math.min(distance, QUEUE_BUCKETS - 1);
            this.queue[bucket].enqueue(key);
            this.queued++;
            if (this.columnQueue != null) {
                this.columnQueue.addTo(columnKey(key), 1);
            }
            this.nearestBucket = Math.min(this.nearestBucket, bucket);
        }
    }


    // queued sections per column, null = not asked for
    private it.unimi.dsi.fastutil.longs.@org.jetbrains.annotations.Nullable Long2IntOpenHashMap columnQueue;

    public void trackColumns() {
        this.columnQueue = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    }

    private static long columnKey(long section) {
        return sectionKey(sectionX(section), 0, sectionZ(section));
    }

    // nothing left to seed in this column and the 8 around it
    public boolean columnSettled(int cx, int cz) {
        if (this.queued == 0) {
            return true;
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (this.columnQueue.get(sectionKey(cx + dx, 0, cz + dz)) > 0) {
                    return false;
                }
            }
        }
        return true;
    }

    public boolean hasWork() {
        return this.queued > 0;
    }

    // sections still to seed within this many sections of the focus (player). block and light changes are solved in
    // their task, only seeding is queued
    public boolean hasWorkNear(int distance) {
        return this.queued > 0 && this.nearestBucket < distance;
    }

    // > 0 while finished color waits for the engine's light
    public long holdNanosLeft() {
        if (this.holdSince == 0 || this.dirty.isEmpty()) {
            return 0;
        }
        return Math.max(0, HOLD_NANOS - (System.nanoTime() - this.holdSince));
    }

    // nearest first, up to maxSections. true if work is left
    public boolean process(int maxSections) {
        this.settle();
        int done = 0;
        while (this.queued > 0 && done < maxSections) {
            while (this.queue[this.nearestBucket].isEmpty()) {
                this.nearestBucket++;
            }
            long key = this.queue[this.nearestBucket].dequeueLong();
            this.queued--;
            if (this.columnQueue != null && this.columnQueue.addTo(columnKey(key), -1) == 1) {
                this.columnQueue.remove(columnKey(key));
            }
            Section section = this.sections.get(key);
            if (section == null) {
                continue;
            }
            section.queued = false;
            this.seed(section);
            done++;
        }
        if (this.queued == 0) {
            this.nearestBucket = 0;
        }
        return this.queued > 0;
    }

    // first light in a section: its own sources plus what its neighbors already hold at the border
    private void seed(Section section) {
        boolean any = false;
        for (Int2IntMap.Entry e : section.sources.int2IntEntrySet()) {
            this.changed.push(section, e.getIntKey(), 0);
            this.emit(section, e.getIntKey());
            if (CHANNELS) {
                this.chanEmit(section, e.getIntKey());
            }
            any = true;
        }
        for (int d = 0; d < 6; d++) {
            Section neighbor = section.next[d];
            if (neighbor == null || !neighbor.known || !neighbor.lit()) {
                continue;
            }
            int face = d ^ 1;
            for (int a = 0; a < 16; a++) {
                for (int b = 0; b < 16; b++) {
                    int index = faceCell(face, a, b);
                    int light = neighbor.light(index);
                    if (level(light) > 1) {
                        this.increases.push(neighbor, index, 0);
                        any = true;
                    }
                    if (CHANNELS && neighbor.chan(index) != 0) {
                        this.chanInc.push(neighbor, index, 0);
                        any = true;
                    }
                }
            }
        }
        if (!section.seeded) {
            section.seeded = true;
            this.touch(section);
        }
        if (any) {
            this.recomputes++;
            this.propagate();
        }
    }

    private void emit(Section section, int index) {
        int emission = section.sourceEmission(index);
        if (emission == 0) {
            return;
        }
        if (emission > level(section.light(index))) {
            this.setLevel(section, index, emission);
        }
        this.increases.push(section, index, 0);
    }

    // darkens one block, true if it had light
    private boolean clear(Section section, int index) {
        int old = level(section.light(index));
        if (old == 0) {
            return false;
        }
        this.setLevel(section, index, 0);
        this.decreases.push(section, index, old);
        return true;
    }

    // hue is redone in the hue pass
    private void setLevel(Section section, int index, int level) {
        if (!section.lit() && level == 0) {
            return;
        }
        int[] rgb = this.flatRgb(section);
        int old = rgb[index];
        if (level == 0) {
            rgb[index] = 0;
            this.changed.push(section, index, 0);
        } else {
            rgb[index] = level << LEVEL_SHIFT | (old == 0 ? WHITE : old & 0xFFFFFF) | CHANGED;
            if ((old & CHANGED) == 0) {
                this.changed.push(section, index, 0);
            }
        }
        // only lit or not matters to what is packed (brightness is the engine's), hue changes touch it later
        if ((old == 0) != (level == 0)) {
            this.touch(section);
        }
    }

    private void touch(Section section) {
        section.version++;
        if (!section.dirty) {
            section.dirty = true;
            this.dirty.add(section.key);
        }
    }

    // vanilla style: take away every level that may have come from the darkened blocks, let what is left around
    // them shine back in, then redo the hue of everything whose light changed
    private void propagate() {
        CellQueue dec = this.decreases;
        while (!dec.isEmpty()) {
            Section section = dec.sections[dec.head];
            int index = dec.cells[dec.head];
            int old = dec.values[dec.head];
            dec.sections[dec.head] = null;
            dec.head = (dec.head + 1) & dec.mask;
            this.decreaseSteps++;
            int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
            for (int d = 0; d < 6; d++) {
                int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
                Section other = section;
                if ((nx | ny | nz) < 0 || nx > 15 || ny > 15 || nz > 15) {
                    other = section.next[d];
                    if (other == null) {
                        continue;
                    }
                    nx &= 15;
                    ny &= 15;
                    nz &= 15;
                }
                if (!other.lit()) {
                    continue;
                }
                int ni = (ny << 8) | (nz << 4) | nx;
                int level = level(other.light(ni));
                if (level == 0) {
                    continue;
                }
                // faces not checked: clearing too much only costs, the rest shines back in
                if (level <= old - opacity(other.info(ni))) {
                    this.setLevel(other, ni, 0);
                    dec.push(other, ni, level);
                    if (other.sourceEmission(ni) > 0) {
                        this.emit(other, ni);
                    }
                } else {
                    this.increases.push(other, ni, 0);
                }
            }
        }
        CellQueue inc = this.increases;
        while (!inc.isEmpty()) {
            Section section = inc.sections[inc.head];
            int index = inc.cells[inc.head];
            inc.sections[inc.head] = null;
            inc.head = (inc.head + 1) & inc.mask;
            int level = level(section.light(index));
            if (level <= 1) {
                continue;  // level 1 goes no further
            }
            this.increaseSteps++;
            long own = section.info(index);
            int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
            for (int d = 0; d < 6; d++) {
                int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
                Section other = section;
                if ((nx | ny | nz) < 0 || nx > 15 || ny > 15 || nz > 15) {
                    other = section.next[d];
                    if (other == null) {
                        continue;
                    }
                    nx &= 15;
                    ny &= 15;
                    nz &= 15;
                }
                if (!other.known) {
                    continue;
                }
                int ni = (ny << 8) | (nz << 4) | nx;
                long info = other.info(ni);
                if (blocked(own, info, d)) {
                    continue;
                }
                int arriving = level - opacity(info);
                if (arriving > level(other.light(ni))) {
                    this.setLevel(other, ni, arriving);
                    if (arriving > 1) {
                        inc.push(other, ni, 0);
                    }
                }
            }
        }
        long hueStart = System.nanoTime();
        this.huePass();
        long chanStart = System.nanoTime();
        this.hueNanos += chanStart - hueStart;
        if (CHANNELS) {
            this.chanPropagate();
            this.chanNanos += System.nanoTime() - chanStart;
        }
    }

    // wide blends: every block keeps its two strongest lights. entry = color id << 4 | level,
    // word = stronger << 16 | weaker, 0 = none. glass recolors, never dims
    private void chanEmit(Section section, int index) {
        int s = section.source(index);
        if (s == 0) {
            return;
        }
        int entry = colorId(s) << 4 | (s >>> 24 & 15);
        int cur = section.chan(index);
        int next = merge(cur, entry, 0);
        if (next != cur) {
            this.chanSet(section, index, next);
        }
        this.chanInc.push(section, index, 0);
    }

    private static boolean better(int a, int b) {
        return (a & 15) > (b & 15) || ((a & 15) == (b & 15) && a > b);
    }

    // merging this entry into the word would change nothing. word as merge() returns it: two colors, stronger first
    private static boolean holds(int word, int entry) {
        if (entry == 0) {
            return true;
        }
        int e0 = word >>> 16, e1 = word & 0xFFFF;
        if (e0 >> 4 == entry >> 4) {
            return e0 >= entry;
        }
        if (e1 >> 4 == entry >> 4) {
            return e1 >= entry;
        }
        return e1 != 0 && !better(entry, e1);
    }

    // the two strongest of a word plus up to two more entries, one per color (its highest level). unrolled, no
    // allocation (hot: called per neighbor per channel step). pair order is fixed: changing it changes results
    static int merge(int word, int x, int y) {
        int e0 = word >>> 16, e1 = word & 0xFFFF, e2 = x, e3 = y;
        if (e0 != 0 && e1 != 0 && (e0 >> 4) == (e1 >> 4)) {
            if (better(e1, e0)) e0 = e1;
            e1 = 0;
        }
        if (e0 != 0 && e2 != 0 && (e0 >> 4) == (e2 >> 4)) {
            if (better(e2, e0)) e0 = e2;
            e2 = 0;
        }
        if (e0 != 0 && e3 != 0 && (e0 >> 4) == (e3 >> 4)) {
            if (better(e3, e0)) e0 = e3;
            e3 = 0;
        }
        if (e1 != 0 && e2 != 0 && (e1 >> 4) == (e2 >> 4)) {
            if (better(e2, e1)) e1 = e2;
            e2 = 0;
        }
        if (e1 != 0 && e3 != 0 && (e1 >> 4) == (e3 >> 4)) {
            if (better(e3, e1)) e1 = e3;
            e3 = 0;
        }
        if (e2 != 0 && e3 != 0 && (e2 >> 4) == (e3 >> 4)) {
            if (better(e3, e2)) e2 = e3;
            e3 = 0;
        }
        int first = 0, second = 0;
        if (e0 != 0) {
            first = e0;
        }
        if (e1 != 0) {
            if (first == 0 || better(e1, first)) {
                second = first;
                first = e1;
            } else {
                second = e1;
            }
        }
        if (e2 != 0) {
            if (first == 0 || better(e2, first)) {
                second = first;
                first = e2;
            } else if (second == 0 || better(e2, second)) {
                second = e2;
            }
        }
        if (e3 != 0) {
            if (first == 0 || better(e3, first)) {
                second = first;
                first = e3;
            } else if (second == 0 || better(e3, second)) {
                second = e3;
            }
        }
        return first << 16 | second;
    }

    // channels only live where the level flood has light: gone dark = cleared, newly lit = filled from around
    private void chanLitChanged(Section section, int index) {
        int chan = section.chan(index);
        if (section.light(index) == 0) {
            if (chan != 0) {
                this.chanClear(section, index);
            }
            return;
        }
        if (chan != 0) {
            return;
        }
        int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
        for (int d = 0; d < 6; d++) {
            int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
            Section other = section;
            if ((nx | ny | nz) < 0 || nx > 15 || ny > 15 || nz > 15) {
                other = section.next[d];
                if (other == null) {
                    continue;
                }
            }
            int ni = cellIndex(nx, ny, nz);
            if (other.chan(ni) != 0) {
                this.chanInc.push(other, ni, 0);
            }
        }
        if (section.source(index) != 0) {
            this.chanEmit(section, index);
        }
    }

    private void chanClear(Section section, int index) {
        int old = section.chan(index);
        if (old != 0) {
            this.chanSet(section, index, 0);
            this.chanDec.push(section, index, old);
        }
    }

    private void chanSet(Section section, int index, int word) {
        if (!section.hasChan() && word == 0) {
            return;
        }
        this.flatChan(section)[index] = word;
        this.touch(section);
    }

    // one light into a block: its level down by the block's opacity like vanilla, recolored by glass. 0 = stops
    private static int carry(int entry, long to) {
        if (entry == 0) {
            return 0;
        }
        int level = (entry & 15) - opacity(to);
        if (level <= 0) {
            return 0;
        }
        int id = entry >>> 4;
        int filter = (int) (to >>> FILTER_SHIFT) & 63;
        if (filter != 0) {
            id = tinted(id, filter);
        }
        return id << 4 | level;
    }

    // vanilla style per light: clear what may have come from the removed lights, let the rest shine back in
    private void chanPropagate() {
        CellQueue dec = this.chanDec;
        while (!dec.isEmpty()) {
            Section section = dec.sections[dec.head];
            int index = dec.cells[dec.head];
            int old = dec.values[dec.head];
            dec.sections[dec.head] = null;
            dec.head = (dec.head + 1) & dec.mask;
            this.chanSteps++;
            int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
            for (int d = 0; d < 6; d++) {
                int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
                Section other = section;
                if ((nx | ny | nz) < 0 || nx > 15 || ny > 15 || nz > 15) {
                    other = section.next[d];
                    if (other == null) {
                        continue;
                    }
                    nx &= 15;
                    ny &= 15;
                    nz &= 15;
                }
                if (!other.hasChan()) {
                    continue;
                }
                int ni = (ny << 8) | (nz << 4) | nx;
                int cur = other.chan(ni);
                if (cur == 0) {
                    continue;
                }
                long to = other.info(ni);
                int came1 = carry(old >>> 16, to), came2 = carry(old & 0xFFFF, to);
                int keepA = cur >>> 16, keepB = cur & 0xFFFF, removed = 0;
                if (from(keepA, came1, came2)) {
                    removed = keepA;
                    keepA = 0;
                }
                if (from(keepB, came1, came2)) {
                    removed = removed == 0 ? keepB : removed << 16 | keepB;
                    keepB = 0;
                }
                if (removed != 0) {
                    this.chanSet(other, ni, merge(0, keepA, keepB));
                    dec.push(other, ni, removed);
                    if (other.source(ni) != 0) {
                        this.chanEmit(other, ni);
                    }
                }
                if ((keepA | keepB) != 0) {
                    this.chanInc.push(other, ni, 0);
                }
            }
        }
        CellQueue inc = this.chanInc;
        while (!inc.isEmpty()) {
            Section section = inc.sections[inc.head];
            int index = inc.cells[inc.head];
            inc.sections[inc.head] = null;
            inc.head = (inc.head + 1) & inc.mask;
            int word = section.chan(index);
            if (word == 0) {
                continue;
            }
            this.chanSteps++;
            long own = section.info(index);
            int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
            for (int d = 0; d < 6; d++) {
                int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
                Section other = section;
                if ((nx | ny | nz) < 0 || nx > 15 || ny > 15 || nz > 15) {
                    other = section.next[d];
                    if (other == null) {
                        continue;
                    }
                    nx &= 15;
                    ny &= 15;
                    nz &= 15;
                }
                if (!other.known) {
                    continue;
                }
                int ni = (ny << 8) | (nz << 4) | nx;
                long to = other.info(ni);
                if (blocked(own, to, d) || other.light(ni) == 0) {
                    continue;
                }
                int cur = other.chan(ni);
                int in1 = carry(word >>> 16, to), in2 = carry(word & 0xFFFF, to);
                if (holds(cur, in1) && holds(cur, in2)) {
                    continue;
                }
                int next = merge(cur, in1, in2);
                if (next != cur) {
                    this.chanSet(other, ni, next);
                    inc.push(other, ni, 0);
                }
            }
        }
    }

    // entry may have come from one of these (same color, no brighter): clear it, the rest shines back in
    private static boolean from(int entry, int came1, int came2) {
        if (entry == 0) {
            return false;
        }
        return (came1 != 0 && (came1 >> 4) == (entry >> 4) && (entry & 15) <= (came1 & 15))
                || (came2 != 0 && (came2 >> 4) == (entry >> 4) && (entry & 15) <= (came2 & 15));
    }

    // full hue: each of the two lights weighted by vanilla's brightness at its own level, brightest 255. 0 = none
    static int chanHue(int word) {
        if (word == 0) {
            return 0;
        }
        // stronger first, no array per call
        float r = 0, g = 0, b = 0;
        int entry = word >>> 16;
        if (entry != 0) {
            float w = BRIGHT[entry & 15];
            if (blend == 2) {
                w *= w;
            }
            int c = COLORS[entry >>> 4];
            r += ((c >> 16) & 0xFF) * w;
            g += ((c >> 8) & 0xFF) * w;
            b += (c & 0xFF) * w;
        }
        entry = word & 0xFFFF;
        if (entry != 0) {
            float w = BRIGHT[entry & 15];
            if (blend == 2) {
                w *= w;
            }
            int c = COLORS[entry >>> 4];
            r += ((c >> 16) & 0xFF) * w;
            g += ((c >> 8) & 0xFF) * w;
            b += (c & 0xFF) * w;
        }
        float max = Math.max(r, Math.max(g, b));
        if (max <= 0) {
            return 0;
        }
        return Math.round(r / max * 255) << 16 | Math.round(g / max * 255) << 8 | Math.round(b / max * 255);
    }

    // false once a hue pass was skipped (see huePass)
    private boolean huesKept = true;

    // blend setting changed: every lit section's hue is redone at the next pack
    public void blendChanged() {
        this.settle();
        if (blend == 1 && !this.huesKept) {
            this.huesKept = true;
            for (Section section : this.sections.values()) {
                for (int i = 0; section.lit() && i < 4096; i++) {
                    if (section.light(i) != 0) {
                        this.changed.push(section, i, 0);
                    }
                }
            }
            this.huePass();
        }
        for (Section section : this.sections.values()) {
            if (section.lit()) {
                this.touch(section);
            }
        }
    }

    // raw channel word, for tests
    int chanAt(int x, int y, int z) {
        Section section = this.sections.get(sectionKey(x >> 4, y >> 4, z >> 4));
        return section == null ? 0 : section.chan(cellIndex(x, y, z));
    }

    // tests: level the light emitted at s reaches x with in the two-lights field, 0 if none, -1 if s holds no light
    public int chanLevel(int x, int y, int z, int sx, int sy, int sz) {
        int own = chanAt(sx, sy, sz) >>> 16;
        if ((own & 15) != 15) {
            return -1;
        }
        int word = chanAt(x, y, z);
        for (int e : new int[]{word >>> 16, word & 0xFFFF}) {
            if (e != 0 && e >>> 4 == own >>> 4) {
                return e & 15;
            }
        }
        return 0;
    }

    // hue of every block whose light changed and of its neighbors, brightest first: a block mixes only brighter
    // ones, so each is done once, after everything it mixes
    private void huePass() {
        // wide blends read the channel words, nothing reads this hue
        boolean hues = !CHANNELS || blend == 1;
        this.huesKept &= hues;
        CellQueue ch = this.changed;
        while (!ch.isEmpty()) {
            Section section = ch.sections[ch.head];
            int index = ch.cells[ch.head];
            ch.sections[ch.head] = null;
            ch.head = (ch.head + 1) & ch.mask;
            if (section.lit()) {
                int[] rgb = this.flatRgb(section);
                rgb[index] &= ~CHANGED;
            }
            if (CHANNELS) {
                this.chanLitChanged(section, index);
            }
            if (!hues) {
                continue;
            }
            this.markHue(section, index);
            int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
            for (int d = 0; d < 6; d++) {
                int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
                Section other = section;
                if ((nx | ny | nz) < 0 || nx > 15 || ny > 15 || nz > 15) {
                    other = section.next[d];
                    if (other == null) {
                        continue;
                    }
                }
                this.markHue(other, cellIndex(nx, ny, nz));
            }
        }
        for (int level = hues ? 15 : 0; level >= 1; level--) {
            CellQueue q = this.hueQueue[level];
            while (!q.isEmpty()) {
                Section section = q.sections[q.head];
                int index = q.cells[q.head];
                q.sections[q.head] = null;
                q.head = (q.head + 1) & q.mask;
                int[] rgb = this.flatRgb(section);
                int light = rgb[index] & ~MARK;
                rgb[index] = light;
                if (level(light) != level) {
                    continue;  // cannot happen, levels are final here
                }
                this.hueSteps++;
                int hue = this.mix(section, index, level);
                if (hue == (light & 0xFFFFFF)) {
                    continue;
                }
                rgb[index] = level << LEVEL_SHIFT | hue;
                this.touch(section);
                // dimmer neighbors mix this one
                int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
                for (int d = 0; d < 6; d++) {
                    int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
                    Section other = section;
                    if ((nx | ny | nz) < 0 || nx > 15 || ny > 15 || nz > 15) {
                        other = section.next[d];
                        if (other == null) {
                            continue;
                        }
                    }
                    int ni = cellIndex(nx, ny, nz);
                    int l = level(other.light(ni));
                    if (l > 0 && l < level) {
                        this.markHue(other, ni);
                    }
                }
            }
        }
    }

    private void markHue(Section section, int index) {
        if (!section.lit() || !section.known) {
            return;
        }
        int light = section.light(index);
        if (light == 0 || (light & MARK) != 0) {
            return;
        }
        this.flatRgb(section)[index] = light | MARK;
        this.hueQueue[level(light)].push(section, index, 0);
    }

    // strictly brighter neighbors (weight level^2), dimmer emitting ones pass their color (weight emission^2).
    // an emitting block stores only light passing through it and takes nothing from dimmer emitters
    private int mix(Section section, int index, int level) {
        long r = 0, g = 0, b = 0;
        int source = section.source(index);
        long own = section.info(index);
        int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
        for (int d = 0; d < 6; d++) {
            int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
            Section other = section;
            if ((nx | ny | nz) < 0 || nx > 15 || ny > 15 || nz > 15) {
                other = section.next[d];
                if (other == null || !other.known) {
                    continue;
                }
                nx &= 15;
                ny &= 15;
                nz &= 15;
            }
            int ni = (ny << 8) | (nz << 4) | nx;
            if (blocked(other.info(ni), own, d ^ 1)) {
                continue;
            }
            int light = other.light(ni);
            int l = level(light);
            int s = other.source(ni);
            int hue, w;
            if (s != 0 && (l > level || source == 0)) {
                // its own color, then what passes through it on top of its emission
                int e = s >>> 24 & 15;
                w = WEIGHT[e];
                r += (long) ((s >> 16) & 0xFF) * w;
                g += (long) ((s >> 8) & 0xFF) * w;
                b += (long) (s & 0xFF) * w;
                if (l <= e || l <= level) {
                    continue;
                }
                hue = light & 0xFFFFFF;
                w = WEIGHT[l] - WEIGHT[e];
            } else if (l > level) {
                hue = light & 0xFFFFFF;
                w = WEIGHT[l];
            } else {
                continue;
            }
            r += (long) ((hue >> 16) & 0xFF) * w;
            g += (long) ((hue >> 8) & 0xFF) * w;
            b += (long) (hue & 0xFF) * w;
        }
        int filter = (int) (own >>> FILTER_SHIFT) & 63;
        if (filter != 0) {
            int tint = FILTERS[filter];
            r *= (tint >> 16) & 0xFF;
            g *= (tint >> 8) & 0xFF;
            b *= tint & 0xFF;
        }
        long max = Math.max(r, Math.max(g, b));
        if (max == 0) {
            return source != 0 ? source & 0xFFFFFF : WHITE;
        }
        return (int) ((r * 255 + max / 2) / max) << 16 | (int) ((g * 255 + max / 2) / max) << 8 | (int) ((b * 255 + max / 2) / max);
    }


    // 0xRRGGBB, 0 if unlit or not computed yet
    public int hueAt(int x, int y, int z) {
        Section section = this.sections.get(sectionKey(x >> 4, y >> 4, z >> 4));
        if (section == null || !section.seeded) {
            return 0;
        }
        int index = cellIndex(x, y, z);
        if (section.level(index) == 0) {
            return 0;
        }
        int[] hue = this.hue(section);
        return hue == null ? 0 : hue[index];
    }

    // own light level of the colored field, for tests (vanilla rules, so matches vanilla's)
    int fieldLevelAt(int x, int y, int z) {
        Section section = this.sections.get(sectionKey(x >> 4, y >> 4, z >> 4));
        return section == null ? 0 : level(section.light(cellIndex(x, y, z)));
    }

    // raw field light, for tests
    int lightAt(int x, int y, int z) {
        Section section = this.sections.get(sectionKey(x >> 4, y >> 4, z >> 4));
        return section == null ? 0 : section.light(cellIndex(x, y, z));
    }

    // hue per cell where the engine has light: own field's color, else spread from colored neighbors
    // (light this field cant trace: longer reach of another engine, light from no known source), else white.
    // null if nothing lit
    private int @Nullable [] hue(Section section) {
        if (this.hueOf == section && this.hueVersion == section.version) {
            return this.hueScratch;
        }
        byte[] levels = section.levels;
        if (!section.lit() && levels == null && section.sources.isEmpty()) {
            return null;
        }
        this.hueBuilds++;
        int[] hue = this.hueScratch;
        byte[] state = this.fallbackState;
        int pendingCount = 0;
        if (section.rgb != null || section.chan != null) {
            this.flatten(section);  // being solved: read it flat
            int[] rgb = section.rgb;
            int[] chan = blend != 1 ? section.chan : null;
            for (int i = 0; i < 4096; i++) {
                int light = rgb == null ? 0 : rgb[i];
                int word = chan == null || light == 0 ? 0 : chan[i];
                hue[i] = word != 0 ? chanHue(word) : light & 0xFFFFFF;
                if (light == 0 && levels != null && nibble(levels, i) > 0) {
                    state[i] = 1;
                    pendingCount++;
                } else {
                    state[i] = 0;
                }
            }
        } else {
        int[][] rgb = section.rgbB;
        int[][] chan = blend != 1 ? section.chanB : null;
        for (int at = 0; at < 64; at++) {
            int[] lights = rgb == null ? null : rgb[at];
            int[] words = chan == null || lights == null ? null : chan[at];
            for (int c = 0, k = at << 6; c < 64; c++, k++) {
                int i = BRICK_ORDER[k];
                int light = lights == null ? 0 : lights[c];
                int word = words == null || light == 0 ? 0 : words[c];
                hue[i] = word != 0 ? chanHue(word) : light & 0xFFFFFF;
                if (light == 0 && levels != null && nibble(levels, i) > 0) {
                    state[i] = 1;
                    pendingCount++;
                } else {
                    state[i] = 0;
                }
            }
        }
        }
        if (pendingCount > 0) {
            // spread outward from colored blocks, nearest first
            this.fallbackCells += pendingCount;
            int[] queue = this.pendingScratch;
            int head = 0, tail = 0;
            for (int i = 0; i < 4096; i++) {
                if (state[i] == 1 && this.fromNeighbors(section, hue, i) != 0) {
                    state[i] = 2;
                    queue[tail++] = i;
                }
            }
            while (head < tail) {
                int index = queue[head++];
                hue[index] = this.fromNeighbors(section, hue, index);
                state[index] = 0;
                int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
                for (int d = 0; d < 6; d++) {
                    int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
                    if ((nx | ny | nz) >= 0 && nx < 16 && ny < 16 && nz < 16) {
                        int ni = (ny << 8) | (nz << 4) | nx;
                        if (state[ni] == 1) {
                            state[ni] = 2;
                            queue[tail++] = ni;
                        }
                    }
                }
            }
            for (int i = 0; i < 4096; i++) {
                if (state[i] == 1) {
                    hue[i] = WHITE;
                }
            }
        }
        this.hueOf = section;
        this.hueVersion = section.version;
        return hue;
    }

    private int fromNeighbors(Section section, int[] hue, int index) {
        int r = 0, g = 0, b = 0;
        int x = index & 15, y = index >> 8, z = (index >> 4) & 15;
        for (int d = 0; d < 6; d++) {
            int nx = x + DX[d], ny = y + DY[d], nz = z + DZ[d];
            int h;
            if ((nx | ny | nz) >= 0 && nx < 16 && ny < 16 && nz < 16) {
                h = hue[(ny << 8) | (nz << 4) | nx];
            } else {
                Section other = section.next[d];
                int ni = cellIndex(nx, ny, nz);
                int light = other == null ? 0 : other.light(ni);
                int word = light == 0 || blend == 1 ? 0 : other.chan(ni);
                h = light == 0 ? 0 : word != 0 ? chanHue(word) : light & 0xFFFFFF;
            }
            if (h != 0) {
                r += (h >> 16) & 0xFF;
                g += (h >> 8) & 0xFF;
                b += h & 0xFF;
            }
        }
        return r + g + b == 0 ? 0 : normalizeFloat(r, g, b);
    }

    public void drainDirty(LongConsumer consumer) {
        if (this.holdSince != 0) {
            if (System.nanoTime() - this.holdSince < HOLD_NANOS) {
                return;
            }
            this.holdSince = 0;
        }
        var it = this.dirty.iterator();
        while (it.hasNext()) {
            long key = it.nextLong();
            Section section = this.sections.get(key);
            if (section != null) {
                section.dirty = false;
                section.activeAt = this.clock;
                if (section.rgbB != null && Bricks.prune(section.rgbB)) {
                    section.rgbB = null;
                    section.version++;
                }
                if (section.chanB != null && Bricks.prune(section.chanB)) {
                    section.chanB = null;
                }
            }
            if (this.trackFar) {
                this.farDirty.remove(key);
            }
            consumer.accept(key);
        }
        this.dirty.clear();
        this.compactIdle(false);
    }

    // flat while written, packed into bricks once idle this long
    private static final long IDLE_NANOS = 1_000_000_000L;
    private final ObjectArrayList<Section> active = new ObjectArrayList<>();
    // set once per drain, cheaper than a clock read per write
    private long clock = System.nanoTime();
    private long lastSweep;
    private long expansions, compactions, compactNanos;

    private int[] flatRgb(Section section) {
        if (section.rgb == null) {
            if (section.rgbB != null) {
                this.expansions++;
            }
            section.rgb = section.rgbB == null ? new int[4096] : unbrick(section.rgbB);
            section.rgbB = null;
            this.activate(section);
        }
        section.activeAt = this.clock;
        return section.rgb;
    }

    private int[] flatChan(Section section) {
        if (section.chan == null) {
            section.chan = section.chanB == null ? new int[4096] : unbrick(section.chanB);
            section.chanB = null;
            this.activate(section);
        }
        section.activeAt = this.clock;
        return section.chan;
    }

    // both arrays flat, for loops that read every cell
    private void flatten(Section section) {
        if (section.rgbB != null) {
            this.flatRgb(section);
        }
        if (section.chanB != null) {
            this.flatChan(section);
        }
    }

    private void activate(Section section) {
        if (!section.active) {
            section.active = true;
            this.active.add(section);
        }
    }

    public boolean hasFlat() {
        return !this.active.isEmpty();
    }

    // packs sections not written for IDLE_NANOS into bricks. all = also the ones just written (worker idle)
    public void compactIdle(boolean all) {
        long now = System.nanoTime();
        this.clock = now;
        if (!all && now - this.lastSweep < IDLE_NANOS / 4) {
            return;
        }
        this.lastSweep = now;
        long start = now;
        int kept = 0;
        for (int i = 0; i < this.active.size(); i++) {
            Section section = this.active.get(i);
            if (!all && now - section.activeAt < IDLE_NANOS) {
                this.active.set(kept++, section);
                continue;
            }
            section.active = false;
            this.compactions++;
            if (section.rgb != null) {
                section.rgbB = brick(section.rgb);
                section.rgb = null;
                if (section.rgbB == null) {
                    section.version++;
                }
            }
            if (section.chan != null) {
                section.chanB = brick(section.chan);
                section.chan = null;
            }
        }
        this.active.size(kept);
        this.compactNanos += System.nanoTime() - start;
    }

    public String storageStats() {
        return "flat now " + this.active.size() + ", expansions " + this.expansions + ", compactions " + this.compactions
                + ", compacting " + this.compactNanos / 1_000_000 + " ms";
    }

    private static long storageBytes(int @Nullable [] flat, int @Nullable [][] bricks) {
        return flat != null ? 16 + 4096 * 4 : bricks != null ? Bricks.bytes(bricks) : 0;
    }

    // dynamic light only. call after drainDirty: what that still holds back waits here too, packing it would show
    // the removed light's color gone early
    public void drainRepack(LongConsumer consumer) {
        var it = this.repack.iterator();
        while (it.hasNext()) {
            long key = it.nextLong();
            if (this.holdSince == 0 || !this.dirty.contains(key)) {
                consumer.accept(key);
            }
        }
        this.repack.clear();
    }

    // color same but distant color might be complete now
    public void drainFarDirty(LongConsumer consumer) {
        var it = this.farDirty.iterator();
        while (it.hasNext()) {
            consumer.accept(it.nextLong());
        }
        this.farDirty.clear();
    }

    // half res: 512 cells, hue of 2x2x2 blocks in the low 24 bits, lit mask in the top 8 (bit = x&1 | (y&1) << 1 | (z&1) << 2).
    // sources own blocks left out except KEEP_OWN. false if unloaded or no light
    public boolean pack(long key, int[] out) {
        this.packs++;
        Section section = this.sections.get(key);
        if (section == null) {
            return false;
        }
        int sx = sectionX(key), sy = sectionY(key), sz = sectionZ(key);
        DynamicLight[] lights = this.dynamicReaching(sx, sy, sz);
        int[] hue = section.seeded ? this.hue(section) : null;
        if (hue == null && lights.length == 0) {
            return false;
        }
        int[] h = this.pendingScratch;
        if (hue == null) {
            Arrays.fill(h, 0);
        } else {
            System.arraycopy(hue, 0, h, 0, 4096);
        }
        int[] level = this.levelScratch;
        byte[] levels = section.levels;
        if (levels == null) {
            Arrays.fill(level, 0);
        } else {
            for (int j = 0; j < 2048; j++) {
                int v = levels[j];
                level[j << 1] = v & 15;
                level[j << 1 | 1] = v >> 4 & 15;
            }
        }
        if (!section.sources.isEmpty()) {
            for (Int2IntMap.Entry e : section.sources.int2IntEntrySet()) {
                if ((e.getIntValue() & KEEP_OWN) == 0) {
                    h[e.getIntKey()] = 0;
                    level[e.getIntKey()] = 0;
                }
            }
        }
        if (lights.length == 0) {
            return packStill(h, level, out);
        }
        boolean any = false;
        for (int cy = 0; cy < 8; cy++) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    int r = 0, g = 0, b = 0, mask = 0;
                    for (int o = 0; o < 8; o++) {
                        int lx = cx * 2 + (o & 1), ly = cy * 2 + ((o >> 1) & 1), lz = cz * 2 + ((o >> 2) & 1);
                        int i = (ly << 8) | (lz << 4) | lx;
                        int c = h[i];
                        int l = level[i];
                        if (lights.length > 0 && (c != 0 || !section.sources.containsKey(i))) {
                            this.mixDynamic(lights, sx * 16 + lx, sy * 16 + ly, sz * 16 + lz, c, l);
                            c = this.mixedHue;
                            l = Math.round(this.mixedLevel);
                        }
                        if (c == 0 || l <= 0) {
                            continue;
                        }
                        mask |= 1 << o;
                        int w = l;
                        r += ((c >> 16) & 0xFF) * w;
                        g += ((c >> 8) & 0xFF) * w;
                        b += (c & 0xFF) * w;
                    }
                    int packed = 0;
                    if (mask != 0) {
                        int max = Math.max(1, Math.max(r, Math.max(g, b)));
                        packed = mask << 24 | ((r * 255 + max / 2) / max) << 16 | ((g * 255 + max / 2) / max) << 8 | ((b * 255 + max / 2) / max);
                        any = true;
                    }
                    out[(cy << 6) | (cz << 3) | cx] = packed;
                }
            }
        }
        return any;
    }

    // block offsets inside a 2x2x2 cell, bit order of the lit mask
    private static final int[] CELL_BLOCKS = {0, 1, 256, 257, 16, 17, 272, 273};

    // no dynamic light near: same cells as the loop in pack()
    private static boolean packStill(int[] h, int[] level, int[] out) {
        boolean any = false;
        for (int cell = 0; cell < 512; cell++) {
            int base = (cell >> 6) << 9 | (cell >> 3 & 7) << 5 | (cell & 7) << 1;
            int r = 0, g = 0, b = 0, mask = 0;
            for (int o = 0; o < 8; o++) {
                int i = base + CELL_BLOCKS[o];
                int c = h[i];
                int w = level[i];
                if (c == 0 || w <= 0) {
                    continue;
                }
                mask |= 1 << o;
                r += (c >> 16 & 0xFF) * w;
                g += (c >> 8 & 0xFF) * w;
                b += (c & 0xFF) * w;
            }
            int packed = 0;
            if (mask != 0) {
                int max = Math.max(1, Math.max(r, Math.max(g, b)));
                packed = mask << 24 | ((r * 255 + max / 2) / max) << 16 | ((g * 255 + max / 2) / max) << 8 | ((b * 255 + max / 2) / max);
                any = true;
            }
            out[cell] = packed;
        }
        return any;
    }

    private final int[] levelScratch = new int[4096];
    private final long[] sourceBits = new long[64];

    // pack() cell -> r, g, b 0..1 (hue), null if no lit block in it
    public static float @Nullable [] unpackCell(int packed) {
        if ((packed >>> 24) == 0) {
            return null;
        }
        return new float[]{((packed >> 16) & 0xFF) / 255f, ((packed >> 8) & 0xFF) / 255f, (packed & 0xFF) / 255f};
    }

    private DynamicLight[] dynamicReaching(int sx, int sy, int sz) {
        if (this.dynamic.length == 0) {
            return this.dynamic;
        }
        return Arrays.stream(this.dynamic).filter(light -> light.reaches(sx, sy, sz)).toArray(DynamicLight[]::new);
    }

    // mixDynamic output
    private int mixedHue;
    private float mixedLevel;

    // own hue/level with dynamic lights at the block mixed in
    private void mixDynamic(DynamicLight[] lights, int x, int y, int z, int hue, float level) {
        float dynamic = 0f, r = 0f, g = 0f, b = 0f;
        for (DynamicLight light : lights) {
            float l = (float) light.levelAt(x, y, z);
            if (l <= 0f) {
                continue;
            }
            dynamic = Math.max(dynamic, l);
            float w = l * l;
            r += ((light.rgb() >> 16) & 0xFF) * w;
            g += ((light.rgb() >> 8) & 0xFF) * w;
            b += (light.rgb() & 0xFF) * w;
        }
        if (dynamic <= 0f) {
            this.mixedHue = hue;
            this.mixedLevel = level;
            return;
        }
        int lit = normalizeFloat(r, g, b);
        if (hue != 0) {
            float own = level * level, theirs = dynamic * dynamic;
            float sum = own + theirs;
            lit = normalizeFloat(((hue >> 16) & 0xFF) * own / sum + ((lit >> 16) & 0xFF) * theirs / sum,
                    ((hue >> 8) & 0xFF) * own / sum + ((lit >> 8) & 0xFF) * theirs / sum,
                    (hue & 0xFF) * own / sum + (lit & 0xFF) * theirs / sum);
        }
        this.mixedHue = lit;
        this.mixedLevel = Math.max(level, dynamic);
    }

    private static int normalizeFloat(float r, float g, float b) {
        float max = Math.max(r, Math.max(g, b));
        if (max <= 0f) {
            return 0;
        }
        float s = 255f / max;
        int packed = (Math.round(r * s) << 16) | (Math.round(g * s) << 8) | Math.round(b * s);
        return packed == 0 ? WHITE : packed;
    }

    // 8x8x8 cell, layout packFar() writes
    public static int farIndex(int x, int y, int z) {
        return (((y & 15) >> 3) << 2) | (((z & 15) >> 3) << 1) | ((x & 15) >> 3);
    }

    // 8 Rgb9e5, one per 8x8x8, average of hue * brightness. what's kept for LOD terrain after the chunk unloads.
    // false if unloaded or no light
    public boolean packFar(long key, int[] out) {
        Section section = this.sections.get(key);
        if (section == null || !section.seeded) {
            return false;
        }
        int[] hue = this.hue(section);
        if (hue == null) {
            return false;
        }
        float[] sum = new float[24];
        byte[] levels = section.levels;
        long[] own = this.sourceBits;
        Arrays.fill(own, 0L);
        for (Int2IntMap.Entry e : section.sources.int2IntEntrySet()) {
            own[e.getIntKey() >> 6] |= 1L << e.getIntKey();
        }
        for (int i = 0; i < 4096; i++) {
            int h = hue[i];
            if (h == 0 || (own[i >> 6] >>> i & 1L) != 0) {
                continue;
            }
            int cell = farIndex(i & 15, i >> 8, (i >> 4) & 15) * 3;
            float w = (levels == null ? 0 : nibble(levels, i)) / (15f * 255f * 512f);
            sum[cell] += ((h >> 16) & 0xFF) * w;
            sum[cell + 1] += ((h >> 8) & 0xFF) * w;
            sum[cell + 2] += (h & 0xFF) * w;
        }
        boolean any = false;
        for (int c = 0; c < 8; c++) {
            out[c] = Rgb9e5.pack(sum[c * 3], sum[c * 3 + 1], sum[c * 3 + 2], 1.0e-6f);
            any |= out[c] != 0;
        }
        return any;
    }

    // only needed when distant color is kept (LOD mod installed)
    public void trackFar() {
        this.trackFar = true;
    }

    // loaded, can still be dark
    public boolean isLoaded(long key) {
        return this.sections.containsKey(key);
    }

    // section + the 4 beside it loaded. at the loaded edge light from the unloaded side is white, not worth keeping for LODs
    public boolean isSurrounded(long key) {
        int sx = sectionX(key), sy = sectionY(key), sz = sectionZ(key);
        return this.sections.containsKey(key)
                && this.sections.containsKey(sectionKey(sx - 1, sy, sz)) && this.sections.containsKey(sectionKey(sx + 1, sy, sz))
                && this.sections.containsKey(sectionKey(sx, sy, sz - 1)) && this.sections.containsKey(sectionKey(sx, sy, sz + 1));
    }

    public int loadedSections() {
        return this.sections.size();
    }

    // bytes held by sections (arrays only, not object headers)
    public long bytes() {
        long bytes = 0;
        for (Section section : this.sections.values()) {
            bytes += 96;  // section, its links and maps, about
            if (section.levels != null) {
                bytes += 2048;
            }
            bytes += storageBytes(section.rgb, section.rgbB) + storageBytes(section.chan, section.chanB);
            if (section.cells != null) {
                bytes += section.cells.bytes();
            }
            bytes += section.sources.size() * 16L;
        }
        return bytes;
    }

    public String queueReasons() {
        int known = 0, lit = 0, withBlocks = 0, nibble = 0;
        for (Section section : this.sections.values()) {
            known += section.known ? 1 : 0;
            lit += section.lit() ? 1 : 0;
            if (section.cells != null) {
                withBlocks++;
                nibble += section.cells.bits == 4 ? 1 : 0;
            }
        }
        return "seeded on load " + this.queuedBy[0] + ", blocks came later " + this.queuedBy[1]
                + ", source changes " + this.queuedBy[2] + ", block changes " + this.queuedBy[3]
                + "; flood steps " + this.increaseSteps + " up, " + this.decreaseSteps + " down, hue " + this.hueSteps + ", channels " + this.chanSteps + " (blend " + blend + ", channels " + CHANNELS + "; hue pass "
                + this.hueNanos / 1_000_000 + " ms, channel pass " + this.chanNanos / 1_000_000 + " ms)"
                + "; sections " + this.sections.size() + ", known " + known + ", lit " + lit + ", with block data " + withBlocks
                + " (" + nibble + " at 4 bits), " + (this.bytes() >> 20) + " MiB; block kinds " + infoCount
                + "; task ms: load " + this.loadNanos / 1_000_000 + " (decode " + this.decodeNanos / 1_000_000 + ", cells " + this.cellsNanos / 1_000_000
                + "), light " + this.lightNanos / 1_000_000
                + "; packed " + this.packs + ", hue built " + this.hueBuilds + ", fallback cells " + this.fallbackCells;
    }

    // diagnostics: where field memory goes and what each saving idea would cut. read while caught up (races the worker)
    public String memoryBreakdown(int csx, int csy, int csz, int radius) {
        long sections = 0, lit = 0, chanSections = 0, levelSections = 0, cellBytes = 0, sourceCount = 0;
        long[] litHist = new long[7];  // lit cells: 0, 1-64, 65-256, 257-1024, 1025-2048, 2049-4095, 4096
        long litCells = 0, chanOne = 0, chanTwo = 0, chanZero = 0;
        long sparseRgbSave = 0, sparseChanSave = 0, oneIdSections = 0, noOverlapSections = 0;
        long outWindow = 0, outWindowBytes = 0, outWindowChan = 0, out12Chan = 0;
        long flatNow = 0;
        long rgbBricks4 = 0, rgbBricks8 = 0, chanBricks4 = 0, chanBricks8 = 0, rgbBytes = 0, chanBytesAll = 0, ownMaps = 0;
        long[] b4 = new long[1], b8 = new long[1];
        it.unimi.dsi.fastutil.ints.IntOpenHashSet ids = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
        for (Section section : this.sections.values()) {
            sections++;
            long bytes = 0;
            if (section.levels != null) {
                levelSections++;
                bytes += 2048;
            }
            if (section.cells != null) {
                cellBytes += section.cells.bytes();
                bytes += section.cells.bytes();
            }
            sourceCount += section.sources.size();
            ownMaps += section.sources == NO_SOURCES ? 0 : 1;
            if (section.lit()) {
                lit++;
                flatNow += section.rgb != null ? 1 : 0;
                rgbBytes += storageBytes(section.rgb, section.rgbB);
                bytes += storageBytes(section.rgb, section.rgbB);
                int n = 0;
                b4[0] = 0;
                b8[0] = 0;
                for (int i = 0; i < 4096; i++) {
                    if ((section.light(i) >>> LEVEL_SHIFT & 15) != 0) {
                        n++;
                        brickMark(i, b4, b8);
                    }
                }
                rgbBricks4 += Long.bitCount(b4[0]);
                rgbBricks8 += Long.bitCount(b8[0]);
                litCells += n;
                litHist[n == 0 ? 0 : n <= 64 ? 1 : n <= 256 ? 2 : n <= 1024 ? 3 : n <= 2048 ? 4 : n < 4096 ? 5 : 6]++;
                sparseRgbSave += Math.max(0, 16384 - n * 6L);  // short index + int value
            }
            long chanBytes = 0;
            if (section.hasChan()) {
                chanSections++;
                chanBytes = storageBytes(section.chan, section.chanB);
                chanBytesAll += chanBytes;
                bytes += chanBytes;
                ids.clear();
                int nonzero = 0;
                boolean overlap = false;
                b4[0] = 0;
                b8[0] = 0;
                for (int i = 0; i < 4096; i++) {
                    int w = section.chan(i);
                    int a = w >>> 16, b = w & 0xFFFF;
                    if (a == 0 && b == 0) {
                        chanZero++;
                        continue;
                    }
                    nonzero++;
                    brickMark(i, b4, b8);
                    if (a != 0 && b != 0) {
                        chanTwo++;
                        overlap = true;
                    } else {
                        chanOne++;
                    }
                    if (a != 0) {
                        ids.add(a >>> 4);
                    }
                    if (b != 0) {
                        ids.add(b >>> 4);
                    }
                }
                sparseChanSave += Math.max(0, 16384 - nonzero * 6L);
                chanBricks4 += Long.bitCount(b4[0]);
                chanBricks8 += Long.bitCount(b8[0]);
                oneIdSections += ids.size() <= 1 ? 1 : 0;
                noOverlapSections += overlap ? 0 : 1;
            }
            long dx = Math.abs(sectionX(section.key) - csx), dy = Math.abs(sectionY(section.key) - csy), dz = Math.abs(sectionZ(section.key) - csz);
            if (dx > radius || dz > radius || dy > 15) {
                outWindow++;
                outWindowBytes += bytes;
                outWindowChan += chanBytes;
            }
            if (Math.max(dx, dz) > 12 || dy > 12) {
                out12Chan += chanBytes;
            }
        }
        return String.format("sections %d (lit %d, with levels %d, with chan %d); bytes: levels %d MiB, rgb %d MiB, chan %d MiB, cells %d MiB, sources %d, objects about %d MiB"
                        + "; lit cells per lit section: 0 %d, 1-64 %d, 65-256 %d, 257-1024 %d, 1025-2048 %d, 2049-4095 %d, 4096 %d (mean %d)"
                        + "; chan cells: empty %d, one light %d, two lights %d; chan sections with one light id %d, with no overlap %d"
                        + "; outside window r%d: %d sections, %d MiB (chan %d MiB); chan outside 12 sections %d MiB"
                        + "; bricks (sections lit %d): rgb 4^3 %d, 8^3 %d; chan 4^3 %d, 8^3 %d"
                        + "; savings: nibble levels %d MiB, sparse rgb %d MiB, sparse chan %d MiB, chan dropped where one id %d MiB, chan dropped outside window %d MiB",
                sections, lit, levelSections, chanSections, levelSections * 2048 >> 20, rgbBytes >> 20, chanBytesAll >> 20, cellBytes >> 20, sourceCount,
                sections * 150 + ownMaps * 350 >> 20,
                litHist[0], litHist[1], litHist[2], litHist[3], litHist[4], litHist[5], litHist[6], lit == 0 ? 0 : litCells / lit,
                chanZero, chanOne, chanTwo, oneIdSections, noOverlapSections,
                radius, outWindow, outWindowBytes >> 20, outWindowChan >> 20, out12Chan >> 20,
                lit, rgbBricks4, rgbBricks8, chanBricks4, chanBricks8,
                levelSections * 2048 >> 20, sparseRgbSave >> 20, sparseChanSave >> 20, oneIdSections * 16384 >> 20, outWindowChan >> 20)
                + "; storage: flat lit sections " + flatNow + ", " + this.storageStats();
    }

    // sets the bit of the 4^3 brick (of 64) and 8^3 brick (of 8) holding cell index i (x | z << 4 | y << 8 assumed below)
    private static void brickMark(int i, long[] b4, long[] b8) {
        int x = i & 15, z = i >> 4 & 15, y = i >> 8;
        b4[0] |= 1L << ((x >> 2) | (z >> 2) << 2 | (y >> 2) << 4);
        b8[0] |= 1L << ((x >> 3) | (z >> 3) << 1 | (y >> 3) << 2);
    }

    public long recomputes() {
        return this.recomputes;
    }

    // debug: blocks where this field has more light than the engine (light past a wall the engine stops).
    // count, then up to max entries x y z field engine
    public long[] aboveEngine(int max) {
        long count = 0;
        long[] out = new long[1 + max * 5];
        int n = 0;
        for (Section section : this.sections.values()) {
            if (!section.lit()) {
                continue;
            }
            int bx = sectionX(section.key) << 4, by = sectionY(section.key) << 4, bz = sectionZ(section.key) << 4;
            for (int i = 0; i < 4096; i++) {
                int field = level(section.light(i));
                int engine = section.level(i);
                if (field > engine) {
                    count++;
                    if (n < max) {
                        out[1 + n * 5] = bx + (i & 15);
                        out[2 + n * 5] = by + (i >> 8);
                        out[3 + n * 5] = bz + ((i >> 4) & 15);
                        out[4 + n * 5] = field;
                        out[5 + n * 5] = engine;
                        n++;
                    }
                }
            }
        }
        out[0] = count;
        return Arrays.copyOf(out, 1 + n * 5);
    }
}
