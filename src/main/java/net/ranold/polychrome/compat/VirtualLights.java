package net.ranold.polychrome.compat;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.color.LightColors;
import net.ranold.polychrome.field.DynamicLight;
import net.ranold.polychrome.field.HueField;
import net.ranold.polychrome.field.HueWorker;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.Map;

// Sable Dynamic Lights makes the light engine see every dynamic light as a light block that isn't there. the solver gets
// a colored source at the same spots, else that light has no color. game thread
public final class VirtualLights {

    // blocks the mod lights right now, position -> brightness: from the dynamic lights / between world and ships
    private static @Nullable Field worldField, shipField;
    private static boolean failed;
    // the same spots with their colors, position -> HueField.source
    private static Long2IntOpenHashMap spots = new Long2IntOpenHashMap();

    private VirtualLights() {
    }

    public static void update(ClientLevel level, HueWorker worker, DynamicLight[] lights) {
        if (failed) {
            return;
        }
        Map<BlockPos, Integer> world;
        Map<Object, Map<BlockPos, Integer>> ships;
        try {
            if (worldField == null) {
                Class<?> manager = Class.forName("fr0nick.sabledynlights.virtual.VirtualLightManager");
                shipField = field(manager, "externalPositions");
                worldField = field(manager, "worldPositions");
            }
            world = map(worldField);
            ships = map(shipField);
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed = true;
            Polychrome.LOGGER.warn("Could not read Sable Dynamic Lights' light spots; part of moving light stays white", e);
            return;
        }
        if (world.isEmpty() && ships.isEmpty() && spots.isEmpty()) {
            return;
        }
        Long2IntOpenHashMap before = spots;
        spots = new Long2IntOpenHashMap();
        if (!world.isEmpty() || !ships.isEmpty()) {
            Long2IntOpenHashMap colors = colors(level, lights);
            add(level, world, colors, before);
            for (Map<BlockPos, Integer> more : ships.values()) {
                add(level, more, colors, before);
            }
        }
        for (Long2IntMap.Entry e : before.long2IntEntrySet()) {
            if (!spots.containsKey(e.getLongKey())) {
                send(level, worker, BlockPos.of(e.getLongKey()));
            }
        }
        for (Long2IntMap.Entry e : spots.long2IntEntrySet()) {
            if (before.get(e.getLongKey()) != e.getIntValue()) {
                send(level, worker, BlockPos.of(e.getLongKey()));
            }
        }
    }

    private static void send(ClientLevel level, HueWorker worker, BlockPos pos) {
        worker.lightEdited(pos.getX(), pos.getY(), pos.getZ(), Polychrome.sourceAt(level, pos, level.getBlockState(pos)));
    }

    // the brighter one shines, like in the engine: the block there can come and go under the light at any time.
    // mostly open air: that block needs its own color, the floor below touches only it
    public static int over(BlockPos pos, BlockState state, int block) {
        int spot = spots.isEmpty() ? 0 : spots.get(pos.asLong());
        int luminance = spot >>> 24 & 15;
        return luminance > state.getLightEmission() ? HueField.source(luminance, spot & 0xFFFFFF, LightColors.keepOwn(state)) : block;
    }

    private static void add(ClientLevel level, Map<BlockPos, Integer> lit, Long2IntOpenHashMap colors, Long2IntOpenHashMap before) {
        for (Map.Entry<BlockPos, Integer> spot : lit.entrySet()) {
            BlockPos pos = spot.getKey();
            long key = pos.asLong();
            int luminance = spot.getValue();
            if ((spots.get(key) >>> 24 & 15) >= luminance) {
                continue;
            }
            int rgb = colors.containsKey(key) ? colors.get(key) : Polychrome.SABLE ? ShipSpots.color(level, pos) : -1;
            // nothing solved there yet: keep the color of the last tick
            if (rgb < 0) {
                rgb = before.containsKey(key) ? before.get(key) & 0xFFFFFF : LightColors.white();
            }
            spots.put(key, HueField.source(luminance, rgb));
        }
    }

    // color of the brightest dynamic light in each block, and of a light block in the player's hand
    private static Long2IntOpenHashMap colors(ClientLevel level, DynamicLight[] lights) {
        Long2IntOpenHashMap colors = new Long2IntOpenHashMap(), levels = new Long2IntOpenHashMap();
        LocalPlayer player = Minecraft.getInstance().player;
        if (player != null) {
            for (InteractionHand hand : InteractionHand.values()) {
                ItemStack stack = player.getItemInHand(hand);
                if (stack.getItem() instanceof BlockItem block) {
                    BlockState state = block.getBlock().defaultBlockState();
                    put(colors, levels, player.blockPosition().above().asLong(), state.getLightEmission(), LightColors.colorOf(stack));
                }
            }
        }
        for (DynamicLight light : lights) {
            put(colors, levels, BlockPos.containing(light.x(), light.y(), light.z()).asLong(), light.luminance(), light.rgb());
            if (Polychrome.SABLE) {
                // on a ship: the mod lights the world around it too
                Vec3 outside = ShipSpots.toWorld(level, new Vec3(light.x(), light.y(), light.z()));
                if (outside != null) {
                    put(colors, levels, BlockPos.containing(outside).asLong(), light.luminance(), light.rgb());
                }
            }
        }
        return colors;
    }

    private static void put(Long2IntOpenHashMap colors, Long2IntOpenHashMap levels, long key, int luminance, int rgb) {
        if (luminance > levels.get(key)) {
            levels.put(key, luminance);
            colors.put(key, rgb & 0xFFFFFF);
        }
    }

    // the solver just got the blocks' own light, of rule lights next to the chunk too
    public static void chunkLoaded(ClientLevel level, HueWorker worker, int cx, int cz) {
        for (long key : spots.keySet().toLongArray()) {
            if (Math.abs((BlockPos.getX(key) >> 4) - cx) <= 1 && Math.abs((BlockPos.getZ(key) >> 4) - cz) <= 1) {
                send(level, worker, BlockPos.of(key));
            }
        }
    }

    public static void reset() {
        spots = new Long2IntOpenHashMap();
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    private static <K, V> Map<K, V> map(Field field) throws IllegalAccessException {
        return (Map<K, V>) field.get(null);
    }
}
