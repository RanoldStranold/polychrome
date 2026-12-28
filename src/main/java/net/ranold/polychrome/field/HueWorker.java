package net.ranold.polychrome.field;

import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.BeaconBeamBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.color.LightColors;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

// runs a HueField on its own thread. game thread only copies light/palettes and posts tasks,
// results go out as packed Rgb9e5 (null = section has no light now)
public final class HueWorker {

    // passes per loop before publishing + checking for tasks
    private static final int SECTION_BUDGET = 512;

    public interface Output {
        void section(long key, int @Nullable [] packed, boolean dynamic);
    }

    // packFar output, null when the light's gone
    public interface FarOutput {
        void section(long key, int @Nullable [] cells);
    }

    private final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private final HueField field = new HueField();
    private final Output output;
    private final @Nullable FarOutput far;
    private final Thread thread;
    private volatile boolean running = true;
    // game thread: sections whose blocks the field has
    private final LongSet blocksSent = new LongOpenHashSet();

    public HueWorker(Output output, @Nullable FarOutput far) {
        this.output = output;
        this.far = far;
        if (far != null) {
            this.field.trackFar();
        }
        this.field.batchEdits();
        this.field.trackColumns();
        this.thread = new Thread(this::run, "Polychrome hue worker");
        this.thread.setDaemon(true);
        this.thread.setPriority(Thread.NORM_PRIORITY);
        this.thread.start();
    }


    public void chunkLoaded(Level level, LevelChunk chunk) {
        long start = System.nanoTime();
        int cx = chunk.getPos().x;
        int cz = chunk.getPos().z;
        LevelChunkSection[] sections = chunk.getSections();
        int minSectionY = chunk.getMinSection();
        byte[][] light = new byte[sections.length][];
        @SuppressWarnings("unchecked")
        PalettedContainer<BlockState>[] palettes = new PalettedContainer[sections.length];
        Int2IntMap[] rules = new Int2IntMap[sections.length];
        HueField.Blocks[] blocks = new HueField.Blocks[sections.length];
        for (int i = 0; i < sections.length; i++) {
            light[i] = readLight(level, cx, minSectionY + i, cz);
            LevelChunkSection section = sections[i];
            boolean emits = section != null && section.maybeHas(state -> state.getLightEmission() > 0);
            if (emits) {
                palettes[i] = section.getStates().copy();
                rules[i] = ruleSources(section, cx, minSectionY + i, cz, (x, y, z) -> loadedState(level, x, y, z));
            }
            blocks[i] = blocksOf(section, light[i] != null || emits, palettes[i]);
            if (blocks[i] != null) {
                this.blocksSent.add(SectionPos.asLong(cx, minSectionY + i, cz));
            }
        }
        this.post(() -> {
            for (int i = 0; i < light.length; i++) {
                this.field.loadSection(cx, minSectionY + i, cz, light[i], sources(palettes[i], rules[i]), blocks[i]);
            }
        });
        if (LightColors.anyRules()) {
            this.neighborsLoaded(level, cx, cz);
        }
        this.gameThreadNanos += System.nanoTime() - start;
    }

    public void chunkUnloaded(int cx, int cz, int minSectionY, int sectionCount) {
        for (int i = 0; i < sectionCount; i++) {
            this.blocksSent.remove(SectionPos.asLong(cx, minSectionY + i, cz));
        }
        this.post(() -> {
            for (int i = 0; i < sectionCount; i++) {
                this.field.unloadSection(cx, minSectionY + i, cz);
            }
        });
    }

    public void lightChanged(Level level, int sx, int sy, int sz) {
        long start = System.nanoTime();
        byte[] light = readLight(level, sx, sy, sz);
        // light reached a section loaded dark: its blocks now, light can pass through them
        long key = SectionPos.asLong(sx, sy, sz);
        HueField.Blocks blocks = null;
        if (light != null && !this.blocksSent.contains(key)) {
            LevelChunk chunk = level.getChunkSource().getChunk(sx, sz, false);
            int index = chunk == null ? -1 : sy - chunk.getMinSection();
            if (chunk != null && index >= 0 && index < chunk.getSectionsCount()) {
                blocks = blocksOf(chunk.getSection(index), true, null);
                this.blocksSent.add(key);
            }
        }
        HueField.Blocks sent = blocks;
        this.lightBatch.add(() -> {
            if (sent != null) {
                this.field.setBlocks(sx, sy, sz, sent);
            }
            this.field.setLight(sx, sy, sz, light);
        });
        this.gameThreadNanos += System.nanoTime() - start;
    }

