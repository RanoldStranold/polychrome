package net.ranold.polychrome.far;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import org.jspecify.annotations.Nullable;
import net.ranold.polychrome.field.HueField;
import net.ranold.polychrome.field.Rgb9e5;

import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.BitSet;

// coarse color for LODs: 8 Rgb9e5 per section (see HueField.packFar). store = every section ever colored, saved.
// gpu side = sections within RADIUS columns, layout must match far_colors.glsl: header, directory (4 ints a column),
// data (8 ints a slot, lowest y first). render thread only
public final class FarTable {

    public static final int CELLS = 8;
    public static final int HEADER_INTS = 8;
    public static final int RING = 512;
    // columns from the camera, must stay below RING / 2
    public static final int RADIUS = RING / 2 - 1;
    public static final int DIR_INTS = 4;
    public static final int DIR_START = HEADER_INTS;
    public static final int DATA_START = DIR_START + RING * RING * DIR_INTS;
    public static final int HEIGHTS = 64;
    // camera move in sections before the GPU set gets rechecked
    private static final int RECENTER_STEP = 16;
    private static final int START_SLOTS = 1 << 16;
    public static final int MAX_SLOTS = 1 << 23;
    private static final int MAX_BLOCK = HEIGHTS;
    // no section has this key: x is far outside any world
    public static final long NO_KEY = Long.MIN_VALUE;

    private final int lowY;

    // store
    private final Long2IntOpenHashMap storeSlot = new Long2IntOpenHashMap();
    private int[] storeData = new int[1024 * CELLS];
    // section in each store slot, NO_KEY = free
    private long[] storeKey = new long[1024];
    private final IntArrayList storeFree = new IntArrayList();
    private int storeTop;

    // gpu side, per ring column
    private final int[] colBase = new int[RING * RING];
    private final int[] colCap = new int[RING * RING];
    private final long[] colMask = new long[RING * RING];
    private final int[] colTag = new int[RING * RING];
    // per data slot: store slot shown there, -1 free
    private int[] slotStore = new int[START_SLOTS];
    private int slots = START_SLOTS;
    private int slotTop;
    // free blocks by size, index = log2(size)
    private final IntArrayList[] freeBlocks = new IntArrayList[Integer.numberOfTrailingZeros(MAX_BLOCK) + 1];
    private int residentCount;
    private boolean warnedFull, warnedHeight;
    // logged by FarColors, no game classes here (unit tests)
    private @Nullable String warning;

    // uploads
    private final BitSet dirtyDir = new BitSet();
    private final BitSet dirtyData = new BitSet();

    // camera
    private int centerX = Integer.MIN_VALUE / 2, centerZ = Integer.MIN_VALUE / 2;
    private int checkedX = Integer.MIN_VALUE / 2, checkedZ = Integer.MIN_VALUE / 2;
    private long[] recenterKeys = new long[0];
    private int recenterPos;

    public FarTable(int lowestSectionY) {
        this.lowY = lowestSectionY;
        this.storeSlot.defaultReturnValue(-1);
        Arrays.fill(this.slotStore, -1);
        for (int i = 0; i < this.freeBlocks.length; i++) {
            this.freeBlocks[i] = new IntArrayList();
        }
    }


    public void put(long key, int[] cells) {
        int slot = this.storeSlot.get(key);
        if (slot < 0) {
            slot = this.allocateStore();
            this.storeSlot.put(key, slot);
            this.storeKey[slot] = key;
        }
        System.arraycopy(cells, 0, this.storeData, slot * CELLS, CELLS);
        if (this.inWindow(key)) {
            this.makeResident(key, slot, true);
        } else {
            // left the window, recheck not done yet: dont show the old color meanwhile
            this.removeResident(key);
        }
    }

    // like put() but leaves known sections alone (loading from disk)
    public void putIfAbsent(long key, int[] cells) {
        if (!this.storeSlot.containsKey(key)) {
            this.put(key, cells);
        }
    }

    public void remove(long key) {
        int slot = this.storeSlot.remove(key);
        if (slot < 0) {
            return;
        }
        this.removeResident(key);
        this.storeKey[slot] = NO_KEY;
        this.storeFree.add(slot);
    }

