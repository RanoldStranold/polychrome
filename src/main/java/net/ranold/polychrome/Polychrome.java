package net.ranold.polychrome;

import com.mojang.blaze3d.platform.InputConstants;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.world.level.storage.LevelResource;
import net.ranold.polychrome.far.FarColors;
import net.ranold.polychrome.far.FarIngest;
import java.nio.file.Path;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.ranold.polychrome.color.LightColors;
import net.ranold.polychrome.compat.BlockLights;
import net.ranold.polychrome.compat.DynamicLightsCompat;
import net.ranold.polychrome.compat.SodiumDynamicLightsCompat;
import net.ranold.polychrome.compat.VirtualLights;
import net.ranold.polychrome.compat.SyncWarning;
import net.ranold.polychrome.field.DynamicLight;
import net.ranold.polychrome.field.HueWorker;
import net.ranold.polychrome.gpu.ChunkGate;
import net.ranold.polychrome.gpu.LightVolume;
import net.ranold.polychrome.gpu.MeshSync;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

// client entrypoint, glue between the game, the hue worker and the light volume. all render thread
@Mod(value = Polychrome.MOD_ID, dist = Dist.CLIENT)
public final class Polychrome {

    public static final String MOD_ID = "polychrome";
    public static final Logger LOGGER = LoggerFactory.getLogger("Polychrome");

    // sable sub-levels: page windows and their shaders only when sable is there
    public static final boolean SABLE = net.neoforged.fml.ModList.get().isLoaded("sable");
    private static final LightVolume VOLUME = new LightVolume(SABLE ? 16 : 0);
    // distant horizons LODs: colors of every section seen, saved with the world
    private static final boolean DISTANT_HORIZONS = ModList.get().isLoaded("distanthorizons");
    private static final @Nullable FarColors FAR = DISTANT_HORIZONS ? new FarColors() : null;
    // chunks distant horizons builds terrain from that the game never loads
    private static volatile @Nullable FarIngest farIngest;
    private static boolean warnedShips;
    private static volatile @Nullable HueWorker worker;
    private static @Nullable ClientLevel workerLevel;
    // kept so everything can be rescanned after a resource reload
    private static final LongSet loadedChunks = new LongOpenHashSet();
    private static volatile boolean tintEnabled = Settings.loadEnabled();
    // block light changed since last frame
    private static final LongSet lightDirty = new LongOpenHashSet();
    private static long focus = Long.MIN_VALUE;
    public static final boolean DYNAMIC_LIGHTS = ModList.get().isLoaded("lambdynlights");
    // library of Soul Fire'd. the class too: other mods could use that id
    public static final boolean FIRE_TYPES = ModList.get().isLoaded("prometheus")
            && Polychrome.class.getClassLoader().getResource("it/crystalnest/prometheus/api/FireManager.class") != null;
    // 1.0.x and 2.0.x have different ids
    public static final boolean SODIUM_DYNAMIC_LIGHTS = ModList.get().isLoaded("sodiumdynamiclights") || ModList.get().isLoaded("sodium_dynamic_lights");
    // puts every dynamic light into the light engine too
    private static final boolean VIRTUAL_LIGHTS = DYNAMIC_LIGHTS && ModList.get().isLoaded("sabledynlights");
    // these mods light a contraption's lamps as soon as it joins, between two ticks
    private static final boolean CONTRAPTION_LIGHTS = VIRTUAL_LIGHTS || SODIUM_DYNAMIC_LIGHTS && ModList.get().isLoaded("createdynlight");
    private static DynamicLight[] dynamicLights = new DynamicLight[0];
    private static long dynamicNanos;

    // dev only: K flips the setting for quick A/B looks, J is the frame cost benchmark
    private static @Nullable KeyMapping toggle;
    private static @Nullable KeyMapping benchmark;

