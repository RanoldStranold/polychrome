package net.ranold.polychrome.compat;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.EnderMan;
import net.minecraft.world.entity.projectile.ItemSupplier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.ranold.polychrome.Polychrome;
import net.ranold.polychrome.color.LightColors;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

// color of the light an entity gives off through a dynamic light mod, picked the way those mods pick its brightness.
// game thread
final class EntityLights {

    // brightness the dynamic light mod gives an item / the entity itself
    interface Levels {
        int item(ItemStack stack);

        int own(Entity entity);
    }

    // what the entity has that gives light, and how bright the mod would make it
    private record Pick(int rgb, int luminance) {
    }

    // a mod can refresh brightness only every few ticks, so a torch just put away (or swapped for a dimmer light)
    // still shines at its old level a moment: keep the color it last had
    private final Map<Entity, Integer> lastColor = new WeakHashMap<>();

    int color(Entity entity, int luminance, Levels levels) {
        Pick pick = pick(entity, levels);
        Integer last = this.lastColor.get(entity);
        if (pick.luminance() < luminance && last != null) {
            return last;
        }
        int rgb = pick.luminance() > 0 ? pick.rgb() : LightColors.white();
        this.lastColor.put(entity, rgb);
        return rgb;
    }

    // fire first (always 15), then the brightest of held/carried items and the entity's own light.
    // luminance 0 if nothing read here gives light
    private static Pick pick(Entity entity, Levels levels) {
        if (entity.isOnFire()) {
            return new Pick(Polychrome.FIRE_TYPES ? FireTypes.color(entity) : LightColors.colorOf(Blocks.FIRE.defaultBlockState()), 15);
        }
        int best = -1, bestRgb = LightColors.white();
        // own light (blaze, magma cube) if its type has a color
        int own = LightColors.colorOf(entity.getType());
        if (own >= 0) {
            best = levels.own(entity);
            bestRgb = own;
        }
        for (ItemStack stack : carried(entity)) {
            if (stack.isEmpty()) {
                continue;
            }
            int l = levels.item(stack);
            if (l > best) {
                best = l;
                bestRgb = LightColors.colorOf(stack);
            }
        }
        if (entity instanceof EnderMan enderman) {
            BlockState block = enderman.getCarriedBlock();
            if (block != null && block.getLightEmission() > best) {
                best = block.getLightEmission();
                bestRgb = LightColors.colorOf(block);
            }
        }
        // something not read here (glowing effect, another mod) gives 0: white
        return new Pick(bestRgb, Math.max(best, 0));
    }

    static List<ItemStack> carried(Entity entity) {
        if (entity instanceof LivingEntity living) {
            List<ItemStack> stacks = new ArrayList<>(EquipmentSlot.values().length);
            for (EquipmentSlot slot : EquipmentSlot.values()) {
                stacks.add(living.getItemBySlot(slot));
            }
            return stacks;
        }
        if (entity instanceof ItemEntity item) {
            return List.of(item.getItem());
        }
        if (entity instanceof ItemFrame frame) {
            return List.of(frame.getItem());
        }
        if (entity instanceof ItemSupplier thrown) {
            return List.of(thrown.getItem());
        }
        return List.of();
    }
}