    public int size() {
        return this.storeSlot.size();
    }

    public int residentCount() {
        return this.residentCount;
    }

    // store slots in use or free, for copying the store a slice at a time
    public int storeSlots() {
        return this.storeTop;
    }

    public void copyStore(int from, int to, long[] keys, int[] cells) {
        System.arraycopy(this.storeKey, from, keys, from, to - from);
        System.arraycopy(this.storeData, from * CELLS, cells, from * CELLS, (to - from) * CELLS);
    }

    // for saving
    public long[] snapshotKeys() {
        return this.storeSlot.keySet().toLongArray();
    }

    public int[] snapshotCells(long[] keys) {
        int[] out = new int[keys.length * CELLS];
        for (int i = 0; i < keys.length; i++) {
            int slot = this.storeSlot.get(keys[i]);
            if (slot >= 0) {
                System.arraycopy(this.storeData, slot * CELLS, out, i * CELLS, CELLS);
            }
        }
        return out;
    }

    private int allocateStore() {
        if (!this.storeFree.isEmpty()) {
            return this.storeFree.popInt();
        }
        if ((this.storeTop + 1) * CELLS > this.storeData.length) {
            this.storeData = Arrays.copyOf(this.storeData, this.storeData.length * 2);
            this.storeKey = Arrays.copyOf(this.storeKey, this.storeKey.length * 2);
        }
        return this.storeTop++;
    }


    // after RECENTER_STEP sections the whole store gets rechecked, a slice per recenterStep()
    public void setCenter(int sx, int sz) {
        this.centerX = sx;
        this.centerZ = sz;
        if (Math.max(Math.abs(sx - this.checkedX), Math.abs(sz - this.checkedZ)) >= RECENTER_STEP) {
            this.checkedX = sx;
            this.checkedZ = sz;
            this.recenterKeys = this.storeSlot.keySet().toLongArray();
            this.recenterPos = 0;
        }
    }

    // up to budget sections, true when done
    public boolean recenterStep(int budget) {
        int end = Math.min(this.recenterKeys.length, this.recenterPos + budget);
        for (; this.recenterPos < end; this.recenterPos++) {
            long key = this.recenterKeys[this.recenterPos];
            int slot = this.storeSlot.get(key);
            if (slot < 0) {
                continue;
            }
            if (this.inWindow(key)) {
                this.makeResident(key, slot, false);
            } else {
                this.removeResident(key);
            }
        }
        if (this.recenterPos >= this.recenterKeys.length) {
            this.recenterKeys = new long[0];
            this.recenterPos = 0;
            return true;
        }
        return false;
    }

    private boolean inWindow(long key) {
        return Math.abs(HueField.sectionX(key) - this.centerX) <= RADIUS && Math.abs(HueField.sectionZ(key) - this.centerZ) <= RADIUS;
    }


    // must match far_colors.glsl
    public static int column(int sx, int sz) {
        return ((sz & (RING - 1)) << 9) | (sx & (RING - 1));
    }

    public static int tag(int sx, int sz) {
        return (sx & 0xFFFF) | (sz << 16);
    }

    private void makeResident(long key, int storeSlot, boolean changed) {
        int sx = HueField.sectionX(key), sz = HueField.sectionZ(key);
        int bit = HueField.sectionY(key) - this.lowY;
        if (bit < 0 || bit >= HEIGHTS) {
            if (!this.warnedHeight) {
                this.warnedHeight = true;
                this.warning = "Distant light color only covers " + HEIGHTS + " sections up from y " + this.lowY * 16
                        + "; light at y " + HueField.sectionY(key) * 16 + " stays white";
            }
            return;
        }
        int c = column(sx, sz);
        int tag = tag(sx, sz);
        long mask = this.colMask[c];
        if (mask != 0 && this.colTag[c] != tag) {
            this.evict(c);
            mask = 0;
        }
        int count = Long.bitCount(mask);
        int rank = Long.bitCount(mask & ((1L << bit) - 1));
        if ((mask & (1L << bit)) != 0) {
            int slot = this.colBase[c] + rank;
            this.slotStore[slot] = storeSlot;
            if (changed) {
                this.dirtyData.set(slot);
            }
            return;
        }
        if (count + 1 > this.colCap[c] && !this.resize(c, count, this.colCap[c] == 0 ? 1 : this.colCap[c] * 2)) {
            return;
        }
        int base = this.colBase[c];
        System.arraycopy(this.slotStore, base + rank, this.slotStore, base + rank + 1, count - rank);
        this.slotStore[base + rank] = storeSlot;
        this.dirtyData.set(base + rank, base + count + 1);
        this.colMask[c] = mask | (1L << bit);
        this.colTag[c] = tag;
        this.dirtyDir.set(c);
        this.residentCount++;
    }

