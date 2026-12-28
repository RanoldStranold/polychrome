package net.ranold.polychrome.gpu;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.field.HueField;

import java.util.concurrent.ConcurrentLinkedQueue;

// light is baked into section meshes, which swap in a few frames late: new color waits for the mesh started after the last
// rebuild request. stamps: sodium frames or vanilla nanos. render thread, other threads go through a queue
public final class MeshSync {

    private static final long NONE = Long.MIN_VALUE;
    // sections the renderer was asked to rebuild and has not built since: stamp of the request
    private static final Long2LongOpenHashMap requested = new Long2LongOpenHashMap();
    // vanilla swaps meshes with no geometry on its builder threads: {land?, x, y, z, stamp}
    private static final ConcurrentLinkedQueue<long[]> offThread = new ConcurrentLinkedQueue<>();
    private static volatile @org.jetbrains.annotations.Nullable Thread renderThread;
    // requests older than this are dropped once the map is large (sections removed before building)
    private static long staleSpan = 1000;
    // set by PolychromeMixinPlugin when both hooks made it into sodium
    private static boolean requestHooked;
    private static boolean landHooked;
    private static boolean failed;
    private static long lastStamp;
    // diagnostics: hook calls and their time
    private static long requestCalls, landCalls, hookNanos, frames;
    private static long lastClean = NONE;
    // player changes the renderer builds before drawing (sodium ZERO_FRAMES, vanilla blocking Chunk Builder): their
    // mesh can be drawn before the worker has the new light, so onFrame waits for it when one lands
    private static final it.unimi.dsi.fastutil.longs.LongOpenHashSet important = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private static boolean importantLanded;
    // rebuilt sections swapped in since the last frame
    private static final it.unimi.dsi.fastutil.longs.LongArrayList landed = new it.unimi.dsi.fastutil.longs.LongArrayList();

    static {
        requested.defaultReturnValue(NONE);
    }

    private MeshSync() {
    }

    public static void hooked(boolean request, boolean land) {
        requestHooked |= request;
        landHooked |= land;
    }

    // stamps are sodium frames (default) or nanos
    public static void staleSpan(long span) {
        staleSpan = span;
    }

    // sodium had every method the hooks need (PolychromeMixinPlugin, before any class loads). keep this class free of
    // minecraft client types: the plugin loads it while classes are still being transformed
    private static boolean supported = true;

    public static void supported(boolean value) {
        supported = value;
    }

    public static boolean supported() {
        return supported;
    }

    // for the warning's log line
    public static String state() {
        return "supported " + supported + ", rebuild hook " + requestHooked + ", mesh hook " + landHooked + ", failed " + failed + ", ship hooks " + Integer.toBinaryString(shipHooks);
    }

    public static boolean active() {
        return requestHooked && landHooked && !failed && !testOff;
    }

    // sable sub-level sections (vanilla RenderSection) share sodium's frame stamps: a request gets the frame of the
    // last sodium rebuild request (sable's comes right after it), a compile task the one after. sable compiles at the
    // end of setupTerrain, after that frame's requests
    private static volatile long noted;
    // ship hooks found (PolychromeMixinPlugin): 3 in RenderSection, 3 in sable's chunk draw, 1 in sodium, 2 in sable's
    // single-block draw, 2 in ShaderInstance
    public static final int SHIP_HOOKS = 0b11111111111;
    private static int shipHooks;

    public static void noteFrame(long frame) {
        noted = frame;
    }

    public static long shipStamp() {
        return noted;
    }

    public static void shipHooked(int mask) {
        shipHooks |= mask;
    }

    // sub-levels get color only with every hook in place (else uncolored, never a flash)
    public static boolean shipReady() {
        return active() && shipHooks == SHIP_HOOKS;
    }

    // tests: compare with the unsynced behavior
    private static boolean testOff;

    public static void setTestOff(boolean off) {
        testOff = off;
    }

    // a sodium update changed something the hooks call: back to unsynced color
    public static void fail(Throwable e) {
        if (!failed) {
            failed = true;
            requested.clear();
            Polychrome.LOGGER.warn("Polychrome could not follow the renderer's mesh updates; light color may flash for a frame", e);
        }
    }

    public static void rebuildRequested(int x, int y, int z, long stamp) {
        rebuildRequested(x, y, z, stamp, false);
    }

    // important = a player change (sodium) / player changed (vanilla)
    public static void rebuildRequested(int x, int y, int z, long stamp, boolean important) {
        if (important) {
            if (Thread.currentThread() != renderThread) {
                offThread.add(new long[]{2, x, y, z, stamp});
                return;
            }
            MeshSync.important.add(HueField.sectionKey(x, y, z));
        }
        if (Thread.currentThread() != renderThread) {
            offThread.add(new long[]{0, x, y, z, stamp});
            return;
        }
        // timing every call costs as much as the call: time 1 in 64
        if ((requestCalls++ & 63) != 0) {
            request(HueField.sectionKey(x, y, z), stamp);
            return;
        }
        long start = System.nanoTime();
        request(HueField.sectionKey(x, y, z), stamp);
        hookNanos += (System.nanoTime() - start) * 64;
    }

