package net.ranold.polychrome.compat;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.field.DynamicLight;
import org.jetbrains.annotations.Nullable;
import toni.sodiumdynamiclights.DynamicLightSource;
import toni.sodiumdynamiclights.SodiumDynamicLights;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

// Sodium Dynamic Lights, 1.0.x and 2.0.x (another mod id, same classes): its light sources get color. only what both
// have is called. only loaded when it's installed (Polychrome.SODIUM_DYNAMIC_LIGHTS). game thread
public final class SodiumDynamicLightsCompat {

    private static final DynamicLight[] NONE = new DynamicLight[0];
    private static final EntityLights ENTITIES = new EntityLights();
    private static @Nullable Field sourcesField;
    private static boolean failed;
    // where the light was when the mod last asked for new meshes: they show it there until the next time
    private static boolean meshedLooked;
    private static @Nullable Field prevX, prevY, prevZ, lastLuminance;

    private SodiumDynamicLightsCompat() {
    }

    public static DynamicLight[] gather() {
        SodiumDynamicLights mod = SodiumDynamicLights.get();
        // off: the mod took its lights out of the list and asked for new meshes already
        if (mod == null || !mod.config.getDynamicLightsMode().isEnabled()) {
            return NONE;
        }
        Set<DynamicLightSource> sources = sources(mod);
        if (sources == null || sources.isEmpty()) {
            return NONE;
        }
        List<DynamicLight> lights = new ArrayList<>(sources.size());
        for (DynamicLightSource source : sources) {
            int luminance = Math.min(source.sdl$getLuminance(), 15);
            if (luminance <= 0) {
                continue;
            }
            int rgb = (source instanceof Entity entity ? ENTITIES.color(entity, luminance, new Levels(entity, luminance))
                    : BlockLights.color(source)) & 0xFFFFFF;
            double x = source.sdl$getDynamicLightX(), y = source.sdl$getDynamicLightY(), z = source.sdl$getDynamicLightZ();
            lights.add(light(x, y, z, luminance, rgb));
            if (source instanceof Entity entity) {
                addMeshed(lights, entity, x, y, z, rgb);
            }
        }
        return lights.toArray(DynamicLight[]::new);
    }

    // the mod's light fades to 0 at REACH, however bright it is
    private static DynamicLight light(double x, double y, double z, int luminance, int rgb) {
        return new DynamicLight(x, y, z, luminance, rgb, luminance);
    }

    // the light walked on, its old place is still lit in the meshes
    private static void addMeshed(List<DynamicLight> lights, Entity entity, double x, double y, double z, int rgb) {
        if (!meshedLooked) {
            meshedLooked = true;
            for (String prefix : new String[] {"sodium_dynamic_lights$", "sodiumdynamiclights$"}) {
                try {
                    lastLuminance = entityField(prefix + "lastLuminance");
                    prevX = entityField(prefix + "prevX");
                    prevY = entityField(prefix + "prevY");
                    prevZ = entityField(prefix + "prevZ");
                    break;
                } catch (NoSuchFieldException | RuntimeException e) {
                    prevZ = null;
                }
            }
            if (prevZ == null) {
                Polychrome.LOGGER.warn("Sodium Dynamic Lights keeps its last light position elsewhere now; the edge of a moving light may show uncolored for a moment");
            }
        }
        if (prevZ == null) {
            return;
        }
        try {
            int luminance = Math.min(lastLuminance.getInt(entity), 15);
            // its y is at the feet, the light at the eyes
            Vec3 at = new Vec3(prevX.getDouble(entity), prevY.getDouble(entity) + entity.getEyeY() - entity.getY(), prevZ.getDouble(entity));
            double moved = at.distanceToSqr(x, y, z);
            // under 0.1 it does not ask for new meshes. far away: teleported
            if (luminance > 0 && moved > 0.01 && moved < 64 * 64) {
                lights.add(light(at.x, at.y, at.z, luminance, rgb));
            }
        } catch (IllegalAccessException e) {
            prevZ = null;
        }
    }

    private static Field entityField(String name) throws NoSuchFieldException {
        Field field = Entity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Set<DynamicLightSource> sources(SodiumDynamicLights mod) {
        if (failed) {
            return null;
        }
        try {
            if (sourcesField == null) {
                sourcesField = SodiumDynamicLights.class.getDeclaredField("dynamicLightSources");
                sourcesField.setAccessible(true);
            }
            return (Set<DynamicLightSource>) sourcesField.get(mod);
        } catch (ReflectiveOperationException | RuntimeException e) {
            failed = true;
            Polychrome.LOGGER.warn("Could not read Sodium Dynamic Lights' light sources; dynamic light stays uncolored", e);
            return null;
        }
    }

    // the mod only tells the brightness of the whole entity: its own light if no item is as bright
    private record Levels(Entity entity, int luminance) implements EntityLights.Levels {
        @Override
        public int item(ItemStack stack) {
            int dry = SodiumDynamicLights.getLuminanceFromItemStack(stack, false);
            // torches go out under water, a setting there decides
            return dry > this.luminance ? SodiumDynamicLights.getLuminanceFromItemStack(stack, true) : dry;
        }

        @Override
        public int own(Entity entity) {
            for (ItemStack stack : EntityLights.carried(entity)) {
                if (!stack.isEmpty() && this.item(stack) >= this.luminance) {
                    return 0;
                }
            }
            return this.luminance;
        }
    }
}