    private void removeResident(long key) {
        int sx = HueField.sectionX(key), sz = HueField.sectionZ(key);
        int bit = HueField.sectionY(key) - this.lowY;
        if (bit < 0 || bit >= HEIGHTS) {
            return;
        }
        int c = column(sx, sz);
        long mask = this.colMask[c];
        if (this.colTag[c] != tag(sx, sz) || (mask & (1L << bit)) == 0) {
            return;
        }
        int count = Long.bitCount(mask);
        int rank = Long.bitCount(mask & ((1L << bit) - 1));
        int base = this.colBase[c];
        System.arraycopy(this.slotStore, base + rank + 1, this.slotStore, base + rank, count - rank - 1);
        this.slotStore[base + count - 1] = -1;
        this.dirtyData.set(base + rank, base + count);
        this.colMask[c] = mask & ~(1L << bit);
        this.dirtyDir.set(c);
        this.residentCount--;
        count--;
        if (count == 0) {
            this.freeBlock(base, this.colCap[c]);
            this.colCap[c] = 0;
        } else if (this.colCap[c] >= 4 && count <= this.colCap[c] / 4) {
            this.resize(c, count, this.colCap[c] / 2);
        }
    }

    // a column left over from before the camera moved, sharing the ring entry
    private void evict(int c) {
        this.residentCount -= Long.bitCount(this.colMask[c]);
        this.freeBlock(this.colBase[c], this.colCap[c]);
        this.colMask[c] = 0;
        this.colCap[c] = 0;
        this.dirtyDir.set(c);
    }

    // moves the column's sections into a block of the new size, false if out of room
    private boolean resize(int c, int count, int cap) {
        int base = this.allocateBlock(cap);
        if (base < 0) {
            return false;
        }
        int old = this.colBase[c];
        if (this.colCap[c] > 0) {
            System.arraycopy(this.slotStore, old, this.slotStore, base, count);
            this.freeBlock(old, this.colCap[c]);
        }
        this.colBase[c] = base;
        this.colCap[c] = cap;
        this.dirtyData.set(base, base + count);
        this.dirtyDir.set(c);
        return true;
    }

    // -1 when MAX_SLOTS is reached
    private int allocateBlock(int cap) {
        IntArrayList free = this.freeBlocks[Integer.numberOfTrailingZeros(cap)];
        if (!free.isEmpty()) {
            return free.popInt();
        }
        if (this.slotTop + cap > this.slots) {
            if (this.slots >= MAX_SLOTS) {
                if (!this.warnedFull) {
                    this.warnedFull = true;
                    this.warning = "Distant light color is full (" + MAX_SLOTS + " sections); more distant light stays white";
                }
                return -1;
            }
            int grown = Math.min(MAX_SLOTS, this.slots * 2);
            this.slotStore = Arrays.copyOf(this.slotStore, grown);
            Arrays.fill(this.slotStore, this.slots, grown, -1);
            this.slots = grown;
        }
        int base = this.slotTop;
        this.slotTop += cap;
        return base;
    }

    private void freeBlock(int base, int cap) {
        if (cap == 0) {
            return;
        }
        Arrays.fill(this.slotStore, base, base + cap, -1);
        this.freeBlocks[Integer.numberOfTrailingZeros(cap)].add(base);
    }


    // what the shader does, for tests / diagnostics

    // store offset of the section's cells as the GPU finds them, -1 if not there
    private int gpuCells(int sx, int sy, int sz) {
        int bit = sy - this.lowY;
        if (bit < 0 || bit >= HEIGHTS) {
            return -1;
        }
        int c = column(sx, sz);
        long mask = this.colMask[c];
        if (this.colTag[c] != tag(sx, sz) || (mask & (1L << bit)) == 0) {
            return -1;
        }
        int store = this.slotStore[this.colBase[c] + Long.bitCount(mask & ((1L << bit) - 1))];
        return store < 0 ? -1 : store * CELLS;
    }

