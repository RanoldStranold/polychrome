package net.ranold.polychrome.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.color.LightColors;
import net.ranold.polychrome.field.DynamicLight;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

// Contraption Lights gives LambDynamicLights one light shape per contraption or sable ship, with all its lamps inside.
// here every lamp becomes a light of its own, colored like its block. by name, the mod isn't needed to build or run.
// game thread
final class ShapeLights {

    private static final String SHAPE = "xyz.atmerek.contraptionlights.lamb.MovingLightBehavior";

    // snapshot: positions and levels of all lamps. blocks: entity + local positions (contraption) or plotCell (ship)
    private record Reader(Field snapshot, Field x, Field y, Field z, Field level, Field count, Method shines,
                          @Nullable Field entity, @Nullable Field localPositions, Method plotCell) {
    }

    private static final ClassValue<@Nullable Reader> READERS = new ClassValue<>() {
        @Override
        protected @Nullable Reader computeValue(Class<?> type) {
            Class<?> shape = type;
            while (shape != null && !shape.getName().equals(SHAPE)) {
                shape = shape.getSuperclass();
            }
            if (shape == null) {
                return null;
            }
            try {
                Field snapshot = open(shape.getDeclaredField("snapshot"));
                Class<?> s = snapshot.getType();
                Method shines = method(type, "contributesLight");
                Method plotCell = method(type, "sourcePlotCell", int.class, int[].class);
                return new Reader(snapshot, open(s.getDeclaredField("x")), open(s.getDeclaredField("y")), open(s.getDeclaredField("z")),
                        open(s.getDeclaredField("lum")), open(s.getDeclaredField("count")), shines,
                        BlockLights.field(type, "entity"), BlockLights.field(type, "localPositions"), plotCell);
            } catch (ReflectiveOperationException | RuntimeException e) {
                warn(type, e);
                return null;
            }
        }
    };
    private static boolean failed;

    private ShapeLights() {
    }

    // last: this shape's lights of the last round
    static void add(Object behavior, List<DynamicLight> lights, @Nullable List<DynamicLight> last) {
        Reader reader = failed ? null : READERS.get(behavior.getClass());
        if (reader == null) {
            return;
        }
        try {
            if (!(boolean) reader.shines().invoke(behavior)) {
                return;
            }
            Object lamps = reader.snapshot().get(behavior);
            double[] x = (double[]) reader.x().get(lamps), y = (double[]) reader.y().get(lamps), z = (double[]) reader.z().get(lamps);
            int[] level = (int[]) reader.level().get(lamps);
            int count = reader.count().getInt(lamps);
            for (int i = 0; i < count; i++) {
                if (level[i] > 0) {
                    BlockState state = block(reader, behavior, i);
                    int rgb = state == null ? LightColors.white() : LightColors.colorOf(state);
                    if (last != null && (state == null || state.getLightEmission() == 0)) {
                        rgb = nearest(last, x[i], y[i], z[i]);  // a broken lamp shines a tick longer than its block
                    }
                    lights.add(new DynamicLight(x[i], y[i], z[i], level[i], rgb & 0xFFFFFF));
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed = true;
            warn(behavior.getClass(), e);
        }
    }

    private static int nearest(List<DynamicLight> lights, double x, double y, double z) {
        int rgb = LightColors.white();
        double best = Double.MAX_VALUE;
        for (DynamicLight light : lights) {
            double dx = light.x() - x, dy = light.y() - y, dz = light.z() - z, distance = dx * dx + dy * dy + dz * dz;
            if (distance < best) {
                best = distance;
                rgb = light.rgb();
            }
        }
        return rgb;
    }

    private static @Nullable BlockState block(Reader reader, Object behavior, int lamp) throws ReflectiveOperationException {
        if (reader.entity() != null && reader.localPositions() != null) {
            List<?> positions = (List<?>) reader.localPositions().get(behavior);
            return lamp < positions.size() ? BlockLights.ofContraption(reader.entity().get(behavior), positions.get(lamp)) : null;
        }
        int[] cell = new int[3];
        Level level = Minecraft.getInstance().level;
        return level != null && (boolean) reader.plotCell().invoke(behavior, lamp, cell) ? level.getBlockState(new BlockPos(cell[0], cell[1], cell[2])) : null;
    }

    private static Field open(Field field) {
        field.setAccessible(true);
        return field;
    }

    private static Method method(Class<?> type, String name, Class<?>... parameters) throws NoSuchMethodException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name, parameters);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException e) {
                // next one up
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }

    private static void warn(Class<?> type, Exception e) {
        Polychrome.LOGGER.warn("Could not read the lamps of {}; their light stays white", type.getName(), e);
    }
}
