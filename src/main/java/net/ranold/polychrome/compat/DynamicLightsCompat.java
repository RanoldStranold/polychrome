package net.ranold.polychrome.compat;

import dev.lambdaurora.lambdynlights.LambDynLights;
import dev.lambdaurora.lambdynlights.engine.source.DeferredDynamicLightSource;
import dev.lambdaurora.lambdynlights.engine.source.DynamicLightSource;
import dev.lambdaurora.lambdynlights.engine.source.EntityDynamicLightSource;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.field.DynamicLight;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// reads LambDynamicLights sources so they get color. linked against LDL, only loaded when it's
// installed (Polychrome.DYNAMIC_LIGHTS). color picked like LDL picks luminance. beams not read yet, stay white
public final class DynamicLightsCompat {

    private static final DynamicLight[] NONE = new DynamicLight[0];
    private static Field sourcesField;
    private static boolean failed;
    private static boolean off;
    // light shapes of the last round and their lights
    private static Map<DynamicLightSource, List<DynamicLight>> shapes = new IdentityHashMap<>();
    private static final EntityLights ENTITIES = new EntityLights();
    private static final EntityLights.Levels LEVELS = new EntityLights.Levels() {
        @Override
        public int item(ItemStack stack) {
            return LambDynLights.get().itemLightSourceManager().getLuminance(stack);
        }

        @Override
        public int own(Entity entity) {
            return LambDynLights.getLuminanceFrom(entity);
        }
    };

    private DynamicLightsCompat() {
    }

    // game thread
    public static DynamicLight[] gather() {
        // switched off, LDL keeps its sources at their last brightness. while paused it hasn't taken the light away yet
        if (!Minecraft.getInstance().isPaused()) {
            off = !LambDynLights.get().config.getDynamicLightsMode().isEnabled();
        }
        if (off) {
            shapes.clear();
            return NONE;
        }
        Set<DynamicLightSource> sources = sources();
        if (sources == null || sources.isEmpty() && shapes.isEmpty()) {
            return NONE;
        }
        List<DynamicLight> lights = new ArrayList<>(sources.size());
        Map<DynamicLightSource, List<DynamicLight>> before = shapes;
        if (!before.isEmpty()) {
            shapes = new IdentityHashMap<>();
        }
        for (DynamicLightSource source : sources) {
            if (!(source instanceof EntityDynamicLightSource light)) {
                if (source instanceof DeferredDynamicLightSource shape) {
                    int first = lights.size();
                    List<DynamicLight> last = before == shapes ? null : before.remove(source);
                    ShapeLights.add(shape.behavior(), lights, last);  // other shapes (beams) are not read yet
                    if (lights.size() > first) {
                        shapes.put(source, List.copyOf(lights.subList(first, lights.size())));
                    }
                }
                continue;
            }
            int luminance = light.getLuminance();
            if (luminance <= 0) {
                continue;
            }
            int rgb = source instanceof Entity entity ? ENTITIES.color(entity, luminance, LEVELS)
                    : BlockLights.color(source);
            lights.add(new DynamicLight(light.getDynamicLightX(), light.getDynamicLightY(), light.getDynamicLightZ(), luminance, rgb & 0xFFFFFF));
        }
        // LDL drops a removed shape from its list a tick before its light goes: keep the color that long
        if (before != shapes) {
            before.values().forEach(lights::addAll);
        }
        return lights.toArray(DynamicLight[]::new);
    }

    @SuppressWarnings("unchecked")
    private static Set<DynamicLightSource> sources() {
        if (failed) {
            return null;
        }
        try {
            if (sourcesField == null) {
                sourcesField = LambDynLights.class.getDeclaredField("dynamicLightSources");
                sourcesField.setAccessible(true);
            }
            return (Set<DynamicLightSource>) sourcesField.get(LambDynLights.get());
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed = true;
            Polychrome.LOGGER.warn("Could not read LambDynamicLights' light sources; dynamic light stays uncolored", e);
            return null;
        }
    }
}