    // 0 if none, same lookup as the shader
    public int lookup(int x, int y, int z) {
        int at = this.gpuCells(x >> 4, y >> 4, z >> 4);
        return at < 0 ? 0 : this.storeData[at + HueField.farIndex(x, y, z)];
    }

    // 0xRRGGBB or -1 for white, same trilinear blend as cl_farHue for fine (voxy level 0-2) quads
    public int smoothHue(int x, int y, int z) {
        double fx = (x + 0.5) / 8 - 0.5, fy = (y + 0.5) / 8 - 0.5, fz = (z + 0.5) / 8 - 0.5;
        int bx = (int) Math.floor(fx), by = (int) Math.floor(fy), bz = (int) Math.floor(fz);
        double tx = fx - bx, ty = fy - by, tz = fz - bz;
        double r = 0, g = 0, b = 0;
        for (int k = 0; k < 8; k++) {
            int ox = k & 1, oy = (k >> 1) & 1, oz = (k >> 2) & 1;
            int cell = this.lookup((bx + ox) * 8, (by + oy) * 8, (bz + oz) * 8);
            if (cell == 0) {
                continue;
            }
            double w = (ox == 1 ? tx : 1 - tx) * (oy == 1 ? ty : 1 - ty) * (oz == 1 ? tz : 1 - tz);
            float[] c = Rgb9e5.unpack(cell);
            r += c[0] * w;
            g += c[1] * w;
            b += c[2] * w;
        }
        double peak = Math.max(r, Math.max(g, b));
        if (peak <= 0) {
            return -1;
        }
        return (int) Math.round(r / peak * 255) << 16 | (int) Math.round(g / peak * 255) << 8 | (int) Math.round(b / peak * 255);
    }

    // 0 if unknown
    public int stored(int x, int y, int z) {
        int slot = this.storeSlot.get(HueField.sectionKey(x >> 4, y >> 4, z >> 4));
        return slot < 0 ? 0 : this.storeData[slot * CELLS + HueField.farIndex(x, y, z)];
    }


    public @Nullable String takeWarning() {
        String w = this.warning;
        this.warning = null;
        return w;
    }

    public int lowY() {
        return this.lowY;
    }

    // data slots the GPU buffer needs room for
    public int dataSlots() {
        return this.slots;
    }

    public static int totalInts(int slots) {
        return DATA_START + slots * CELLS;
    }

    public boolean isSlotUsed(int slot) {
        return slot < this.slots && this.slotStore[slot] >= 0;
    }

    // ring columns holding anything, emptied on the GPU when the next dimension starts
    public BitSet occupiedColumns() {
        BitSet out = new BitSet(RING * RING);
        for (int c = 0; c < RING * RING; c++) {
            if (this.colMask[c] != 0) {
                out.set(c);
            }
        }
        return out;
    }

    public BitSet dirtyDir() {
        return this.dirtyDir;
    }

    public BitSet dirtyData() {
        return this.dirtyData;
    }

    // [from, to) ring columns, DIR_INTS each
    public void writeDir(int from, int to, IntBuffer out) {
        for (int c = from; c < to; c++) {
            long mask = this.colMask[c];
            if (mask == 0) {
                out.put(0).put(0).put(0).put(0);
            } else {
                int tag = this.colTag[c];
                out.put(this.colBase[c] | (tag >>> 9 & 15) << 23 | (tag >>> 25 & 15) << 27).put((int) mask).put((int) (mask >>> 32)).put(0);
            }
        }
    }

    // [from, to), CELLS ints each, free slots 0
    public void writeData(int from, int to, IntBuffer out) {
        for (int slot = from; slot < to; slot++) {
            int store = slot < this.slots ? this.slotStore[slot] : -1;
            if (store < 0) {
                for (int c = 0; c < CELLS; c++) {
                    out.put(0);
                }
            } else {
                out.put(this.storeData, store * CELLS, CELLS);
            }
        }
    }
}