    // one task for the frame's light: a light going out spans several sections, and color published between
    // them shows the old engine light of the rest as white
    public void flushLight() {
        if (this.lightBatch.isEmpty()) {
            return;
        }
        Runnable[] batch = this.lightBatch.toArray(new Runnable[0]);
        this.lightBatch.clear();
        this.post(() -> {
            for (Runnable task : batch) {
                task.run();
            }
        });
    }

    // game thread, after flushLight and with no light work left: stronger lights around a removed one can keep every
    // level the same, then no new light comes to end the hold
    public void endHold() {
        this.holdEnded = this.lastEdit;
        this.post(this.field::endHold);
    }

    public boolean mayHold() {
        return this.holdEnded != this.lastEdit;
    }

    // player changed section, nearby work goes first
    public void focus(int sx, int sy, int sz) {
        this.post(() -> this.field.setFocus(sx, sy, sz));
    }

    // the block's light properties or color changed
    public void blockChanged(int x, int y, int z, BlockState state, int source) {
        int flags = blockFlags(state);
        this.post(() -> {
            this.field.setBlock(x, y, z, flags);
            this.field.setSource(x, y, z, source);
        });
        this.lastEdit = this.posted.get();
    }

    public void sourceChanged(int x, int y, int z, int source) {
        this.post(() -> this.field.setSource(x, y, z, source));
    }

    // the light engine sees another light here now, the block did not change
    public void lightEdited(int x, int y, int z, int source) {
        this.sourceChanged(x, y, z, source);
        this.lastEdit = this.posted.get();
    }