    private static void request(long key, long stamp) {
        LightVolume.trace("request", key, stamp, 0);
        lastStamp = stamp;
        requested.put(key, stamp);
    }

    // disposed or never built sections never land. at most once per 1/20 of the stale span, the scan is slow
    private static void dropStale() {
        if (requested.size() <= 16384 || (lastClean != NONE && lastStamp - lastClean < staleSpan / 20)) {
            return;
        }
        long cut = lastStamp - staleSpan;
        requested.long2LongEntrySet().removeIf(entry -> entry.getLongValue() < cut);
        lastClean = lastStamp;
    }

    // a mesh started at stamp submitted is now drawn. Long.MAX_VALUE = the section draws nothing now
    public static void meshLanded(int x, int y, int z, long submitted) {
        if (Thread.currentThread() != renderThread) {
            offThread.add(new long[]{1, x, y, z, submitted});
            return;
        }
        if ((landCalls++ & 63) != 0) {
            land(HueField.sectionKey(x, y, z), submitted);
            return;
        }
        long start = System.nanoTime();
        land(HueField.sectionKey(x, y, z), submitted);
        hookNanos += (System.nanoTime() - start) * 64;
    }

    // tests: count meshes landing on these sections
    private static it.unimi.dsi.fastutil.longs.@org.jetbrains.annotations.Nullable LongSet watched;
    private static int watchedLands;

    // starts counting (null stops), returns the count so far
    public static int watch(it.unimi.dsi.fastutil.longs.@org.jetbrains.annotations.Nullable LongSet keys) {
        int count = watchedLands;
        watched = keys;
        watchedLands = 0;
        return count;
    }

    private static void land(long key, long submitted) {
        if (watched != null && watched.contains(key)) {
            watchedLands++;
        }
        long request = requested.get(key);
        if (request != NONE && submitted > request) {
            requested.remove(key);
            landed.add(key);
            if (important.remove(key)) {
                importantLanded = true;
            }
        }
        Polychrome.volume().meshLanded(key, submitted);
    }

    // render thread, start of each frame: calls that came from other threads
    static void drain(Thread thread) {
        renderThread = thread;
        frames++;
        long start = System.nanoTime();
        dropStale();
        if (offThread.isEmpty()) {
            hookNanos += System.nanoTime() - start;
            return;
        }
        long[] call;
        while ((call = offThread.poll()) != null) {
            long key = HueField.sectionKey((int) call[1], (int) call[2], (int) call[3]);
            if (call[0] == 2) {
                important.add(key);
                request(key, call[4]);
                requestCalls++;
            } else if (call[0] == 0) {
                request(key, call[4]);
                requestCalls++;
            } else {
                land(key, call[4]);
                landCalls++;
            }
        }
        hookNanos += System.nanoTime() - start;
    }

    // stamp of the rebuild a new color for this section must wait for, NONE if nothing is pending
    static long waitingFor(long key) {
        return active() ? requested.get(key) : NONE;
    }

    static boolean none(long stamp) {
        return stamp == NONE;
    }

    public static void reset() {
        requested.clear();
        offThread.clear();
        important.clear();
        importantLanded = false;
        landed.clear();
        lastClean = NONE;
    }

    // render thread: a player-changed mesh swapped in since the last call
    public static boolean takeImportantLanded() {
        boolean landed = importantLanded;
        importantLanded = false;
        if (important.size() > 4096) {
            important.clear();  // never landed (removed sections); only costs a missed wait
        }
        return landed && active();
    }

    // render thread, clear after use
    public static it.unimi.dsi.fastutil.longs.LongArrayList landed() {
        return landed;
    }

    public static String cost() {
        return String.format(java.util.Locale.ROOT, "%d rebuild requests, %d meshes, %.1f ms in the hooks over %d frames (%.4f ms a frame)",
                requestCalls, landCalls, hookNanos / 1e6, frames, frames == 0 ? 0 : hookNanos / 1e6 / frames);
    }

    // diagnostics. wrapoperation applies after postApply, so the plugin cannot check this hook: count it instead
    private static volatile long emptyMarks;

    public static void markedEmpty() {
        emptyMarks++;
    }

    public static long emptyMarks() {
        return emptyMarks;
    }

    public static int pendingRequests() {
        return requested.size();
    }

    public static long lastStamp() {
        return lastStamp;
    }
}
