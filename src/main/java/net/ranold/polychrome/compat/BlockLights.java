package net.ranold.polychrome.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.color.LightColors;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.WeakHashMap;

// color of dynamic lights that stand for a block: lamps on create contraptions and on sable ships, added by
// Sable Dynamic Lights or Create: Dynamic Lights. those mods only give a position and a brightness, so the block is
// looked up here. fields by name, none of these mods is needed to build or run
public final class BlockLights {

    // contraptionEntity + localPos: block of a contraption. plotPos: block of a ship, in its plot
    private record Reader(@Nullable Field contraption, @Nullable Field localPos, @Nullable Field plotPos) {
    }

    private static final ClassValue<Reader> READERS = new ClassValue<>() {
        @Override
        protected Reader computeValue(Class<?> type) {
            return new Reader(field(type, "contraptionEntity"), field(type, "localPos"), field(type, "plotPos"));
        }
    };
    private static final @Nullable Class<?> CONTRAPTION = contraptionClass();
    private static @Nullable Method getContraption, getBlocks;
    private static final Map<Object, Integer> lastColor = new WeakHashMap<>();
    private static boolean failed;

    private BlockLights() {
    }

    // only asked when a mod that lights contraptions is there, so create is too
    public static boolean isContraption(Entity entity) {
        return CONTRAPTION != null && CONTRAPTION.isInstance(entity);
    }

    // white if the source stands for no block known here
    static int color(Object source) {
        BlockState state = source instanceof BlockEntity block ? block.getBlockState() : failed ? null : read(source);
        // lamp of a ship gone: the source shines on until the mod looks at the ship again
        Integer last = state == null || state.getLightEmission() == 0 ? lastColor.get(source) : null;
        if (state == null || last != null) {
            return last == null ? LightColors.white() : last;
        }
        int rgb = LightColors.colorOf(state);
        lastColor.put(source, rgb);
        return rgb;
    }

    private static @Nullable BlockState read(Object source) {
        Level level = Minecraft.getInstance().level;
        Reader reader = READERS.get(source.getClass());
        try {
            if (reader.contraption() != null && reader.localPos() != null) {
                return ofContraption(reader.contraption().get(source), reader.localPos().get(source));
            }
            if (reader.plotPos() != null && level != null) {
                return level.getBlockState((BlockPos) reader.plotPos().get(source));
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed = true;
            Polychrome.LOGGER.warn("Could not read the blocks behind moving lights of {}; their light stays white", source.getClass().getName(), e);
        }
        return null;
    }

    static @Nullable BlockState ofContraption(Object entity, Object localPos) throws ReflectiveOperationException {
        if (CONTRAPTION == null) {
            return null;
        }
        if (getContraption == null) {
            getContraption = CONTRAPTION.getMethod("getContraption");
            getBlocks = getContraption.getReturnType().getMethod("getBlocks");
        }
        Object contraption = getContraption.invoke(entity);
        Object block = contraption == null ? null : ((Map<?, ?>) getBlocks.invoke(contraption)).get(localPos);
        return block instanceof StructureTemplate.StructureBlockInfo info ? info.state() : null;
    }

    private static @Nullable Class<?> contraptionClass() {
        try {
            return Class.forName("com.simibubi.create.content.contraptions.AbstractContraptionEntity", false, BlockLights.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    static @Nullable Field field(Class<?> type, String name) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException | RuntimeException e) {
                // next one up
            }
        }
        return null;
    }
}