    // a chunk came in: rule lights on the facing edge of its loaded neighbors may now see what they needed
    private void neighborsLoaded(Level level, int cx, int cz) {
        int[][] around = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : around) {
            LevelChunk neighbor = level.getChunkSource().getChunk(cx + d[0], cz + d[1], false);
            if (neighbor == null) {
                continue;
            }
            LevelChunkSection[] sections = neighbor.getSections();
            for (int i = 0; i < sections.length; i++) {
                LevelChunkSection section = sections[i];
                if (section == null || !section.maybeHas(LightColors::hasRules)) {
                    continue;
                }
                int by = (neighbor.getMinSection() + i) << 4;
                // the column of blocks next to the new chunk
                int edge = d[0] == 1 ? 0 : d[0] == -1 ? 15 : -1, edgeZ = d[1] == 1 ? 0 : d[1] == -1 ? 15 : -1;
                for (int a = 0; a < 16; a++) {
                    for (int y = 0; y < 16; y++) {
                        int lx = edge >= 0 ? edge : a, lz = edgeZ >= 0 ? edgeZ : a;
                        BlockState state = section.getBlockState(lx, y, lz);
                        if (LightColors.hasRules(state)) {
                            int wx = ((cx + d[0]) << 4) + lx, wy = by + y, wz = ((cz + d[1]) << 4) + lz;
                            this.sourceChanged(wx, wy, wz, LightColors.sourceAt(state,
                                    side -> loadedState(level, wx + side.getStepX(), wy + side.getStepY(), wz + side.getStepZ())));
                        }
                    }
                }
            }
        }
    }

    // null where chunk isn't loaded, so rule never matches on unknown blocks
    public static @Nullable BlockState loadedState(Level level, int x, int y, int z) {
        if (!level.getChunkSource().hasChunk(x >> 4, z >> 4)) {
            return null;
        }
        return level.getBlockState(new net.minecraft.core.BlockPos(x, y, z));
    }

    public interface BlockLookup {
        @Nullable BlockState at(int x, int y, int z);
    }

    // rule colors for the lights in one section that have rules (cell index -> source), null if none.
    // outside: blocks beyond the section, null = unknown. on the thread that owns the section
    public static @Nullable Int2IntMap ruleSources(@Nullable LevelChunkSection section, int sx, int sy, int sz, BlockLookup outside) {
        if (section == null || !LightColors.anyRules() || !section.maybeHas(LightColors::hasRules)) {
            return null;
        }
        Int2IntMap out = new Int2IntOpenHashMap();
        int bx = sx << 4, by = sy << 4, bz = sz << 4;
        for (int i = 0; i < 4096; i++) {
            int x = i & 15, y = i >> 8, z = (i >> 4) & 15;
            BlockState state = section.getBlockState(x, y, z);
            if (!LightColors.hasRules(state)) {
                continue;
            }
            out.put(i, LightColors.sourceAt(state, side -> {
                int nx = x + side.getStepX(), ny = y + side.getStepY(), nz = z + side.getStepZ();
                if (nx >= 0 && ny >= 0 && nz >= 0 && nx < 16 && ny < 16 && nz < 16) {
                    return section.getBlockState(nx, ny, nz);
                }
                return outside.at(bx + nx, by + ny, bz + nz);
            }));
        }
        return out.isEmpty() ? null : out;
    }

    // only call when they actually changed
    public void dynamicLights(DynamicLight[] lights) {
        this.post(() -> this.field.setDynamicLights(lights));
    }

    // debug: runs on the worker between tasks
    public <T> java.util.concurrent.CompletableFuture<T> inspect(java.util.function.Function<HueField, T> query) {
        java.util.concurrent.CompletableFuture<T> out = new java.util.concurrent.CompletableFuture<>();
        this.post(() -> {
            this.field.settle();
            out.complete(query.apply(this.field));
        });
        return out;
    }

    public void shutdown() {
        this.running = false;
        this.thread.interrupt();
    }

    private final java.util.ArrayList<Runnable> lightBatch = new java.util.ArrayList<>();

    private void post(Runnable task) {
        // counted after it is queued: a count read by the worker never includes a task it cannot poll yet
        this.tasks.add(task);
        this.posted.incrementAndGet();
    }

    // tasks posted / tasks done and published (no section work left), for waitCaughtUp
    private final java.util.concurrent.atomic.AtomicLong posted = new java.util.concurrent.atomic.AtomicLong();
    private volatile long caughtUp;
    private final Object caughtUpLock = new Object();
    private long waits, waitNanos, waitMax, waitTimeouts;

    // chunks ChunkGate waits for (worker thread), and those done, added after their color is published
    private final LongOpenHashSet watched = new LongOpenHashSet();
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> settled = new java.util.concurrent.ConcurrentLinkedQueue<>();

    // after the loads of the chunk and its neighbors, so they are in the field when this runs
    public void watch(int cx, int cz) {
        long key = net.minecraft.world.level.ChunkPos.asLong(cx, cz);
        this.post(() -> this.watched.add(key));
    }

    public void unwatch(long key) {
        this.post(() -> this.watched.remove(key));
    }

    public @Nullable Long pollSettled() {
        return this.settled.poll();
    }

    private void settleWatched() {
        if (this.watched.isEmpty()) {
            return;
        }
        for (var it = this.watched.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            if (this.field.columnSettled(net.minecraft.world.level.ChunkPos.getX(key), net.minecraft.world.level.ChunkPos.getZ(key))) {
                it.remove();
                this.settled.add(key);
            }
        }
    }

    // render thread: wait until everything posted so far is solved and published, at most maxNanos
    public void waitCaughtUp(long maxNanos) {
        this.waitFor(this.posted.get(), maxNanos);
    }

    // game thread: newest block change, and the one a wait ran out on
    private long lastEdit, gaveUp;
    // game thread: newest block change the light engine is done with
    private long holdEnded;

    // render thread: wait for the block changes so far. after a wait that ran out, none until that one is done:
    // many lights that never stop moving must not cost every frame
    public boolean editsPending() {
        return this.caughtUp < this.lastEdit && this.caughtUp >= this.gaveUp;
    }

    public void waitForEdits(long maxNanos) {
        this.waitFor(this.lastEdit, maxNanos);
        if (this.caughtUp < this.lastEdit) {
            this.gaveUp = this.lastEdit;
        }
    }

    private void waitFor(long target, long maxNanos) {
        if (this.caughtUp >= target) {
            return;
        }
        long start = System.nanoTime();
        long left = maxNanos;
        synchronized (this.caughtUpLock) {
            while (this.caughtUp < target && left > 0) {
                try {
                    this.caughtUpLock.wait(left / 1_000_000, (int) (left % 1_000_000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                left = maxNanos - (System.nanoTime() - start);
            }
        }
        long took = System.nanoTime() - start;
        this.waits++;
        this.waitNanos += took;
        this.waitMax = Math.max(this.waitMax, took);
        if (this.caughtUp < target) {
            this.waitTimeouts++;
        }
    }

    private void markCaughtUp(long seen) {
        if (this.caughtUp >= seen) {
            return;
        }
        synchronized (this.caughtUpLock) {
            this.caughtUp = seen;
            this.caughtUpLock.notifyAll();
        }
    }

    public String waitStats() {
        return String.format(java.util.Locale.ROOT, "%d waits, %.2f ms in all, longest %.2f ms, %d hit the limit",
                this.waits, this.waitNanos / 1e6, this.waitMax / 1e6, this.waitTimeouts);
    }

    // two cells per byte like DataLayer, null if dark. vanilla's own bytes copied as they are, anything else
    // (JLR stores more precision) goes through DataLayer.get like the rest of the game
    public static byte @Nullable [] readLight(Level level, int sx, int sy, int sz) {
        return unpackLight(level.getLightEngine().getLayerListener(LightLayer.BLOCK).getDataLayerData(SectionPos.of(sx, sy, sz)));
    }

    public static byte @Nullable [] unpackLight(@Nullable DataLayer layer) {
        if (layer == null || layer.isEmpty()) {
            return null;
        }
        if (layer.getClass() == DataLayer.class) {
            byte[] raw = layer.getData();
            for (byte two : raw) {
                if (two != 0) {
                    return raw.clone();
                }
            }
            return null;
        }
        byte[] out = new byte[2048];
        boolean any = false;
        for (int i = 0; i < 4096; i++) {
            int value = Math.clamp(layer.get(i & 15, i >> 8, (i >> 4) & 15), 0, 15);
            out[i >> 1] |= (byte) (value << ((i & 1) << 2));
            any |= value != 0;
        }
        return any ? out : null;
    }

    // null = not needed yet (dark, not air). copy: an already copied palette of the same section
    public static HueField.@Nullable Blocks blocksOf(@Nullable LevelChunkSection section, boolean needed,
            @Nullable PalettedContainer<BlockState> copy) {
        if (section == null || section.hasOnlyAir()) {
            return HueField.CLEAR;
        }
        if (!needed) {
            return null;
        }
        PalettedContainer<BlockState> palette = copy != null ? copy : section.getStates().copy();
        return () -> decode(palette);
    }

    // PalettedContainer.data and its storage / palette are not public. null = fall back to get()
    private static final java.lang.invoke.@Nullable MethodHandle DATA, STORAGE, PALETTE;

    static {
        java.lang.invoke.MethodHandle data = null, storage = null, palette = null;
        try {
            Class<?> dataClass = Class.forName("net.minecraft.world.level.chunk.PalettedContainer$Data");
            var lookup = java.lang.invoke.MethodHandles.privateLookupIn(PalettedContainer.class, java.lang.invoke.MethodHandles.lookup());
            data = lookup.findGetter(PalettedContainer.class, "data", dataClass)
                    .asType(java.lang.invoke.MethodType.methodType(Object.class, PalettedContainer.class));
            var dataLookup = java.lang.invoke.MethodHandles.privateLookupIn(dataClass, java.lang.invoke.MethodHandles.lookup());
            storage = dataLookup.findVirtual(dataClass, "storage", java.lang.invoke.MethodType.methodType(BitStorage.class))
                    .asType(java.lang.invoke.MethodType.methodType(BitStorage.class, Object.class));
            palette = dataLookup.findVirtual(dataClass, "palette", java.lang.invoke.MethodType.methodType(Palette.class))
                    .asType(java.lang.invoke.MethodType.methodType(Palette.class, Object.class));
        } catch (ReflectiveOperationException | RuntimeException e) {
            Polychrome.LOGGER.warn("Reading block palettes the slow way: {}", e.toString());
            data = storage = palette = null;
        }
        DATA = data;
        STORAGE = storage;
        PALETTE = palette;
    }

    // worker thread. null if nothing in it slows light
    private static short @Nullable [] decode(PalettedContainer<BlockState> container) {
        if (DATA != null) {
            try {
                Object data = (Object) DATA.invokeExact(container);
                BitStorage storage = (BitStorage) STORAGE.invokeExact(data);
                @SuppressWarnings("unchecked")
                Palette<BlockState> palette = (Palette<BlockState>) (Palette<?>) PALETTE.invokeExact(data);
                if (storage.getSize() == 4096 && palette.getSize() <= 256) {  // global palette: slow way
                    int[] ids = new int[4096];
                    storage.unpack(ids);
                    int[] flags = new int[palette.getSize()];
                    boolean anyKind = false;
                    for (int p = 0; p < flags.length; p++) {
                        flags[p] = blockFlags(palette.valueFor(p));
                        anyKind |= flags[p] != 0;
                    }
                    if (!anyKind) {
                        return null;
                    }
                    short[] cells = new short[4096];
                    boolean any = false;
                    for (int i = 0; i < 4096; i++) {
                        int f = flags[ids[i]];
                        cells[i] = (short) f;
                        any |= f != 0;
                    }
                    return any ? cells : null;
                }
            } catch (Throwable e) {
                // fall through
            }
        }
        short[] cells = new short[4096];
        boolean any = false;
        BlockState last = null;
        int lastFlags = 0;
        for (int i = 0; i < 4096; i++) {
            BlockState state = container.get(i & 15, i >> 8, (i >> 4) & 15);
            if (state != last) {
                last = state;
                lastFlags = blockFlags(state);
            }
            cells[i] = (short) lastFlags;
            any |= lastFlags != 0;
        }
        return any ? cells : null;
    }

    // by state id, -1 = not worked out yet. any thread, a race only works the same value out twice
    private static volatile int @Nullable [] flagsByState;

    // HueField.info() id for a block: dampening, face quarters like LightEngine.getOcclusionShape, stained glass tint
    public static int blockFlags(BlockState state) {
        int id = Block.getId(state);
        if (id < 0) {
            return 0;
        }
        int[] table = flagsByState;
        if (table == null || id >= table.length) {
            synchronized (HueWorker.class) {
                table = flagsByState;
                if (table == null || id >= table.length) {
                    table = new int[Math.max(id + 1, Block.BLOCK_STATE_REGISTRY.size())];
                    java.util.Arrays.fill(table, -1);
                    flagsByState = table;
                }
            }
        }
        int flags = table[id];
        if (flags < 0) {
            long quarters = 0;
            if (state.canOcclude() && state.useShapeForLightOcclusion()) {
                for (Direction side : Direction.values()) {
                    quarters |= (long) quarters(state.getFaceOcclusionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, side), side) << (side.ordinal() * 4);
                }
            }
            int filter = state.getBlock() instanceof BeaconBeamBlock glass ? HueField.filterIndex(glass.getColor().getTextureDiffuseColor()) : 0;
            flags = HueField.info(state.getLightBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), quarters, filter);
            table[id] = flags;
        }
        return flags;
    }

    // quarters of a face fully covered, by world axes (see HueField.QUARTER_SHIFT): two partial faces that
    // together cover it stop light like vanilla's Shapes.faceShapeOccludes(a, b)
    private static int quarters(VoxelShape face, Direction side) {
        if (face.isEmpty()) {
            return 0;
        }
        if (Shapes.faceShapeOccludes(face, Shapes.empty())) {
            return 15;
        }
        int covered = 0;
        for (int q = 0; q < 4; q++) {
            VoxelShape rest = Shapes.empty();
            for (int o = 0; o < 4; o++) {
                if (o != q) {
                    rest = Shapes.or(rest, quarter(side.getAxis(), o));
                }
            }
            if (Shapes.faceShapeOccludes(face, rest)) {
                covered |= 1 << q;
            }
        }
        return covered;
    }

    // quarter q of a face across axis, full depth: bit 1 = upper half of the first other axis, bit 0 of the second
    private static VoxelShape quarter(Direction.Axis axis, int q) {
        double a = (q >> 1) * 0.5, b = (q & 1) * 0.5;
        return switch (axis) {
            case X -> Shapes.box(0, a, b, 1, a + 0.5, b + 0.5);
            case Y -> Shapes.box(a, 0, b, a + 0.5, 1, b + 0.5);
            case Z -> Shapes.box(a, b, 0, a + 0.5, b + 0.5, 1);
        };
    }

    public static Int2IntMap sources(@Nullable PalettedContainer<BlockState> palette) {
        return sources(palette, null);
    }

    // one color lookup per palette entry instead of per block. false = not readable this way, nothing added
    private static boolean addSources(PalettedContainer<BlockState> container, Int2IntMap sources) {
        if (DATA == null) {
            return false;
        }
        try {
            Object data = (Object) DATA.invokeExact(container);
            BitStorage storage = (BitStorage) STORAGE.invokeExact(data);
            @SuppressWarnings("unchecked")
            Palette<BlockState> palette = (Palette<BlockState>) (Palette<?>) PALETTE.invokeExact(data);
            if (storage.getSize() != 4096 || palette.getSize() > 256) {
                return false;
            }
            int[] byEntry = new int[palette.getSize()];
            boolean any = false;
            for (int p = 0; p < byEntry.length; p++) {
                byEntry[p] = LightColors.sourceOf(palette.valueFor(p));
                any |= byEntry[p] != 0;
            }
            if (any) {
                int[] ids = new int[4096];
                storage.unpack(ids);
                for (int i = 0; i < 4096; i++) {
                    int source = byEntry[ids[i]];
                    if (source != 0) {
                        sources.put(i, source);
                    }
                }
            }
            return true;
        } catch (Throwable e) {
            sources.clear();
            return false;
        }
    }

    // rules: ruleSources() for the same section, wins over the plain color
    public static Int2IntMap sources(@Nullable PalettedContainer<BlockState> palette, @Nullable Int2IntMap rules) {
        Int2IntMap sources = new Int2IntOpenHashMap();
        if (palette == null) {
            return sources;
        }
        if (!addSources(palette, sources)) {
            for (int i = 0; i < 4096; i++) {
                int source = LightColors.sourceOf(palette.get(i & 15, i >> 8, (i >> 4) & 15));
                if (source != 0) {
                    sources.put(i, source);
                }
            }
        }
        if (rules != null) {
            sources.putAll(rules);
        }
        return sources;
    }


    // diagnostics
    private volatile int busyTasks;
    private long busySince;
    private long recomputesAtStart;

    private volatile long passes;
    private volatile long workNanos;
    private volatile long taskNanos, processNanos, packNanos;
    private long gameThreadNanos;

    // tasks queued or sections still recomputing
    public boolean isBusy() {
        return !this.tasks.isEmpty() || this.busyTasks > 0;
    }

    public long passes() {
        return this.passes;
    }

    public long workNanos() {
        return this.workNanos;
    }

    // diagnostics: tasks, passes, packing, game thread ns
    public long[] split() {
        return new long[] {this.taskNanos, this.processNanos, this.packNanos, this.gameThreadNanos};
    }

    // ms, diagnostics
    public String timings() {
        return String.format("tasks %d ms, section passes %d ms, packing %d ms; game thread copying %d ms; %s",
                this.taskNanos / 1_000_000, this.processNanos / 1_000_000, this.packNanos / 1_000_000, this.gameThreadNanos / 1_000_000,
                this.field.queueReasons());
    }

    // diagnostics, see HueField.memoryBreakdown
    // runs on the worker: the field's arrays change form there
    public String memoryBreakdown(int csx, int csy, int csz, int radius) {
        java.util.concurrent.CompletableFuture<String> result = new java.util.concurrent.CompletableFuture<>();
        this.tasks.add(() -> result.complete(this.field.memoryBreakdown(csx, csy, csz, radius)));
        try {
            return result.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "breakdown failed: " + e;
        }
    }

    private static final long TASK_NANOS = 50_000_000L;

    private void run() {
        int[] packed = new int[512];
        int[] farCells = new int[8];
        while (this.running) {
            try {
                long seen = this.posted.get();
                Runnable task = this.tasks.poll();
                if (task == null && !this.field.hasWork()) {
                    this.markCaughtUp(seen);  // idle: everything up to seen is solved (published or held)
                }
                long hold = task == null && !this.field.hasWork() ? this.field.holdNanosLeft() : 0;
                if (hold > 0) {
                    // finished color waits for the engine's light, publish when it comes or the hold ends
                    task = this.tasks.poll(hold, TimeUnit.NANOSECONDS);
                } else if (task == null && !this.field.hasWork()) {
                    if (this.busyTasks > 0) {
                        long ms = (System.nanoTime() - this.busySince) / 1_000_000;
                        if (ms > 100) {
                            Polychrome.LOGGER.info("Hue worker caught up: {} tasks, {} section passes in {} ms, {} sections loaded",
                                    this.busyTasks, this.field.recomputes() - this.recomputesAtStart, ms, this.field.loadedSections());
                        }
                        this.busyTasks = 0;
                    }
                    if (this.field.hasFlat()) {
                        // idle: pack what was being solved into bricks once nothing comes for a moment
                        task = this.tasks.poll(1, TimeUnit.SECONDS);
                        if (task == null) {
                            this.field.compactIdle(true);
                            continue;
                        }
                    } else {
                        task = this.tasks.take();
                    }
                }
                long workStart = System.nanoTime();
                if (this.busyTasks == 0) {
                    this.busySince = workStart;
                    this.recomputesAtStart = this.field.recomputes();
                }
                // the rest waits for the next round: changes that keep coming must not stop publishing
                while (task != null) {
                    task.run();
                    this.busyTasks++;
                    if (System.nanoTime() - workStart > TASK_NANOS) {
                        break;
                    }
                    task = this.tasks.poll();
                }
                boolean drained = task == null;
                long processStart = System.nanoTime();
                this.field.process(SECTION_BUDGET);
                this.passes = this.field.recomputes();
                long packStart = System.nanoTime();
                this.field.drainDirty(key -> {
                    this.output.section(key, this.field.pack(key, packed) ? packed.clone() : null, false);
                    // unloaded chunks keep their distant color, only light going out removes it.
                    // at the loaded edge color is incomplete so keep the last good one
                    if (this.far != null && this.field.isSurrounded(key)) {
                        this.far.section(key, this.field.packFar(key, farCells) ? farCells.clone() : null);
                    }
                });
                // dynamic light never touches distant color
                this.field.drainRepack(key -> this.output.section(key, this.field.pack(key, packed) ? packed.clone() : null, true));
                this.settleWatched();
                // far chunk loads may keep it busy for seconds: what a player change needs is done once nothing
                // near is left
                if (drained && !this.field.hasWorkNear(2)) {
                    this.markCaughtUp(seen);
                }
                if (this.far != null) {
                    this.field.drainFarDirty(key -> {
                        if (this.field.isSurrounded(key) && this.field.packFar(key, farCells)) {
                            this.far.section(key, farCells.clone());
                        }
                    });
                }
                long end = System.nanoTime();
                this.taskNanos += processStart - workStart;
                this.processNanos += packStart - processStart;
                this.packNanos += end - packStart;
                this.workNanos += end - workStart;
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                Polychrome.LOGGER.error("Hue worker task failed", t);
            }
        }
    }
}