    public Polychrome(IEventBus modBus) {
        if (PolychromeMixinPlugin.DISABLED) {
            LOGGER.warn("Polychrome is switched off (-Dpolychrome.disabled=true)");
            return;
        }
        SyncWarning.register();
        if (SABLE) {
            net.ranold.polychrome.compat.SableShaders.register();
        }
        if (DISTANT_HORIZONS) {
            net.ranold.polychrome.compat.DhCompat.register();
        }
        // colors load off thread and install on main. in a world the reload screen waits until every chunk is recolored
        modBus.addListener(RegisterClientReloadListenersEvent.class, event -> event.registerReloadListener(
                (PreparableReloadListener) (barrier, manager, prepareProfiler, applyProfiler, prepare, apply) ->
                        CompletableFuture.supplyAsync(() -> LightColors.read(manager), prepare)
                                .thenCompose(barrier::wait)
                                .thenComposeAsync(Polychrome::colorsReloaded, apply)));
        if (!FMLEnvironment.production) {
            modBus.addListener(RegisterKeyMappingsEvent.class, event -> {
                toggle = new KeyMapping("key.polychrome.toggle", InputConstants.Type.KEYSYM, InputConstants.KEY_K, "key.categories.misc");
                benchmark = new KeyMapping("key.polychrome.benchmark", InputConstants.Type.KEYSYM, InputConstants.KEY_J, "key.categories.misc");
                event.register(toggle);
                event.register(benchmark);
            });
        }
        NeoForge.EVENT_BUS.addListener(ClientTickEvent.Post.class, event -> tick(Minecraft.getInstance()));
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Load.class, event -> {
            if (event.getLevel() instanceof ClientLevel level && event.getChunk() instanceof LevelChunk chunk) {
                chunkLoaded(level, chunk);
            }
        });
        NeoForge.EVENT_BUS.addListener(ChunkEvent.Unload.class, event -> {
            if (event.getLevel() instanceof ClientLevel level && event.getChunk() instanceof LevelChunk chunk) {
                chunkUnloaded(level, chunk);
            }
        });
        if (CONTRAPTION_LIGHTS) {
            // after the light mod's own listener
            NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, EntityJoinLevelEvent.class, event -> {
                if (event.getLevel() instanceof ClientLevel level && BlockLights.isContraption(event.getEntity())) {
                    contraptionJoined(level);
                }
            });
        }
        // run now if already on render thread, queued tasks dont always run before the next world
        NeoForge.EVENT_BUS.addListener(ClientPlayerNetworkEvent.LoggingOut.class, event -> {
            Minecraft client = Minecraft.getInstance();
            if (client.isSameThread()) {
                stop();
            } else {
                client.execute(Polychrome::stop);
            }
        });
        NeoForge.EVENT_BUS.addListener(GameShuttingDownEvent.class, event -> stop());
    }

    private static void tick(Minecraft client) {
        // left the world. disconnect event isnt always in time
        if (client.level == null && worker != null) {
            stop();
        }
        // dimension change: new colors from the first tick, not the first chunk (api reads them in between)
        if (client.level != null && worker != null && workerLevel != client.level) {
            workerFor(client.level);
        }
        if ((DYNAMIC_LIGHTS || SODIUM_DYNAMIC_LIGHTS) && worker != null && client.level != null) {
            updateDynamicLights(client.level);
        }
        while (toggle != null && toggle.consumeClick()) {
            Settings.setEnabled(!tintEnabled);
            if (client.player != null) {
                client.player.displayClientMessage(Component.literal("Colored lighting: " + (tintEnabled ? "on" : "off")), true);
            }
        }
        while (benchmark != null && benchmark.consumeClick()) {
            if (Screen.hasAltDown() && !FrameBenchmark.running() && client.level != null) {
                FrameBenchmark.start();
            }
        }
    }

    private static void updateDynamicLights(ClientLevel level) {
        long start = System.nanoTime();
        DynamicLight[] lights = gatherDynamicLights();
        if (!Arrays.equals(lights, dynamicLights)) {
            dynamicLights = lights;
            worker.dynamicLights(lights);
        }
        if (VIRTUAL_LIGHTS) {
            VirtualLights.update(level, worker, lights);
        }
        dynamicNanos += System.nanoTime() - start;
    }

    private static void contraptionJoined(ClientLevel level) {
        if (worker == null || workerLevel != level) {
            return;
        }
        if (SODIUM_DYNAMIC_LIGHTS) {
            updateDynamicLights(level);
        } else {
            // LambDynamicLights itself shows a change of its list only from the end of the level tick on
            VirtualLights.update(level, worker, gatherDynamicLights());
        }
    }

    private static DynamicLight[] gatherDynamicLights() {
        if (!SODIUM_DYNAMIC_LIGHTS) {
            return DynamicLightsCompat.gather();
        }
        DynamicLight[] sodium = SodiumDynamicLightsCompat.gather();
        DynamicLight[] lamb = DYNAMIC_LIGHTS ? DynamicLightsCompat.gather() : sodium;
        if (!DYNAMIC_LIGHTS || lamb.length == 0) {
            return sodium;
        }
        // 1.0.x keeps working beside LambDynamicLights
        DynamicLight[] both = Arrays.copyOf(lamb, lamb.length + sodium.length);
        System.arraycopy(sodium, 0, both, lamb.length, sodium.length);
        return both;
    }

    // not saved, see Settings.setEnabled for that
    private static boolean levelRendering;

    // render thread: GameRenderer.renderLevel is running (MixinGameRendererLevel)
    public static void levelRendering(boolean rendering) {
        levelRendering = rendering;
    }

    public static boolean levelRendering() {
        return levelRendering;
    }

    public static void setTintEnabled(boolean enabled) {
        tintEnabled = enabled;
    }

    public static boolean tintEnabled() {
        return tintEnabled;
    }

    public static LightVolume volume() {
        return VOLUME;
    }

    // diagnostics
    public static boolean colorPending() {
        return !lightDirty.isEmpty() || (worker != null && worker.isBusy()) || VOLUME.pendingUploads() > 0 || (FAR != null && FAR.pending());
    }

    public static @Nullable FarColors far() {
        return FAR;
    }

    public static @Nullable FarIngest farIngest() {
        return farIngest;
    }

    public static @Nullable HueWorker worker() {
        return worker;
    }

    public static long workerPasses() {
        return worker == null ? 0 : worker.passes();
    }

    public static String workerTimings() {
        return worker == null ? "no worker" : worker.timings();
    }

    public static DynamicLight[] dynamicLights() {
        return dynamicLights;
    }

    public static double dynamicMillis() {
        return dynamicNanos / 1_000_000.0;
    }

    public static long workerMillis() {
        return worker == null ? 0 : worker.workNanos() / 1_000_000;
    }


    private static void chunkLoaded(ClientLevel level, LevelChunk chunk) {
        HueWorker hue = workerFor(level);
        loadedChunks.add(chunk.getPos().toLong());
        hue.chunkLoaded(level, chunk);
        if (VIRTUAL_LIGHTS) {
            VirtualLights.chunkLoaded(level, hue, chunk.getPos().x, chunk.getPos().z);
        }
    }

    // from the light engine callback, copied once per frame
    public static void lightChanged(long sectionKey) {
        if (worker != null) {
            lightDirty.add(sectionKey);
        }
    }

    private static void chunkUnloaded(ClientLevel level, LevelChunk chunk) {
        if (worker == null || level != workerLevel) {
            return;
        }
        loadedChunks.remove(chunk.getPos().toLong());
        ChunkGate.unloaded(chunk.getPos().toLong());
        worker.chunkUnloaded(chunk.getPos().x, chunk.getPos().z, chunk.getMinSection(), chunk.getSectionsCount());
    }

    // self: the block's own light or color changed. with rules, lights next to it may need a new color too
    public static void blockChanged(BlockPos pos, BlockState state, boolean self) {
        HueWorker hue = worker;
        ClientLevel level = Minecraft.getInstance().level;
        if (hue == null || level == null) {
            return;
        }
        if (self) {
            hue.blockChanged(pos.getX(), pos.getY(), pos.getZ(), state, sourceAt(level, pos, state));
        }
        if (LightColors.anyRules()) {
            for (Direction side : Direction.values()) {
                BlockPos next = pos.relative(side);
                BlockState neighbor = level.getBlockState(next);
                if (LightColors.hasRules(neighbor)) {
                    hue.sourceChanged(next.getX(), next.getY(), next.getZ(), sourceAt(level, next, neighbor));
                }
            }
        }
    }

    // what the light engine sees shining there: the block, or a brighter light a mod put on top of it
    public static int sourceAt(ClientLevel level, BlockPos pos, BlockState state) {
        int block = LightColors.sourceAt(state, side -> HueWorker.loadedState(level, pos.getX() + side.getStepX(),
                pos.getY() + side.getStepY(), pos.getZ() + side.getStepZ()));
        return VIRTUAL_LIGHTS ? VirtualLights.over(pos, state, block) : block;
    }

    private static HueWorker workerFor(ClientLevel level) {
        if (worker == null || workerLevel != level) {
            stop();
            // each dimension can have its own colors, so the table is redone on a dimension change
            if (!LightColors.isResolvedFor(dimension(level))) {
                long start = System.nanoTime();
                LightColors.resolve(dimension(level));
                LOGGER.info("Light colors for {} in {} ms", dimension(level), (System.nanoTime() - start) / 1_000_000);
            }
            worker = new HueWorker(VOLUME::publish, FAR == null ? null : FAR::publish);
            workerLevel = level;
            SyncWarning.worldJoined();
            if (FAR != null) {
                FAR.open(farFile(level), level.getMinSection());
                farIngest = new FarIngest(FAR);
            }
            LOGGER.info("[lifecycle] new hue worker for level {}", System.identityHashCode(level));
        }
        return worker;
    }

    private static void stop() {
        LOGGER.info("[lifecycle] stop (worker {}, level {}, client level {})", worker != null,
                workerLevel == null ? 0 : System.identityHashCode(workerLevel),
                Minecraft.getInstance().level == null ? 0 : System.identityHashCode(Minecraft.getInstance().level));
        if (worker != null) {
            worker.shutdown();
        }
        worker = null;
        workerLevel = null;
        loadedChunks.clear();
        ChunkGate.reset();
        lightDirty.clear();
        focus = Long.MIN_VALUE;
        dynamicLights = new DynamicLight[0];
        if (VIRTUAL_LIGHTS) {
            VirtualLights.reset();
        }
        VOLUME.reset();
        FarIngest ingest = farIngest;
        farIngest = null;
        if (ingest != null) {
            ingest.shutdown();
        }
        if (FAR != null) {
            FAR.close();
        }
    }

    // singleplayer: inside the world folder, multiplayer: per server address, null if neither
    private static @Nullable Path farFile(ClientLevel level) {
        Minecraft minecraft = Minecraft.getInstance();
        String name = "far_" + level.dimension().location().toString().replaceAll("[^a-z0-9_.-]", "_") + ".bin";
        IntegratedServer singleplayer = minecraft.getSingleplayerServer();
        if (singleplayer != null) {
            return singleplayer.getWorldPath(LevelResource.ROOT).normalize().resolve(MOD_ID).resolve(name);
        }
        ServerData server = minecraft.getCurrentServer();
        if (server != null && server.ip != null) {
            return minecraft.gameDirectory.toPath().resolve(MOD_ID).resolve("servers")
                    .resolve(server.ip.toLowerCase().replaceAll("[^a-z0-9_.-]", "_")).resolve(name);
        }
        return null;
    }

    private static String dimension(ClientLevel level) {
        return level.dimension().location().toString();
    }

    // so a reload can never hang
    private static final long RECOLOR_TIMEOUT_NANOS = 60_000_000_000L;
    private static final ScheduledExecutorService RECOLOR_WATCH = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "Polychrome reload watch");
        thread.setDaemon(true);
        return thread;
    });
    // diagnostics, -1 if nothing needed recoloring
    private static volatile long lastRecolorMillis = -1;

    public static long lastRecolorMillis() {
        return lastRecolorMillis;
    }

    // main thread. outside a world just store them. in a world, if any color changed, recolor every
    // loaded chunk and complete when done (1 min cap), otherwise complete now
    private static CompletableFuture<Void> colorsReloaded(LightColors.Loaded loaded) {
        int[] before = LightColors.table();
        java.util.List<LightColors.NeighborRule> rulesBefore = LightColors.rules();
        LightColors.install(loaded);
        lastRecolorMillis = -1;
        if (Minecraft.getInstance().level == null || worker == null) {
            return CompletableFuture.completedFuture(null);
        }
        LightColors.resolve(dimension(Minecraft.getInstance().level));
        if (before != null && Arrays.equals(before, LightColors.table()) && rulesBefore.equals(LightColors.rules())) {
            LOGGER.info("Light colors unchanged; nothing to recolor");
            return CompletableFuture.completedFuture(null);
        }
        long start = System.nanoTime();
        rebuild();
        long rebuilt = System.nanoTime() - start;
        long[] firstIdle = {-1};
        CompletableFuture<Void> done = new CompletableFuture<>();
        int[] idlePolls = {0};
        ScheduledFuture<?>[] watch = new ScheduledFuture<?>[1];
        watch[0] = RECOLOR_WATCH.scheduleAtFixedRate(() -> {
            HueWorker current = worker;
            long elapsed = System.nanoTime() - start;
            // two quiet checks 20ms apart = worker really done
            idlePolls[0] = current == null || !current.isBusy() ? idlePolls[0] + 1 : 0;
            if (idlePolls[0] == 1 && firstIdle[0] < 0) {
                firstIdle[0] = elapsed;
            } else if (idlePolls[0] == 0) {
                firstIdle[0] = -1;
            }
            if (idlePolls[0] >= 2 || elapsed > RECOLOR_TIMEOUT_NANOS) {
                lastRecolorMillis = elapsed / 1_000_000;
                if (elapsed > RECOLOR_TIMEOUT_NANOS) {
                    LOGGER.warn("Recoloring after the resource reload took over a minute; continuing without waiting");
                } else {
                    LOGGER.info("Recolored every loaded chunk for the new light colors in {} ms", lastRecolorMillis);
                }
                if (current != null) {
                    long[] split = current.split();
                    LOGGER.info("[polychrome-perf] recolor breakdown: rebuild on game thread {} ms (copying {} ms), worker tasks {} ms, section passes {} ms, packing {} ms, worker idle first seen at {} ms, done at {} ms",
                            rebuilt / 1_000_000, split[3] / 1_000_000, split[0] / 1_000_000, split[1] / 1_000_000, split[2] / 1_000_000, firstIdle[0] / 1_000_000, elapsed / 1_000_000);
                }
                timeUpload = true;
                VOLUME.uploadEverythingNextFrame();
                done.complete(null);
                watch[0].cancel(false);
            }
        }, 20, 20, TimeUnit.MILLISECONDS);
        return done;
    }

    // colors changed, resolve again and rebuild from every loaded chunk
    private static void rebuild() {
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (level == null || worker == null) {
            return;
        }
        long[] chunks = loadedChunks.toLongArray();
        stop();
        LightColors.resolve(dimension(level));
        HueWorker hue = workerFor(level);
        for (long packed : chunks) {
            LevelChunk chunk = level.getChunkSource().getChunk(ChunkPos.getX(packed), ChunkPos.getZ(packed), false);
            if (chunk != null) {
                loadedChunks.add(packed);
                hue.chunkLoaded(level, chunk);
            }
        }
    }


    // ns between frames, null when not recording
    private static long @Nullable [] frameTimes;
    private static int frameCount;
    private static long lastFrame;

    public static void recordFrames(int max) {
        frameTimes = new long[max];
        frameCount = 0;
        lastFrame = 0;
    }

    public static long[] recordedFrames() {
        long[] times = frameTimes == null ? new long[0] : Arrays.copyOf(frameTimes, frameCount);
        frameTimes = null;
        return times;
    }

    private static final long WAIT_LIMIT = 8_000_000L;
    private static final long EDIT_WAIT_LIMIT = 32_000_000L;
    // measuring: -Dpolychrome.noColorWait=true turns the wait off
    private static final boolean COLOR_WAIT = !Boolean.getBoolean("polychrome.noColorWait");

    public static String flushWaits() {
        return worker == null ? "no worker" : worker.waitStats();
    }

    // longest the join screen waits for color
    private static final long JOIN_HOLD_LIMIT = 1_000_000_000L;

    // chunks around the player that need color first, the rest shows up colored later (ChunkGate)
    private static final int JOIN_HOLD_RADIUS = 3;

    // the world is ready to show, for this long already: true = keep the join screen, light has no color yet
    public static boolean holdJoinScreen(long waited) {
        Minecraft client = Minecraft.getInstance();
        if (!tintEnabled || client.level == null || client.player == null) {
            return false;
        }
        int cx = client.player.chunkPosition().x, cz = client.player.chunkPosition().z;
        boolean colored = true;
        for (int dx = -JOIN_HOLD_RADIUS; dx <= JOIN_HOLD_RADIUS && waited < JOIN_HOLD_LIMIT; dx++) {
            for (int dz = -JOIN_HOLD_RADIUS; dz <= JOIN_HOLD_RADIUS; dz++) {
                if (surrounded(cx + dx, cz + dz)) {
                    colored &= ChunkGate.mayBuild(cx + dx, cz + dz);
                }
            }
        }
        // spectators: vanilla is ready before the first chunks are here
        boolean hold = waited < JOIN_HOLD_LIMIT && (!colored || !surrounded(cx, cz));
        if (!hold) {
            LOGGER.info("Join screen waited {} ms for light color", waited / 1_000_000);
        }
        return hold;
    }

    // this chunk and the 8 around it are loaded, with their light
    private static boolean surrounded(int cx, int cz) {
        var light = Minecraft.getInstance().level.getLightEngine();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (!loadedChunks.contains(net.minecraft.world.level.ChunkPos.asLong(cx + dx, cz + dz))
                        || !light.lightOnInSection(SectionPos.of(cx + dx, 0, cz + dz))) {
                    return false;
                }
            }
        }
        return true;
    }

    // diagnostics: time the full upload after a recolor
    private static volatile boolean timeUpload;

    public static void onFrame(Vec3 camera) {
        FrameBenchmark.onFrame();
        if (frameTimes != null) {
            long now = System.nanoTime();
            if (lastFrame != 0 && frameCount < frameTimes.length) {
                frameTimes[frameCount++] = now - lastFrame;
            }
            lastFrame = now;
        }
        if (worker != null) {
            long section = SectionPos.asLong(SectionPos.posToSectionCoord(camera.x), SectionPos.posToSectionCoord(camera.y),
                    SectionPos.posToSectionCoord(camera.z));
            if (section != focus) {
                focus = section;
                worker.focus(SectionPos.x(section), SectionPos.y(section), SectionPos.z(section));
            }
        }
        boolean singleBlockWait = false;
        if (worker != null && workerLevel != null && !lightDirty.isEmpty()) {
            singleBlockWait = SABLE && COLOR_WAIT && net.ranold.polychrome.compat.SableCompat.singleBlockLightChanged(lightDirty);
            var it = lightDirty.iterator();
            while (it.hasNext()) {
                long key = it.nextLong();
                worker.lightChanged(workerLevel, SectionPos.x(key), SectionPos.y(key), SectionPos.z(key));
            }
            lightDirty.clear();
            worker.flushLight();
        }
        if (worker != null && workerLevel != null && worker.mayHold() && !workerLevel.getLightEngine().hasLightWork()) {
            worker.endHold();
        }
        if (worker != null && (MeshSync.takeImportantLanded() && COLOR_WAIT || singleBlockWait)) {
            // a player change was built before drawing: its light must have color this frame
            worker.waitCaughtUp(WAIT_LIMIT);
        }
        // many lights at once take longer to color than their meshes to build
        var landed = MeshSync.landed();
        if (worker != null && COLOR_WAIT && worker.editsPending() && MeshSync.active()) {
            for (int i = 0; i < landed.size(); i++) {
                long key = landed.getLong(i);
                if (VOLUME.showsUncolored(key, HueWorker.readLight(workerLevel, SectionPos.x(key), SectionPos.y(key), SectionPos.z(key)))) {
                    worker.waitForEdits(EDIT_WAIT_LIMIT);
                    break;
                }
            }
        }
        landed.clear();
        boolean enabled = tintEnabled && Minecraft.getInstance().level != null && worker != null;
        int benchmarkMode = FrameBenchmark.running() ? FrameBenchmark.mode() : 0;
        boolean timing = timeUpload;
        long uploadStart = System.nanoTime();
        if (worker != null) {
            ChunkGate.onFrame(worker);
        }
        if (SABLE) {
            if (!warnedShips && !MeshSync.shipReady() && MeshSync.active() && net.ranold.polychrome.compat.SableCompat.subLevelsShown()) {
                warnedShips = true;
                LOGGER.warn("Polychrome could not follow Sable's sub-level meshes; sub-levels stay uncolored ({})", MeshSync.state());
            }
            net.ranold.polychrome.compat.SableCompat.onFrame(VOLUME, camera);
        }
        VOLUME.onFrame(camera, enabled && benchmarkMode != 1 && benchmarkMode != 2);
        if (FAR != null) {
            FAR.onFrame(camera, enabled && benchmarkMode != 1 && benchmarkMode != 3);
        }
        if (timing) {
            timeUpload = false;
            LOGGER.info("[polychrome-perf] recolor upload frame: {} ms", (System.nanoTime() - uploadStart) / 1_000_000.0);
        }
    }
}
