package net.ranold.polychrome.compat;

import dev.ryanhcode.sable.api.sublevel.ClientSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3i;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import dev.ryanhcode.sable.sublevel.render.vanilla.VanillaSingleSubLevelRenderData;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.Vec3;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.gpu.LightVolume;
import org.joml.Vector3dc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

// sable sub-levels: blocks live in plot chunks far from the player (solved like any chunk), drawn with vanilla chunk
// shaders (SableShaders). the nearest ones get pages for their plot's section box each frame. single-block ones are
// drawn with world light and take the world's hue. only loaded with sable
public final class SableCompat {

    private static final Map<UUID, Integer> windows = new HashMap<>();
    // frames in a row with sub-levels around: sable's render classes (and polychrome hooks in them) load on first use
    private static int seenFrames;

    private SableCompat() {
    }

    // render thread, before LightVolume.onFrame
    public static void onFrame(LightVolume volume, Vec3 camera) {
        int count = volume.shipWindows();
        ClientLevel level = Minecraft.getInstance().level;
        ClientSubLevelContainer container = level == null ? null : SubLevelContainer.getContainer(level);
        List<ClientSubLevel> wanted = new ArrayList<>();
        if (container != null) {
            for (ClientSubLevel subLevel : container.getAllSubLevels()) {
                BoundingBox3ic bounds = subLevel.getPlot().getBoundingBox();
                if (!subLevel.isRemoved() && bounds != null && !bounds.equals(BoundingBox3i.EMPTY)) {
                    wanted.add(subLevel);
                }
            }
        }
        seenFrames = wanted.isEmpty() ? 0 : seenFrames + 1;
        if (wanted.size() > count) {
            wanted.sort((a, b) -> Double.compare(distanceSq(a, camera), distanceSq(b, camera)));
            wanted = wanted.subList(0, count);
        }
        // keep a sub-level's window while it stays wanted, so its pages stay put
        Map<UUID, Integer> kept = new HashMap<>();
        boolean[] used = new boolean[count];
        for (ClientSubLevel subLevel : wanted) {
            Integer index = windows.get(subLevel.getUniqueId());
            if (index != null) {
                kept.put(subLevel.getUniqueId(), index);
                used[index] = true;
            }
        }
        int free = 0;
        for (ClientSubLevel subLevel : wanted) {
            if (!kept.containsKey(subLevel.getUniqueId())) {
                while (used[free]) {
                    free++;
                }
                used[free] = true;
                kept.put(subLevel.getUniqueId(), free);
            }
            BoundingBox3ic bounds = subLevel.getPlot().getBoundingBox();
            volume.setShipWindow(kept.get(subLevel.getUniqueId()), bounds.minX() >> 4, bounds.minY() >> 4, bounds.minZ() >> 4,
                    bounds.maxX() >> 4, bounds.maxY() >> 4, bounds.maxZ() >> 4);
        }
        for (int i = 0; i < count; i++) {
            if (!used[i]) {
                volume.setShipWindow(i, Integer.MIN_VALUE, 0, 0, 0, 0, 0);
            }
        }
        windows.clear();
        windows.putAll(kept);
    }

    private static double distanceSq(ClientSubLevel subLevel, Vec3 camera) {
        Vector3dc at = subLevel.renderPose().position();
        return camera.distanceToSqr(at.x(), at.y(), at.z());
    }

    // single-block sub-levels take the world light where they are, read live every frame (no mesh to wait for): new
    // light there must not be drawn before its color. true if light changed in or next to the section of one
    public static boolean singleBlockLightChanged(LongSet changed) {
        ClientLevel level = Minecraft.getInstance().level;
        ClientSubLevelContainer container = level == null ? null : SubLevelContainer.getContainer(level);
        if (container == null) {
            return false;
        }
        for (ClientSubLevel subLevel : container.getAllSubLevels()) {
            if (!(subLevel.getRenderData() instanceof VanillaSingleSubLevelRenderData)) {
                continue;
            }
            Vector3dc at = subLevel.renderPose().position();
            int sx = SectionPos.posToSectionCoord(at.x()), sy = SectionPos.posToSectionCoord(at.y()), sz = SectionPos.posToSectionCoord(at.z());
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (changed.contains(SectionPos.asLong(sx + dx, sy + dy, sz + dz))) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    // hooks had time to load (warning)
    public static boolean subLevelsShown() {
        return seenFrames > 20;
    }

    // render thread: sable's single-block batch draw is running (MixinSableSingleBlocks), MixinShaderInstance sets
    // the uniforms once the program is bound
    private static boolean singleBlocks;

    public static void singleBlocks(boolean drawing) {
        singleBlocks = drawing;
    }

    public static boolean singleBlocks() {
        return singleBlocks;
    }

    // a sub-level's chunks are about to be drawn, program bound
    public static void beginDraw(ClientSubLevel subLevel, int program) {
        Integer window = windows.get(subLevel.getUniqueId());
        Polychrome.volume().beginShip(program, window == null ? -1 : window);
    }

    // plot chunk (mesh sync: vanilla sections outside plots are not stamped here)
    public static boolean inPlot(int chunkX, int chunkZ) {
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) {
            return false;
        }
        ClientSubLevelContainer container = SubLevelContainer.getContainer(level);
        return container != null && container.inBounds(chunkX, chunkZ);
    }

    // tests
    public static int windowOf(UUID subLevel) {
        return windows.getOrDefault(subLevel, -1);
    }
}
